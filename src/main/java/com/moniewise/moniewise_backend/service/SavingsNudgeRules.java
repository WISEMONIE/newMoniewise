package com.moniewise.moniewise_backend.service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.format.TextStyle;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * "Remind me to save" and "Cheer me on" for a savings.
 *
 * Reminders: every week or every 2 weeks on a weekday (1 = Monday ... 7 =
 * Sunday), or every month on the 1st, 15th or 28th. NONE sends none. The day
 * before and unlock day reminders are separate and always stay.
 *
 * Streak: each reminder period (week, 2 weeks or month, counted from the
 * savings start) with at least one top-up. A top-up in the period right after
 * the last one adds one; a gap starts again at 1.
 *
 * Cheers: a push the first time the savings reaches 25, 50 or 75 percent of
 * its goal, for the marks the user picked. 100 percent has its own message.
 */
public final class SavingsNudgeRules {

    public static final String WEEK = "WEEK";
    public static final String TWO_WEEKS = "TWO_WEEKS";
    public static final String MONTH = "MONTH";
    public static final String NONE = "NONE";
    public static final Set<Integer> MONTH_DAYS = Set.of(1, 15, 28);
    public static final List<Integer> CHEER_MARKS = List.of(25, 50, 75);

    private SavingsNudgeRules() {
    }

    public static String normalEvery(String every) {
        return every == null ? null : every.trim().toUpperCase(Locale.ROOT);
    }

    /** Why these reminder choices cannot be used, or null when they can. */
    public static String rejection(String every, Integer day, BigDecimal amount) {
        String e = normalEvery(every);
        if (e == null || NONE.equals(e)) {
            return null;
        }
        if (!WEEK.equals(e) && !TWO_WEEKS.equals(e) && !MONTH.equals(e)) {
            return "Choose every week, every 2 weeks, every month or no reminders.";
        }
        if (day == null) {
            return "Choose the day for your reminder.";
        }
        if (MONTH.equals(e) ? !MONTH_DAYS.contains(day) : (day < 1 || day > 7)) {
            return MONTH.equals(e) ? "Choose the 1st, 15th or 28th." : "Choose a day from Monday to Sunday.";
        }
        if (amount != null && amount.signum() < 0) {
            return "The amount to save cannot be below zero.";
        }
        return null;
    }

    /** Is today a saving day for this savings? */
    public static boolean isSavingDay(String every, Integer day, LocalDate start, LocalDate today) {
        String e = normalEvery(every);
        if (e == null || day == null || today == null) {
            return false;
        }
        switch (e) {
            case WEEK:
                return today.getDayOfWeek().getValue() == day;
            case TWO_WEEKS: {
                if (today.getDayOfWeek().getValue() != day) {
                    return false;
                }
                LocalDate first = firstWeekdayOnOrAfter(start == null ? today : start, day);
                long weeks = ChronoUnit.WEEKS.between(first, today);
                return !today.isBefore(first) && weeks % 2 == 0;
            }
            case MONTH:
                return today.getDayOfMonth() == day;
            default:
                return false;
        }
    }

    /** Which reminder period a date falls in, counted from the start. Weekly when no reminders are set. */
    public static long period(String every, LocalDate start, LocalDate date) {
        String e = normalEvery(every);
        long days = Math.max(0, ChronoUnit.DAYS.between(start, date));
        if (TWO_WEEKS.equals(e)) {
            return days / 14;
        }
        if (MONTH.equals(e)) {
            return Math.max(0, ChronoUnit.MONTHS.between(start.withDayOfMonth(1), date.withDayOfMonth(1)));
        }
        return days / 7;
    }

    /** The streak after a top-up in {@code period}. */
    public static int streakAfterSave(int streak, Long lastPeriod, long period) {
        if (lastPeriod == null || streak <= 0) {
            return 1;
        }
        if (lastPeriod == period) {
            return streak;
        }
        return lastPeriod == period - 1 ? streak + 1 : 1;
    }

    /** Marks newly reached, lowest first. */
    public static List<Integer> newMarks(Set<Integer> chosen, int cheeredUpTo, BigDecimal balance, BigDecimal goal) {
        List<Integer> out = new ArrayList<>();
        if (chosen == null || goal == null || goal.signum() <= 0 || balance == null) {
            return out;
        }
        BigDecimal pct = balance.multiply(BigDecimal.valueOf(100)).divide(goal, 2, RoundingMode.DOWN);
        for (int mark : CHEER_MARKS) {
            if (chosen.contains(mark) && mark > cheeredUpTo && pct.compareTo(BigDecimal.valueOf(mark)) >= 0) {
                out.add(mark);
            }
        }
        return out;
    }

    /** The highest mark reached so far, chosen or not, so an unchosen mark is never sent later. */
    public static int reachedUpTo(int cheeredUpTo, BigDecimal balance, BigDecimal goal) {
        if (goal == null || goal.signum() <= 0 || balance == null) {
            return cheeredUpTo;
        }
        BigDecimal pct = balance.multiply(BigDecimal.valueOf(100)).divide(goal, 2, RoundingMode.DOWN);
        int best = cheeredUpTo;
        for (int mark : CHEER_MARKS) {
            if (pct.compareTo(BigDecimal.valueOf(mark)) >= 0) {
                best = Math.max(best, mark);
            }
        }
        return best;
    }

    public static String cheerTitle(int mark, String name) {
        return switch (mark) {
            case 25 -> "A quarter of the way to " + name + "!";
            case 50 -> "Halfway to " + name + "!";
            case 75 -> "Three quarters of the way to " + name + "!";
            default -> name + " is growing!";
        };
    }

    public static String reminderTitle(String every, LocalDate today) {
        if (MONTH.equals(normalEvery(every))) {
            return "Today is saving day";
        }
        return today.getDayOfWeek().getDisplayName(TextStyle.FULL, Locale.ENGLISH) + " is saving day";
    }

    public static String reminderMessage(String name, BigDecimal amount, BigDecimal saved, BigDecimal goal) {
        String put = amount != null && amount.signum() > 0
                ? "Put " + ReleaseCopy.naira(amount) + " in " + name + " today."
                : "Put something in " + name + " today.";
        return put + " You have " + ReleaseCopy.naira(saved) + " of " + ReleaseCopy.naira(goal) + ".";
    }

    private static LocalDate firstWeekdayOnOrAfter(LocalDate from, int day) {
        LocalDate d = from;
        while (d.getDayOfWeek() != DayOfWeek.of(day)) {
            d = d.plusDays(1);
        }
        return d;
    }
}
