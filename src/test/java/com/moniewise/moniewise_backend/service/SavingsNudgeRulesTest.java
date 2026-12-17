package com.moniewise.moniewise_backend.service;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class SavingsNudgeRulesTest {

    private static final LocalDate MON = LocalDate.of(2027, 1, 4); // a Monday

    @Test
    void choicesAreChecked() {
        assertNull(SavingsNudgeRules.rejection("NONE", null, null));
        assertNull(SavingsNudgeRules.rejection(null, null, null));
        assertNull(SavingsNudgeRules.rejection("week", 5, new BigDecimal("5000")));
        assertNull(SavingsNudgeRules.rejection("MONTH", 15, null));
        assertNotNull(SavingsNudgeRules.rejection("MONTH", 10, null));
        assertNotNull(SavingsNudgeRules.rejection("WEEK", 8, null));
        assertNotNull(SavingsNudgeRules.rejection("WEEK", null, null));
        assertNotNull(SavingsNudgeRules.rejection("DAILY", 1, null));
    }

    @Test
    void savingDays() {
        LocalDate fri = MON.plusDays(4);
        assertTrue(SavingsNudgeRules.isSavingDay("WEEK", 5, MON, fri));
        assertFalse(SavingsNudgeRules.isSavingDay("WEEK", 5, MON, fri.plusDays(1)));
        assertTrue(SavingsNudgeRules.isSavingDay("TWO_WEEKS", 5, MON, fri));
        assertFalse(SavingsNudgeRules.isSavingDay("TWO_WEEKS", 5, MON, fri.plusWeeks(1)));
        assertTrue(SavingsNudgeRules.isSavingDay("TWO_WEEKS", 5, MON, fri.plusWeeks(2)));
        assertTrue(SavingsNudgeRules.isSavingDay("MONTH", 15, MON, LocalDate.of(2027, 2, 15)));
        assertFalse(SavingsNudgeRules.isSavingDay("NONE", 5, MON, fri));
    }

    @Test
    void streakCountsPeriodsInARow() {
        assertEquals(1, SavingsNudgeRules.streakAfterSave(0, null, 0));
        assertEquals(1, SavingsNudgeRules.streakAfterSave(1, 0L, 0), "twice in a week is still one");
        assertEquals(2, SavingsNudgeRules.streakAfterSave(1, 0L, 1));
        assertEquals(3, SavingsNudgeRules.streakAfterSave(2, 1L, 2));
        assertEquals(1, SavingsNudgeRules.streakAfterSave(3, 2L, 4), "a missed week starts again");
        assertEquals(0, SavingsNudgeRules.period("WEEK", MON, MON.plusDays(6)));
        assertEquals(1, SavingsNudgeRules.period("WEEK", MON, MON.plusDays(7)));
        assertEquals(0, SavingsNudgeRules.period("TWO_WEEKS", MON, MON.plusDays(13)));
        assertEquals(1, SavingsNudgeRules.period("MONTH", MON, LocalDate.of(2027, 2, 1)));
    }

    @Test
    void cheersOnlyForChosenMarksAndOnlyOnce() {
        BigDecimal goal = new BigDecimal("100000");
        assertEquals(List.of(25, 50), SavingsNudgeRules.newMarks(Set.of(25, 50, 75), 0, new BigDecimal("50000"), goal));
        assertEquals(List.of(), SavingsNudgeRules.newMarks(Set.of(25, 50, 75), 50, new BigDecimal("60000"), goal));
        assertEquals(List.of(75), SavingsNudgeRules.newMarks(Set.of(75), 50, new BigDecimal("80000"), goal));
        assertEquals(List.of(), SavingsNudgeRules.newMarks(Set.of(50), 0, new BigDecimal("49999.99"), goal));
        assertEquals(50, SavingsNudgeRules.reachedUpTo(0, new BigDecimal("60000"), goal));
        assertEquals("Halfway to Rent!", SavingsNudgeRules.cheerTitle(50, "Rent"));
    }

    @Test
    void reminderWords() {
        assertEquals("Friday is saving day", SavingsNudgeRules.reminderTitle("WEEK", MON.plusDays(4)));
        assertEquals("Today is saving day", SavingsNudgeRules.reminderTitle("MONTH", MON));
        assertEquals("Put ₦5,000 in Rent today. You have ₦20,000 of ₦100,000.",
                SavingsNudgeRules.reminderMessage("Rent", new BigDecimal("5000"), new BigDecimal("20000"), new BigDecimal("100000")));
    }
}
