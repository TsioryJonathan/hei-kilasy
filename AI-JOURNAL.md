# AI Journal — C1: late penalty

Tool used: Claude Code (Claude Opus 5.5).

---

## Exchange 1 — Analysing the current state of the code

**Request**: analyse the existing code (what is there, what it does) before changing anything.

**Proposal**: the AI read every source file and reported:

- **Structure**: Spring Boot 4 / Java 21 REST API with `JdbcTemplate` and PostgreSQL. 7 classes in `hei.school`, no layering (controllers run SQL directly), no tests and no test dependency in `pom.xml`.
- **Data model**: 4 tables (`teacher`, `student`, `exercise`, `submission`). `deadline` is a `DATE` without time. `UNIQUE(exercise_id, student_id)` enforces one submission per student per exercise. SQL scripts run at every startup and are idempotent.
- **Endpoints**: list/detail/create exercises, submit, get a submission, grade (saves points, then sends an email), list students, transcript, CSV export.
- **The grade out of 20 is computed 3 different ways** (4 places in total):

| Place | File | Calculation |
|---|---|---|
| Grading (response + email) | `SubmissionController.grade()` | `Math.round(x * 10) / 10.0` on `double` |
| Submission details | `SubmissionController.get()` | same (duplicated) |
| Transcript | `GradeReport.build()` | `BigDecimal`, HALF_UP, 1 decimal |
| CSV export | `CsvExport.export()` | `Math.floor` (truncation) |

  Example: 27.5/40 = 13.75/20 shows as 13,8 in the transcript and 13,7 in the CSV. The "late" check is also repeated in several places.
- **Weaknesses noticed** (not part of any request, not to be fixed unless asked): the email is sent after the DB write with no error handling (a mail failure returns a 500 although the grade is saved); `SELECT max(id)` after inserts; unchecked casts of body fields (wrong type gives a 500); no authentication; `LocalDateTime.now()` depends on the server timezone; the CSV does not escape `;`; `System.out` instead of a logger; `maxPoints` is a `double` while the column is `NUMERIC(5,2)`.

**Decision**: analysis noted. No decision taken yet and nothing coded. One choice is still open: the rounding rule (half-up vs floor) that all places should share.

**Why**: the way the grade is spread over several files with different roundings is the main thing to keep in mind for any change to grading.

**Verification**: reading the source files and the demo data. No code was run.

---

## Exchange 2 — Design decisions before coding

**Request**: brainstorm C1 without touching the code, and identify the critical decisions.

**Proposal**: the AI identified three critical decisions and a set of defaults:

1. **Where the rule lives**: (A) copy the formula into the 4 places that compute the grade, or (B) one small shared helper called by all 4. The AI recommended B: the brief forbids a rewrite, not a new file, and the grade is already inconsistent between places, so a single helper is the only way to make "same grade everywhere" true by construction.
2. **Rounding**: half-up or floor, applied once, after the penalty. The AI recommended half-up. It changes the CSV, which floors today (e.g. 15.5 × 0.9 = 13.95 gives 14.0 with half-up, 13.9 with floor).
3. **Already-graded submissions**: calculate the penalty when the grade is read (no schema change), so the demo submissions 2, 3, 4 (graded 16, already emailed as 16) will show 14.4 / 11.2 / 8. The alternative, storing the penalized grade at grading time, would leave them at 16 unless migrated.

Defaults proposed: a "started day" = calendar days between the deadline day and the submission day; the deadline (a `DATE`) is read as the end of that day, so 00:01 the next day is already 1 day late; penalty = 10 % of the grade out of 20 per day, capped at 50 %, with a `max(0, …)` safety; the transcript average uses penalized grades; JSON responses get extra fields, the email gets one line about the penalty, CSV columns unchanged; no test library yet, so check with the demo data through curl and Mailpit.

**Decision**:
- (1) **B**, one shared helper.
- (2) **Half-up** applied once at the end.
- (3) and the defaults above: accepted.

**Why**: the risk in C1 is not the formula but the rule being spread over several files that do not compute the grade the same way. One helper and one rounding rule remove that risk. Reading the deadline as the end of the day matches the existing "late" rule and the brief's example (2 hours late = 1 day).

**Verification**: none yet, nothing coded.

---

## Exchange 3 — Implementation and verification

**Request**: implement the decisions of exchange 2 and test them.

**Proposal**: a new file `LatePenalty.java` is the only place where the grade is computed. The calculation is exact in `BigDecimal` and rounded once, half-up, at the end:

```java
long daysLate = Math.max(0, ChronoUnit.DAYS.between(deadline, submittedAt.toLocalDate()));
int penaltyPercent = (int) Math.min(daysLate * 10, 50);
BigDecimal grade = points.multiply(BigDecimal.valueOf(20L * (100 - penaltyPercent)))
        .divide(maxPoints.multiply(BigDecimal.valueOf(100)), 1, RoundingMode.HALF_UP)
        .max(BigDecimal.ZERO);
```

It is called by `SubmissionController.grade()` and `get()`, `GradeReport` and `CsvExport`. JSON responses gain `penaltyPercent` and `gradeBeforePenalty` (additive). The email gets one line about the penalty when there is one. CSV columns are unchanged.

**Point raised by the AI while coding**: `grade()` computed the grade from the points received in the request (a `double`), while the transcript and the CSV recompute from the stored points, and the column is `NUMERIC(5,2)`. With 6.249 points the response would have said 11.2 and the transcript 11.3. The points are now rounded to 2 decimals (half-up, like PostgreSQL) before the `UPDATE`, and the grade is computed from that value.

**Decision**: kept. No new test library (checked with curl and Mailpit instead).

**Why**: one rule in one place makes "same grade everywhere" true by construction. A single rounding at the end avoids the 13.95 case (13.9 with floor, 14.0 with half-up).

**Verification** (`docker compose up -d`, `mvn spring-boot:run`, curl, Mailpit):

| Submission | Days late | Before | `GET /submissions/{id}` | Transcript | CSV |
|---|---|---|---|---|---|
| Alice, 16/20 | 0 | 16 | 16.0 | 16.0 | 16,0 |
| Bob, 16/20 | 1 | 16 | 14.4 | 14.4 | 14,4 |
| Clara, 16/20 | 3 | 16 | 11.2 | 11.2 | 11,2 |
| David, 16/20 | 8 (cap) | 16 | 8.0 | 8.0 | 8,0 |
| Felix, 16/20 (23:30 on deadline day) | 0 | — | graded 16.0 | — | — |

- Rounding: `PUT /submissions/7/grade {"points": 7.75}` (1 day late, max 10) gives 15.5 × 0.9 = 13.95, so `14.0`; the email says 14.0.
- Stored points: `{"points": 6.249}` gives 11.3 in the response, `GET` (rawPoints 6.25), the transcript and the CSV.
- Never negative: `{"points": 0}` gives 0.0, `{"points": -3}` is refused (400).
- Side effect, on purpose: Emma's 27.5/40 was `13,7` in the CSV (floor) and is now `13,8` (half-up), the same as the transcript.
- Demo submissions already graded (2, 3, 4, emailed as 16) now show their penalized grades, as decided in exchange 2.
- Demo data reset afterwards with `docker compose down`.

---

## Summary

**Files changed**:
- `src/main/java/hei/school/LatePenalty.java` (new): days late, penalty percent, grade out of 20.
- `src/main/java/hei/school/SubmissionController.java`: uses it in `grade()` (response + email) and `get()`; rounds points like the database before saving.
- `src/main/java/hei/school/GradeReport.java`: uses it in the transcript; the average follows automatically.
- `src/main/java/hei/school/CsvExport.java`: uses it, and `Math.floor` is replaced by half-up.
- `AI-JOURNAL.md`: this journal.

**What the AI proposed and what I kept**: shared helper (kept), half-up (kept), calculation at read time (kept), extra JSON fields and email line (kept). Nothing was dropped.

**What I take away**: the risk was never the formula, it was the same rule living in 4 places with 3 roundings. The "same grade everywhere" criterion was already false before the penalty.

**Bad practices noticed, out of scope, not fixed**: email sent after the DB write with no error handling (a mail failure returns a 500 although the grade is saved); `SELECT max(id)` after inserts; unchecked casts of body fields; `LocalDateTime.now()` depends on the server timezone; CSV does not escape `;`.

---
---

# AI Journal — C2: SMS notification

Tool used: Claude Code (Claude Opus 5.5).

---

## Exchange 1 — Analysing the request before coding

**Request**: analyse the C2 brief with the AI before changing anything.

**Proposal**: the AI read `SubmissionController.grade()` and noted:
- the student's phone number is already read (`st.phone` in the `SELECT`) but never used;
- `phone` is nullable in the schema, although every demo student has one;
- the grade is saved before the email is sent, with no transaction and no error handling: if a notification throws, the teacher gets a 500 although the grade is saved. So the SMS must be wrapped in a `try/catch`, placed after the email, so an SMS failure never blocks the grade (criterion 2);
- criterion 3 ("changing provider must not require changing the grading code") cannot be met with a `println` inside `grade()`: `grade()` must call something dedicated to sending SMS.

Two critical decisions were put to me: (1) the shape of the SMS code (inline `println` / one concrete class / interface + log implementation, the AI recommending the interface), and (2) the format of the grade in the SMS (the brief shows `14,4/20` with a comma, the existing email shows `14.4/20` with a point; the AI recommended the comma).

Defaults proposed: SMS sent right after the email inside a `try/catch` that logs and continues; the SMS carries the penalized grade; no phone number means no SMS and a log line (not an error); a regrade sends a new SMS like it sends a new email; a real logger; failure test by temporarily making the sender throw, then checking the response (200), `GET /submissions/{id}` and the email.

**Decision**: analysis noted, decisions 1 and 2 still open. Nothing coded.

**Why**: the hard part of C2 is not writing a log line, it is meeting criteria 2 and 3 in code where everything lives in the controller.

**Verification**: reading `SubmissionController.java`, `schema.sql` and `data.sql`. No code was run.

---

## Exchange 2 — Design decisions before coding

**Request**: decide the two critical points of exchange 1.

**Proposal**: (1) shape of the SMS code: a `println` in `grade()` (fails criterion 3), one concrete class, or an interface `SmsSender` plus an implementation `LogSmsSender` (recommended by the AI: it costs two small files, but it is what criterion 3 really asks for, and the brief forbids a rewrite, not a new file). (2) grade format in the SMS: comma (the client's example) or point (the existing email).

**Decision**: (1) **interface + log implementation**: the real provider will replace the stub, and today the implementation is just a log line. (2) **comma**, to match the client's example (and the CSV).

**Why**: `grade()` only depends on the `SmsSender` interface, so changing provider means writing another implementation, not touching the grading.

**Verification**: none yet, nothing coded.

---

## Exchange 3 — Implementation and verification

**Request**: implement the decisions and test the three criteria.

**Proposal**:
- `SmsSender.java` (new): interface `send(phone, text)`; a failure is signalled by an exception.
- `LogSmsSender.java` (new): `@Component` that writes `[SMS] phone : text` in the logs.
- `SubmissionController.grade()`: injects `SmsSender` and, right after the email, sends `Votre note pour « title » est disponible : 14,4/20.` with the penalized grade. The call is in a `try/catch` that logs the error and carries on, and nothing is sent (with a log line) when the student has no phone number, because the column is nullable.

**Decision**: kept. The `try/catch` is in `grade()` and not in the sender: the sender reports failures by throwing, and the grading decides that the grade stays published, whatever the provider.

**Why**: the grade is saved before the notifications, so without the `try/catch` an SMS failure would return a 500 to the teacher although the grade is saved.

**Verification** (`docker compose up -d`, `mvn spring-boot:run`, curl, logs, Mailpit):
- **Criterion 1**: `PUT /submissions/2/grade {"points":16}` (Bob, 1 day late) → logs: `[SMS] +261 34 00 000 02 : Votre note pour « Tri à bulles » est disponible : 14,4/20.`; the email also arrives in Mailpit (14.4/20, as before).
- **Criterion 2**: I temporarily made `LogSmsSender.send()` throw `RuntimeException("fournisseur SMS indisponible")`, then `PUT {"points":12}` → HTTP 200, `GET /submissions/2` gives `"grade":10.8`, the email arrives, and the log shows `Échec de l'envoi du SMS à +261 34 00 000 02 : fournisseur SMS indisponible`. The exception was removed afterwards (the sender logs again, checked with a new grading).
- **Criterion 3**: by reading: `grade()` only calls the `SmsSender` interface.
- **No phone**: `phone` set to NULL for Clara, then `PUT /submissions/8/grade` → HTTP 200, log `Pas de SMS pour clara@etu.kilasy.test : aucun numéro de téléphone`.
- Not tested: the 500 that would happen without the `try/catch` (checked by reading, not by running it).
- Demo data reset afterwards with `docker compose down`.

---

## Summary

**Files changed**:
- `src/main/java/hei/school/SmsSender.java` (new): the interface the grading depends on.
- `src/main/java/hei/school/LogSmsSender.java` (new): the simulated provider, a log line.
- `src/main/java/hei/school/SubmissionController.java`: SMS sent after the email in `grade()`, with `try/catch` and the no-phone case.
- `AI-JOURNAL.md`: this section.

**What the AI proposed and what I kept**: interface + implementation (kept), comma in the SMS (kept), `try/catch` after the email (kept), a real logger instead of `System.out` for the new code (kept), no SMS without phone number (kept). Nothing was dropped.

**What I take away**: criterion 3 forces a structure the code did not have, so a small abstraction is needed even for a stub. Criterion 2 only holds because of the `try/catch`.

**Bad practices noticed, out of scope, not fixed**:
- the email has the problem the `try/catch` solves for the SMS: if sending it fails, the teacher gets a 500 although the grade is saved, and the SMS is not sent either;
- no transaction: the grade is saved before the notifications, so nothing keeps things consistent if one step fails;
- the grade is written with a point in the email and a comma in the SMS.

---
---

# AI Journal — C3: timed exercises

Tool used: Claude Code (Claude Opus 5.5).

---

## Exchange 1 — Analysing the request before coding

**Request**: analyse the C3 brief with the AI before changing anything.

**Proposal**: the AI checked that C2 was pushed, then listed every place that touches the deadline: `ExerciseController` (list, detail, create validation, insert, response), `SubmissionController` (`submit()`, `get()`, `grade()`), `GradeReport`, `CsvExport` (SQL and row reading), `Exercise.java`, `LatePenalty.java` and `schema.sql`: 6 Java files plus the schema.

The trap is "in addition to **or instead of** its deadline": `deadline` is `NOT NULL` and all the code assumes it exists, so a timed exercise without a deadline would crash all of them with a `NullPointerException`. The new feature is small, the null deadline is what spreads the change.

Critical decisions put to me: (1) where to store the start time (not in `submission`, which does not exist yet at opening time: a new table `exercise_start` with `UNIQUE(exercise_id, student_id)`, which needs `docker compose down` / `up -d`); (2) a second `POST /start` keeps the original start time instead of restarting the clock; (3) submitting a timed exercise without opening it is refused (422); (4) how to make the deadline optional (nullable column, a `CHECK` that deadline or duration exists, `LatePenalty` returning 0 without a deadline, null handling in each caller).

Defaults proposed: no tolerance on the duration; both clocks from Java `LocalDateTime.now()`; opening after the deadline is allowed and the C1 penalty applies; `start` gives 422 on a non-timed exercise, 404 on unknown exercise/student, 409 if already submitted; transcript keys (`durationMinutes`, `startedAt`, `timeUsed`) only for timed exercises, status `EN COURS` / `NON RENDU`; no new CSV column; criterion 3 proved by saving all GET responses before and diffing after, hiding `durationMinutes` when null.

**Decision**: analysis noted, decisions 1 to 4 still open. Nothing coded.

**Why**: as in C1, the difficulty is not the new feature but all the existing code that assumes a deadline always exists.

**Verification**: `git status` (C2 pushed) and a search for every use of `deadline` in the source. No code was run.

---
## Exchange 2 — Design decisions before coding

**Request**: decide the four critical points of exchange 1.

**Proposal**: see exchange 1 (new table `exercise_start`; a second `start` keeps the first start time; submitting without opening is refused; optional deadline handled in `LatePenalty` and each caller), plus the defaults listed there.

**Decision**: all four decisions and all the defaults accepted as proposed.

**Why**: without a unique start time per student the countdown could be restarted for unlimited time; refusing a submission with no start time is the only way to enforce the duration; and C1's single helper means the "no deadline" rule is written once.

**Verification**: none yet, nothing coded. Before coding, the AI saved the responses of all 26 existing GET requests (exercises, students, submissions, transcripts, CSV) to prove criterion 3 afterwards.

---

## Exchange 3 — Implementation and verification

**Request**: implement the decisions and test the five criteria.

**Proposal**:
- `schema.sql`: `deadline` nullable, `duration_minutes` (`CHECK > 0`), a `CHECK` that deadline or duration exists, and the table `exercise_start`.
- `Exercise.java`: field `durationMinutes`, hidden from the JSON when null (`@JsonInclude`) so existing exercises stay identical.
- `ExerciseController.java`: list/detail read a null deadline and the duration; `create()` accepts `durationMinutes` (positive integer, else 400) and requires a deadline or a duration; new `POST /exercises/{id}/start` (`INSERT … ON CONFLICT DO NOTHING`, 201 the first time and 200 with the same start time afterwards; 422 not timed, 404, 409 already submitted).
- `SubmissionController.java`: `submit()` refuses with 422 when the exercise was not opened or the duration is over; a null deadline is handled in `submit()`, `get()` and `grade()`.
- `LatePenalty.java`: `isLate()` and a null-safe `daysLate()`: no deadline means never late.
- `GradeReport.java`: `durationMinutes` and `startedAt` for timed exercises, `timeUsed` once submitted, status `EN COURS` / `NON RENDU`.
- `CsvExport.java`: empty `echeance` cell without deadline.

**Review remark from me**: the AI had used inline fully qualified names (`java.sql.Date` in the middle of methods). I asked for imports at the top of the file. Fixed in `ExerciseController` and `SubmissionController` (some of those were already in the code before C3).

**Decision**: kept. The error message of `create()` without deadline changed to "L'échéance (format AAAA-MM-JJ) ou la durée en minutes est obligatoire", because a duration is now an alternative.

**Why**: these are the minimal changes for the five criteria without reorganising the code.

**Verification** (`docker compose down` / `up -d` because `schema.sql` changed, `mvn spring-boot:run`, curl, psql):
- **Criterion 3**: the 26 GET responses saved before the change and after it are **identical** (`diff -r`), including exercises, transcripts and CSV.
- **Criterion 1**: duration only (201, `deadline: null`), both (201), deadline only (201); neither, `"abc"`, `0` and `2.5` give 400. A direct SQL insert without deadline or duration is rejected by the `CHECK`.
- **`start`**: not timed 422, unknown exercise or student 404, no `studentId` 400, first call 201, second call 200 with the same `startedAt`, after a submission 409.
- **Criterion 2**: submitting without opening gives 422 "il faut d'abord l'ouvrir"; after moving Bob's start back by 31 minutes (psql) on a 30 minute exercise, submitting gives 422 "Temps écoulé : la durée de 30 minute(s) s'est terminée le …".
- **Criterion 4**: "Partiel minute" (60 min + deadline moved to 2 days ago): Clara opens it and submits within the duration, `late: true`; graded 20/20 → `penaltyPercent: 20`, `grade: 16.0`. The C1 penalty still applies.
- **Criterion 5**: transcript: Clara `timeUsed: "0 min 3 s"`; David (no-deadline exercise) `timeUsed` and grade 14.0; Felix (opened, 30 min not over) `EN COURS`; Emma (opened 40 minutes ago) `NON RENDU`.
- A no-deadline submission can be graded without penalty, and the CSV shows an empty `echeance` for it.
- Demo data reset afterwards with `docker compose down`.

---

## Summary

**Files changed**:
- `src/main/resources/schema.sql`: optional deadline, `duration_minutes`, the two `CHECK`s, table `exercise_start`.
- `src/main/java/hei/school/Exercise.java`: `durationMinutes`.
- `src/main/java/hei/school/ExerciseController.java`: read with null deadline, create with duration, `POST /exercises/{id}/start`.
- `src/main/java/hei/school/SubmissionController.java`: 422 checks in `submit()`, null deadline in `submit()`, `get()`, `grade()`.
- `src/main/java/hei/school/LatePenalty.java`: `isLate()`, null-safe `daysLate()`.
- `src/main/java/hei/school/GradeReport.java`: time used, `EN COURS`, null deadline.
- `src/main/java/hei/school/CsvExport.java`: null deadline.
- `AI-JOURNAL.md`: this section.

**What the AI proposed and what I kept**: all four decisions and defaults were kept. The only thing I corrected was the style of the imports.

**Where the AI helped**: finding all the places that assume a deadline before coding, and the before/after diff of 26 responses to prove criterion 3.

**What I take away**:
- One sentence of the brief ("or instead of its deadline") touched 6 Java files plus the schema, because all the code assumed a deadline always exists. About 20 lines read it.
- Thanks to C1, the "no deadline" rule is written once in `LatePenalty`, but each caller still has to read a nullable date: the same 4 lines are repeated in 5 places.
- The `deadline` value is read as `(Date) row.get("deadline")` in many places, with unchecked casts.

**Bad practices noticed, out of scope, not fixed**:
- Anyone can start another student's countdown, since there is no authentication.
- `start` duplicates the exercise/student lookup of `submit()`.
- `SELECT max(id)` after inserts, and the "already submitted" check is not atomic.
- `timeUsed` only appears for a submitted exercise.
