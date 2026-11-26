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
