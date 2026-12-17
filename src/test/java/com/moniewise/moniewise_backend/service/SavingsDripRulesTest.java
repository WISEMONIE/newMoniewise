package com.moniewise.moniewise_backend.service;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class SavingsDripRulesTest {

    private static final LocalDate START = LocalDate.of(2027, 1, 31);

    @Test
    void weeklyDaysAreEverySevenDaysFromTheStart() {
        List<LocalDate> d = SavingsDripRules.days(START, START.plusDays(20), "week");
        assertEquals(List.of(START, START.plusDays(7), START.plusDays(14)), d);
        assertEquals(1, SavingsDripRules.days(START, START.plusDays(6), "week").size());
    }

    @Test
    void monthlyKeepsTheStartDayAndShortMonthsUseTheirLastDay() {
        List<LocalDate> d = SavingsDripRules.days(START, LocalDate.of(2027, 4, 30), "month");
        assertEquals(List.of(START, LocalDate.of(2027, 2, 28), LocalDate.of(2027, 3, 31), LocalDate.of(2027, 4, 30)), d);
    }

    @Test
    void everyThreeMonths() {
        assertEquals(List.of(START, LocalDate.of(2027, 4, 30), LocalDate.of(2027, 7, 31)),
                SavingsDripRules.days(START, LocalDate.of(2027, 10, 29), "quarter"));
    }

    @Test
    void aChoiceThatMovesOnlyOnceIsRefused() {
        assertNotNull(SavingsDripRules.rejection(START, START.plusDays(12), "week"), "13 days: every week needs 14");
        assertNull(SavingsDripRules.rejection(START, START.plusDays(13), "week"));
        assertNotNull(SavingsDripRules.rejection(START, START.plusDays(27), "month"));
        assertNull(SavingsDripRules.rejection(START, LocalDate.of(2027, 2, 28), "month"));
        assertNotNull(SavingsDripRules.rejection(START, START, "daily"));
    }

    @Test
    void theSavingsMustStillBeLockedOnTheLastDay() {
        LocalDate end = START.plusDays(20); // last day START+14
        assertNotNull(SavingsDripRules.maturityRejection(START, end, "week", START.plusDays(14), "Rent"));
        assertNull(SavingsDripRules.maturityRejection(START, end, "week", START.plusDays(15), "Rent"));
    }

    @Test
    void sharesAddUpToEveryKobo() {
        BigDecimal left = new BigDecimal("10000.00");
        BigDecimal moved = BigDecimal.ZERO;
        for (int daysLeft = 3; daysLeft >= 1; daysLeft--) {
            BigDecimal s = SavingsDripRules.share(left, daysLeft);
            moved = moved.add(s);
            left = left.subtract(s);
        }
        assertEquals(0, new BigDecimal("10000.00").compareTo(moved));
        assertEquals(0, BigDecimal.ZERO.compareTo(left));
        assertEquals(new BigDecimal("3333.33"), SavingsDripRules.share(new BigDecimal("10000"), 3));
    }

    @Test
    void nextRunIsNineAmOrNowWhenNineHasPassed() {
        LocalDate end = START.plusDays(20);
        assertEquals(START.atTime(9, 0), SavingsDripRules.nextRun(START, end, "week", START.atTime(7, 0)));
        LocalDateTime late = START.atTime(15, 30);
        assertEquals(late, SavingsDripRules.nextRun(START, end, "week", late));
        assertEquals(START.plusDays(7).atTime(9, 0), SavingsDripRules.nextRun(START, end, "week", START.plusDays(1).atTime(8, 0)));
        assertNull(SavingsDripRules.nextRun(START, end, "week", START.plusDays(15).atTime(8, 0)));
        assertEquals(2, SavingsDripRules.daysLeft(START, end, "week", START.plusDays(7)));
    }

    @Test
    void onlyDripSweepsCount() {
        assertTrue(SavingsDripRules.isDrip(Map.of("type", "savings_sweep", "sweepMode", "drip")));
        assertFalse(SavingsDripRules.isDrip(Map.of("type", "savings_sweep")));
        assertFalse(SavingsDripRules.isDrip(Map.of("type", "weekly", "sweepMode", "drip")));
    }
}
