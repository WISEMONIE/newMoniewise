package com.moniewise.moniewise_backend.service;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.Map;
import java.util.Set;

/**
 * "Monthly or longer" release rule (type {@code months}).
 *
 * Money opens on the plan's start date, then every 1, 2, 3, 6 or 12 months on the
 * same day of the month, at the chosen time. Each date is counted from the start
 * date itself (start + k x N months), so 31 Jan gives 28 Feb then 31 Mar, never a drift.
 * A plan only offers a gap that opens at least twice before the end date.
 *
 * The older calendar types (monthly, quarterly, biannual) are left exactly as they are.
 */
public final class MonthsReleaseRules {

    public static final String TYPE = "months";
    public static final Set<Integer> ALLOWED = Set.of(1, 2, 3, 6, 12);
    public static final String EVERY_KEY = "everyMonths";
    public static final String ANCHOR_KEY = "monthsAnchorDate";

    private MonthsReleaseRules() {
    }

    public static int readEveryMonths(Map<String, Object> conditions) {
        if (conditions == null) {
            return -1;
        }
        return IntervalReleaseRules.readIntervalDays(conditions.get(EVERY_KEY));
    }

    public static LocalTime readTime(Map<String, Object> conditions) {
        return IntervalReleaseRules.readTime(conditions);
    }

    public static LocalDate readAnchorDate(Map<String, Object> conditions) {
        if (conditions == null) {
            return null;
        }
        return IntervalReleaseRules.readAnchorDate(conditions.get(ANCHOR_KEY));
    }

    /** The k-th opening day counted from {@code origin}. */
    public static LocalDate slot(LocalDate origin, int k, int everyMonths) {
        return origin.plusMonths((long) k * everyMonths);
    }

    /** Opening days from {@code start} through {@code end}, both included. */
    public static int releaseCount(LocalDate start, LocalDate end, int everyMonths) {
        return releaseCountOnGrid(start, start, end, everyMonths);
    }

    /** Opening days on the grid that starts at {@code origin}, from {@code from} through {@code end}. */
    public static int releaseCountOnGrid(LocalDate origin, LocalDate from, LocalDate end, int everyMonths) {
        if (origin == null || from == null || end == null || everyMonths < 1 || end.isBefore(from)) {
            return 0;
        }
        int count = 0;
        for (int k = 0; k < 2000; k++) {
            LocalDate day = slot(origin, k, everyMonths);
            if (day.isAfter(end)) {
                break;
            }
            if (!day.isBefore(from)) {
                count++;
            }
        }
        return count;
    }

    /** @return a reason to refuse, in plain words, or null when the gap fits the plan. */
    public static String rejection(LocalDate start, LocalDate end, int everyMonths) {
        if (!ALLOWED.contains(everyMonths)) {
            return "Choose every 1, 2, 3, 6 or 12 months.";
        }
        if (start == null || end == null) {
            return "This plan needs a start and an end date.";
        }
        if (releaseCount(start, end, everyMonths) < 2) {
            String gap = everyMonths == 1 ? "every month"
                    : everyMonths == 12 ? "every year" : "every " + everyMonths + " months";
            return "This plan is too short to open " + gap + ". It has to open at least twice.";
        }
        return null;
    }

    public static void validate(LocalDate start, LocalDate end, int everyMonths) {
        String problem = rejection(start, end, everyMonths);
        if (problem != null) {
            throw new IllegalArgumentException(problem);
        }
    }

    /** Latest opening day on or before {@code day}; null when {@code day} is before the first one. */
    public static LocalDate periodStart(LocalDate origin, LocalDate day, int everyMonths) {
        if (origin == null || day == null || everyMonths < 1 || day.isBefore(origin)) {
            return null;
        }
        LocalDate found = origin;
        for (int k = 1; k < 2000; k++) {
            LocalDate next = slot(origin, k, everyMonths);
            if (next.isAfter(day)) {
                break;
            }
            found = next;
        }
        return found;
    }

    /** First opening day strictly after {@code after}. */
    public static LocalDate nextSlotAfter(LocalDate origin, LocalDate after, int everyMonths) {
        if (origin == null || after == null || everyMonths < 1) {
            return null;
        }
        for (int k = 0; k < 2000; k++) {
            LocalDate day = slot(origin, k, everyMonths);
            if (day.isAfter(after)) {
                return day;
            }
        }
        return null;
    }

    /** True while today is still inside the window the last release opened. */
    public static boolean alreadyReleasedThisWindow(LocalDate lastRelease, LocalDate today,
                                                    int everyMonths, LocalDate origin) {
        if (lastRelease == null || today == null || everyMonths < 1) {
            return false;
        }
        if (!today.isAfter(lastRelease)) {
            return true;
        }
        LocalDate next = nextSlotAfter(origin != null ? origin : lastRelease, lastRelease, everyMonths);
        return next == null || today.isBefore(next);
    }

    /**
     * Next opening strictly after {@code now} and on a day after the last release.
     * A missed opening is not repeated; only the next future one is scheduled.
     */
    public static LocalDateTime nextDisbursement(LocalDate budgetStart, LocalDate budgetEnd,
                                                 LocalDateTime lastDisbursedAt, LocalDateTime now,
                                                 LocalTime time, int everyMonths, LocalDate anchorDate) {
        if (budgetStart == null || budgetEnd == null || now == null || time == null || everyMonths < 1) {
            return null;
        }
        LocalDate origin = anchorDate != null ? anchorDate : budgetStart;
        LocalDate lastDate = lastDisbursedAt == null ? null : lastDisbursedAt.toLocalDate();
        for (int k = 0; k < 2000; k++) {
            LocalDate day = slot(origin, k, everyMonths);
            if (day.isAfter(budgetEnd)) {
                return null;
            }
            if (day.isBefore(budgetStart)) {
                continue;
            }
            LocalDateTime candidate = day.atTime(time);
            if (candidate.isAfter(now) && (lastDate == null || day.isAfter(lastDate))) {
                return candidate;
            }
        }
        return null;
    }

    public static boolean isLastRelease(LocalDate releaseDate, LocalDate budgetEnd,
                                        int everyMonths, LocalDate origin) {
        if (releaseDate == null || budgetEnd == null || everyMonths < 1) {
            return true;
        }
        LocalDate next = nextSlotAfter(origin != null ? origin : releaseDate, releaseDate, everyMonths);
        return next == null || next.isAfter(budgetEnd);
    }

    public static String gapWords(int everyMonths) {
        if (everyMonths == 1) return "next month";
        if (everyMonths == 12) return "in a year";
        return "in " + everyMonths + " months";
    }

    public static String successMessage(String amount, String envelopeName, boolean lastRelease,
                                        String nextAmount, int everyMonths) {
        String name = envelopeName == null || envelopeName.isBlank() ? "Envelope" : envelopeName;
        String shown = amount == null ? "0.00" : amount;
        if (lastRelease) {
            return "₦" + shown + " has been unlocked in your '" + name
                    + "' envelope. This is the last release for this budget.";
        }
        String following = nextAmount == null ? shown : nextAmount;
        return "₦" + shown + " has been unlocked in your '" + name
                + "' envelope. The next ₦" + following + " arrives " + gapWords(everyMonths) + ".";
    }
}
