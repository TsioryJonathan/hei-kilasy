package hei.school;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;

/**
 * Single place where a grade out of 20 is computed, late penalty included.
 *
 * The deadline is a date: it is the end of that day. Every started day after it costs 10 % of the
 * grade, capped at 50 %. The result is rounded once (half up, 1 decimal) and is never negative.
 */
public final class LatePenalty {

    private static final int PERCENT_PER_DAY = 10;
    private static final int MAX_PERCENT = 50;

    private LatePenalty() {
    }

    /** True when submitted after the deadline day. An exercise without deadline is never late. */
    public static boolean isLate(LocalDate deadline, LocalDateTime submittedAt) {
        return deadline != null && submittedAt.toLocalDate().isAfter(deadline);
    }

    /** Started days of delay: 0 on or before the deadline day, or without deadline. */
    public static long daysLate(LocalDate deadline, LocalDateTime submittedAt) {
        if (deadline == null) {
            return 0;
        }
        return Math.max(0, ChronoUnit.DAYS.between(deadline, submittedAt.toLocalDate()));
    }

    /** Penalty in percent, between 0 and 50. */
    public static int percent(LocalDate deadline, LocalDateTime submittedAt) {
        return (int) Math.min(daysLate(deadline, submittedAt) * PERCENT_PER_DAY, MAX_PERCENT);
    }

    /** Grade out of 20 before any penalty, rounded to 1 decimal. */
    public static BigDecimal gradeBeforePenalty(BigDecimal points, BigDecimal maxPoints) {
        return grade(points, maxPoints, 0);
    }

    /** Grade out of 20 with the late penalty applied. */
    public static BigDecimal grade(BigDecimal points, BigDecimal maxPoints, LocalDate deadline,
            LocalDateTime submittedAt) {
        return grade(points, maxPoints, percent(deadline, submittedAt));
    }

    private static BigDecimal grade(BigDecimal points, BigDecimal maxPoints, int penaltyPercent) {
        // points / max * 20 * (100 - penalty) / 100, computed exactly and rounded only once
        return points.multiply(BigDecimal.valueOf(20L * (100 - penaltyPercent)))
                .divide(maxPoints.multiply(BigDecimal.valueOf(100)), 1, RoundingMode.HALF_UP)
                .max(BigDecimal.ZERO);
    }
}
