package com.moniewise.moniewise_backend.service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.Set;

/**
 * Short words for envelope releases. Money released stays spendable until the
 * next release; what is left then moves to later releases.
 */
public final class ReleaseCopy {

    /** Remind only when at least this much is left. */
    public static final BigDecimal REMINDER_MINIMUM = new BigDecimal("500");
    /** Remind this long before the next release. */
    public static final Duration REMINDER_LEAD = Duration.ofHours(3);
    /** Plans whose leftover moves at the next release. Daily is left out: a push every day is too many. */
    private static final Set<String> REMINDER_PLANS = Set.of("dynamic", "interval", "weekly", MonthsReleaseRules.TYPE);

    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("EEE, MMM d", Locale.ENGLISH);

    private ReleaseCopy() {
    }

    public static String naira(BigDecimal amount) {
        BigDecimal a = (amount == null ? BigDecimal.ZERO : amount).setScale(2, RoundingMode.HALF_UP);
        boolean whole = a.remainder(BigDecimal.ONE).signum() == 0;
        return "₦" + String.format(Locale.ENGLISH, whole ? "%,.0f" : "%,.2f", a);
    }

    /** "11 PM", "8:30 AM", "midnight". */
    public static String time(LocalDateTime at) {
        if (at.getHour() == 0 && at.getMinute() == 0) {
            return "midnight";
        }
        String pattern = at.getMinute() == 0 ? "h a" : "h:mm a";
        return at.format(DateTimeFormatter.ofPattern(pattern, Locale.ENGLISH));
    }

    /** "Sun, Dec 6, 11 PM". */
    public static String dayAndTime(LocalDateTime at) {
        return at.format(DAY) + ", " + time(at);
    }

    public static String releasedTitle(String envelopeName, BigDecimal amount) {
        return envelopeName + ": " + naira(amount) + " is ready";
    }

    /** When there is no next release, the money is spendable until the budget ends. */
    public static String releasedMessage(LocalDateTime nextRelease, LocalDate budgetEnd) {
        if (nextRelease != null) {
            return "Spend it by " + dayAndTime(nextRelease) + ".";
        }
        if (budgetEnd != null) {
            return "Spend it by " + budgetEnd.format(DAY) + ".";
        }
        return "Ready to spend.";
    }

    public static String reminderTitle(String envelopeName, BigDecimal left) {
        return naira(left) + " left in " + envelopeName;
    }

    public static String reminderMessage(LocalDateTime nextRelease) {
        return "Spend it by " + time(nextRelease) + ", or it moves to later releases.";
    }

    public static boolean dueForReminder(String plan, BigDecimal left, LocalDateTime nextRelease, LocalDateTime now) {
        return plan != null && REMINDER_PLANS.contains(plan.toLowerCase(Locale.ROOT))
                && left != null && left.compareTo(REMINDER_MINIMUM) >= 0
                && nextRelease != null && nextRelease.isAfter(now)
                && !nextRelease.isAfter(now.plus(REMINDER_LEAD));
    }
}
