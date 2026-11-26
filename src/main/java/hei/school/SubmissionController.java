package hei.school;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Date;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class SubmissionController {

    private static final Logger log = LoggerFactory.getLogger(SubmissionController.class);

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private JavaMailSender mailSender;

    @Autowired
    private SmsSender smsSender;

    @PostMapping("/exercises/{id}/submissions")
    public ResponseEntity<?> submit(@PathVariable long id, @RequestBody Map<String, Object> body) {
        if (body.get("studentId") == null) {
            return ResponseEntity.badRequest().body(Map.of("error", "studentId est obligatoire"));
        }
        long studentId = ((Number) body.get("studentId")).longValue();
        String content = (String) body.get("content");
        String repoUrl = (String) body.get("repoUrl");
        if ((content == null || content.isBlank()) && (repoUrl == null || repoUrl.isBlank())) {
            return ResponseEntity.badRequest().body(Map.of("error", "Il faut du code ou un lien vers un dépôt GitHub"));
        }
        if (repoUrl != null && !repoUrl.isBlank() && !repoUrl.startsWith("https://github.com/")) {
            return ResponseEntity.badRequest().body(Map.of("error", "Le lien doit pointer vers GitHub"));
        }

        List<Map<String, Object>> exercises = jdbcTemplate.queryForList("SELECT * FROM exercise WHERE id = ?", id);
        if (exercises.isEmpty()) {
            return ResponseEntity.status(404).body(Map.of("error", "Exercice introuvable"));
        }
        List<Map<String, Object>> students = jdbcTemplate.queryForList("SELECT * FROM student WHERE id = ?", studentId);
        if (students.isEmpty()) {
            return ResponseEntity.status(404).body(Map.of("error", "Étudiant introuvable"));
        }
        Integer already = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM submission WHERE exercise_id = ? AND student_id = ?", Integer.class, id, studentId);
        if (already != null && already > 0) {
            return ResponseEntity.status(409).body(Map.of("error", "Cet étudiant a déjà soumis cet exercice"));
        }

        Date deadlineDate = (Date) exercises.get(0).get("deadline");
        LocalDate deadline = deadlineDate == null ? null : deadlineDate.toLocalDate();
        LocalDateTime now = LocalDateTime.now();

        // a timed exercise must have been opened, and the duration must not be over
        Integer durationMinutes = (Integer) exercises.get(0).get("duration_minutes");
        if (durationMinutes != null) {
            List<Timestamp> starts = jdbcTemplate.queryForList(
                    "SELECT started_at FROM exercise_start WHERE exercise_id = ? AND student_id = ?", Timestamp.class,
                    id, studentId);
            if (starts.isEmpty()) {
                return ResponseEntity.status(422).body(Map.of("error", "Exercice minuté : il faut d'abord l'ouvrir (POST /exercises/"
                        + id + "/start) avant de soumettre"));
            }
            LocalDateTime endsAt = starts.get(0).toLocalDateTime().plusMinutes(durationMinutes);
            if (now.isAfter(endsAt)) {
                return ResponseEntity.status(422).body(Map.of("error", "Temps écoulé : la durée de " + durationMinutes
                        + " minute(s) s'est terminée le " + endsAt.withNano(0).toString().replace('T', ' ')
                        + ", la soumission est refusée"));
            }
        }
        boolean late = LatePenalty.isLate(deadline, now);

        jdbcTemplate.update(
                "INSERT INTO submission (exercise_id, student_id, content, repo_url, submitted_at) VALUES (?, ?, ?, ?, ?)",
                id, studentId, content, repoUrl, Timestamp.valueOf(now));
        Long submissionId = jdbcTemplate.queryForObject("SELECT max(id) FROM submission", Long.class);

        Map<String, Object> result = new HashMap<>();
        result.put("id", submissionId);
        result.put("submittedAt", now);
        result.put("late", late);
        result.put("message", late ? "Soumission enregistrée, mais en retard" : "Soumission enregistrée");
        return ResponseEntity.status(201).body(result);
    }

    @GetMapping("/submissions/{id}")
    public ResponseEntity<?> get(@PathVariable long id) {
        List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT s.*, e.title, e.deadline, e.max_points FROM submission s JOIN exercise e ON e.id = s.exercise_id WHERE s.id = ?",
                id);
        if (rows.isEmpty()) {
            return ResponseEntity.status(404).body(Map.of("error", "Soumission introuvable"));
        }
        Map<String, Object> row = rows.get(0);
        Date deadlineDate = (Date) row.get("deadline");
        LocalDate deadline = deadlineDate == null ? null : deadlineDate.toLocalDate();
        LocalDateTime submittedAt = ((Timestamp) row.get("submitted_at")).toLocalDateTime();

        Map<String, Object> result = new HashMap<>();
        result.put("id", row.get("id"));
        result.put("exercise", row.get("title"));
        result.put("studentId", row.get("student_id"));
        result.put("content", row.get("content"));
        result.put("repoUrl", row.get("repo_url"));
        result.put("submittedAt", submittedAt);
        result.put("late", LatePenalty.isLate(deadline, submittedAt));
        result.put("penaltyPercent", LatePenalty.percent(deadline, submittedAt));
        if (row.get("raw_points") != null) {
            BigDecimal raw = (BigDecimal) row.get("raw_points");
            BigDecimal max = (BigDecimal) row.get("max_points");
            result.put("rawPoints", raw.doubleValue());
            result.put("gradeBeforePenalty", LatePenalty.gradeBeforePenalty(raw, max));
            result.put("grade", LatePenalty.grade(raw, max, deadline, submittedAt));
            result.put("feedback", row.get("feedback"));
        }
        return ResponseEntity.ok(result);
    }

    @PutMapping("/submissions/{id}/grade")
    public ResponseEntity<?> grade(@PathVariable long id, @RequestBody Map<String, Object> body) {
        if (body.get("points") == null) {
            return ResponseEntity.badRequest().body(Map.of("error", "points est obligatoire"));
        }
        double points = ((Number) body.get("points")).doubleValue();
        String feedback = (String) body.get("feedback");

        List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT s.*, e.title, e.deadline, e.max_points, st.full_name, st.email, st.phone "
                        + "FROM submission s JOIN exercise e ON e.id = s.exercise_id JOIN student st ON st.id = s.student_id "
                        + "WHERE s.id = ?",
                id);
        if (rows.isEmpty()) {
            return ResponseEntity.status(404).body(Map.of("error", "Soumission introuvable"));
        }
        Map<String, Object> row = rows.get(0);
        double max = ((BigDecimal) row.get("max_points")).doubleValue();
        if (points < 0 || points > max) {
            return ResponseEntity.badRequest().body(Map.of("error", "Les points doivent être entre 0 et " + max));
        }

        // the column is NUMERIC(5,2): round here like the database does, so the grade computed below
        // is the same as the one recomputed later from the stored points
        BigDecimal storedPoints = BigDecimal.valueOf(points).setScale(2, RoundingMode.HALF_UP);
        jdbcTemplate.update("UPDATE submission SET raw_points = ?, feedback = ?, graded_at = now() WHERE id = ?",
                storedPoints, feedback, id);

        Date deadlineDate = (Date) row.get("deadline");
        LocalDate deadline = deadlineDate == null ? null : deadlineDate.toLocalDate();
        LocalDateTime submittedAt = ((Timestamp) row.get("submitted_at")).toLocalDateTime();
        boolean late = LatePenalty.isLate(deadline, submittedAt);

        // grade out of 20, late penalty included
        BigDecimal maxPoints = (BigDecimal) row.get("max_points");
        BigDecimal grade = LatePenalty.grade(storedPoints, maxPoints, deadline, submittedAt);
        BigDecimal gradeBeforePenalty = LatePenalty.gradeBeforePenalty(storedPoints, maxPoints);
        int penaltyPercent = LatePenalty.percent(deadline, submittedAt);

        // notify the student by email
        String fullName = (String) row.get("full_name");
        String firstName = fullName.split(" ")[0];
        String title = (String) row.get("title");
        SimpleMailMessage message = new SimpleMailMessage();
        message.setFrom("notes@kilasy.test");
        message.setTo((String) row.get("email"));
        message.setSubject("Kilasy : nouvelle note pour " + title);
        String text = "Bonjour " + firstName + ",\n\n"
                + "Ta note pour « " + title + " » est disponible : " + grade + "/20.\n";
        if (penaltyPercent > 0) {
            text += "Rendu avec " + LatePenalty.daysLate(deadline, submittedAt) + " jour(s) de retard : pénalité de "
                    + penaltyPercent + " % appliquée (note avant pénalité : " + gradeBeforePenalty + "/20).\n";
        }
        if (feedback != null && !feedback.isBlank()) {
            text += "\nCommentaire de l'enseignant : " + feedback + "\n";
        }
        text += "\nL'équipe Kilasy";
        message.setText(text);
        mailSender.send(message);
        System.out.println("Email de note envoyé à " + row.get("email"));

        // notify the student by SMS: a failure must never cancel the grade, which is already saved
        String phone = (String) row.get("phone");
        if (phone == null || phone.isBlank()) {
            log.info("Pas de SMS pour {} : aucun numéro de téléphone", row.get("email"));
        } else {
            try {
                smsSender.send(phone, "Votre note pour « " + title + " » est disponible : "
                        + grade.toPlainString().replace('.', ',') + "/20.");
            } catch (Exception e) {
                log.error("Échec de l'envoi du SMS à {} : {}", phone, e.getMessage());
            }
        }

        Map<String, Object> result = new HashMap<>();
        result.put("id", id);
        result.put("rawPoints", points);
        result.put("maxPoints", max);
        result.put("gradeBeforePenalty", gradeBeforePenalty);
        result.put("grade", grade);
        result.put("late", late);
        result.put("penaltyPercent", penaltyPercent);
        result.put("feedback", feedback);
        return ResponseEntity.ok(result);
    }
}
