package com.moniewise.moniewise_backend.service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * "Send to my savings, bit by bit": a savings_sweep envelope that moves its
 * money into the savings on set days instead of all at once.
 *
 * Days count from the budget start: every 7 days, or the same day every 1 or
 * 3 months. Each day moves an equal share of what is left; the last day moves
 * everything that is left, so no kobo stays behind.
 */
public final class SavingsDripRules {

    public static final String MODE_KEY = "sweepMode";
    public static final String MODE_DRIP = "drip";
    public static final String EVERY_KEY = "dripEvery";
    public static final String WEEK = "week";
    public static final String MONTH = "month";
    public static final String QUARTER = "quarter";
    public static final String TASK_TYPE = "SAVINGS_DRIP";
    /** Money moves at 9 AM Lagos time on each day. */
    public static final LocalTime MOVE_TIME = LocalTime.of(9, 0);

    private SavingsDripRules() {
    }

    public static boolean isDrip(Map<String, Object> conditions) {
        return conditions != null
                && "savings_sweep".equalsIgnoreCase(String.valueOf(conditions.get("type")))
                && MODE_DRIP.equalsIgnoreCase(String.valueOf(conditions.get(MODE_KEY)));
    }

    public static String readEvery(Map<String, Object> conditions) {
        Object raw = conditions == null ? null : conditions.get(EVERY_KEY);
        return raw == null ? "" : raw.toString().trim().toLowerCase();
    }

    /** Every day money moves, from start to end, both included. */
    public static List<LocalDate> days(LocalDate start, LocalDate end, String every) {
        List<LocalDate> out = new ArrayList<>();
        if (start == null || end == null || end.isBefore(start)) {
            return out;
        }
        switch (every) {
            case WEEK -> {
                for (LocalDate d = start; !d.isAfter(end); d = d.plusDays(7)) {
                    out.add(d);
                }
            }
            case MONTH, QUARTER -> {
                int n = MONTH.equals(every) ? 1 : 3;
                for (int k = 0; ; k++) {
                    LocalDate d = start.plusMonths((long) k * n);
                    if (d.isAfter(end)) {
                        break;
                    }
                    out.add(d);
                }
            }
            default -> {
            }
        }
        return out;
    }

    /** Why this choice cannot be used, or null when it can. */
    public static String rejection(LocalDate start, LocalDate end, String every) {
        if (!WEEK.equals(every) && !MONTH.equals(every) && !QUARTER.equals(every)) {
            return "Choose every week, every month or every 3 months.";
        }
        boolean weekTooShort = WEEK.equals(every) && start != null && end != null
                && java.time.temporal.ChronoUnit.DAYS.between(start, end) + 1 < 14;
        if (weekTooShort || days(start, end, every).size() < 2) {
            return "This plan is too short to send money " + words(every)
                    + ". Choose All at once, or a shorter gap.";
        }
        return null;
    }

    /** Why this savings cannot take the money bit by bit, or null when it can. */
    public static String maturityRejection(LocalDate start, LocalDate end, String every,
                                           LocalDate maturity, String savingsName) {
        List<LocalDate> days = days(start, end, every);
        if (days.isEmpty() || maturity == null) {
            return null;
        }
        LocalDate last = days.get(days.size() - 1);
        if (!last.isBefore(maturity)) {
            return "'" + savingsName + "' unlocks on " + maturity
                    + ", before the last money would reach it on " + last
                    + ". Choose All at once, or a savings that unlocks later.";
        }
        return null;
    }

    /** The first moving day on or after {@code from}, or null when none is left. */
    public static LocalDate nextDayOnOrAfter(LocalDate start, LocalDate end, String every, LocalDate from) {
        for (LocalDate d : days(start, end, every)) {
            if (!d.isBefore(from)) {
                return d;
            }
        }
        return null;
    }

    /** When the next move should run: that day at 9 AM, or now when today's 9 AM has passed. */
    public static LocalDateTime nextRun(LocalDate start, LocalDate end, String every, LocalDateTime now) {
        LocalDate day = nextDayOnOrAfter(start, end, every, now.toLocalDate());
        if (day == null) {
            return null;
        }
        LocalDateTime at = day.atTime(MOVE_TIME);
        return at.isBefore(now) ? now : at;
    }

    /** How many moving days are left, counting {@code from} itself. */
    public static int daysLeft(LocalDate start, LocalDate end, String every, LocalDate from) {
        int left = 0;
        for (LocalDate d : days(start, end, every)) {
            if (!d.isBefore(from)) {
                left++;
            }
        }
        return left;
    }

    /** An equal share of what is left; the last day takes it all. Rounded down to the kobo. */
    public static BigDecimal share(BigDecimal left, int daysLeft) {
        if (left == null || left.signum() <= 0) {
            return BigDecimal.ZERO;
        }
        if (daysLeft <= 1) {
            return left;
        }
        return left.divide(BigDecimal.valueOf(daysLeft), 2, RoundingMode.DOWN);
    }

    public static String words(String every) {
        return switch (every) {
            case WEEK -> "every week";
            case MONTH -> "every month";
            case QUARTER -> "every 3 months";
            default -> "bit by bit";
        };
    }
}
