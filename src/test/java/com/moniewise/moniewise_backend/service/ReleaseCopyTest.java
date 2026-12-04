package com.moniewise.moniewise_backend.service;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.*;

class ReleaseCopyTest {

    private static final LocalDateTime SUN_11PM = LocalDateTime.of(2026, 12, 6, 23, 0);

    @Test
    void releaseWordsAreShort() {
        assertEquals("Transport: ₦6,000 is ready", ReleaseCopy.releasedTitle("Transport", new BigDecimal("6000.00")));
        assertEquals("Spend it by Sun, Dec 6, 11 PM.", ReleaseCopy.releasedMessage(SUN_11PM, LocalDate.of(2026, 12, 19)));
        assertEquals("Spend it by Sat, Dec 19.", ReleaseCopy.releasedMessage(null, LocalDate.of(2026, 12, 19)),
                "the last release is spendable until the budget ends");
    }

    @Test
    void reminderWords() {
        assertEquals("₦1,200 left in Transport", ReleaseCopy.reminderTitle("Transport", new BigDecimal("1200")));
        assertEquals("Spend it by 11 PM, or it moves to later releases.", ReleaseCopy.reminderMessage(SUN_11PM));
        assertEquals("Spend it by midnight, or it moves to later releases.",
                ReleaseCopy.reminderMessage(LocalDateTime.of(2026, 12, 7, 0, 0)));
        assertEquals("₦612.50", ReleaseCopy.naira(new BigDecimal("612.5")));
        assertEquals("8:30 AM", ReleaseCopy.time(LocalDateTime.of(2026, 12, 7, 8, 30)));
    }

    @Test
    void remindsOnlyInTheLastThreeHoursFromFiveHundredAndNotForDaily() {
        LocalDateTime eightPm = SUN_11PM.minusHours(3);
        BigDecimal left = new BigDecimal("1200");
        assertTrue(ReleaseCopy.dueForReminder("dynamic", left, SUN_11PM, eightPm));
        assertTrue(ReleaseCopy.dueForReminder("interval", left, SUN_11PM, eightPm.plusHours(2)));
        assertTrue(ReleaseCopy.dueForReminder("weekly", new BigDecimal("500"), SUN_11PM, eightPm));
        assertFalse(ReleaseCopy.dueForReminder("dynamic", left, SUN_11PM, eightPm.minusMinutes(1)), "too early");
        assertFalse(ReleaseCopy.dueForReminder("dynamic", new BigDecimal("499.99"), SUN_11PM, eightPm), "under 500");
        assertFalse(ReleaseCopy.dueForReminder("daily", left, SUN_11PM, eightPm), "daily would push every day");
        assertFalse(ReleaseCopy.dueForReminder("dynamic", left, SUN_11PM, SUN_11PM), "release already happened");
        assertFalse(ReleaseCopy.dueForReminder("dynamic", left, null, eightPm));
    }
}
