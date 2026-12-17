package com.moniewise.moniewise_backend.service;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class MonthsReleaseRulesTest {

    private static final LocalTime EIGHT = LocalTime.of(8, 0);

    @Test
    void datesCountFromTheStartDayWithoutDrift() {
        LocalDate start = LocalDate.of(2027, 1, 31);
        assertEquals(LocalDate.of(2027, 2, 28), MonthsReleaseRules.slot(start, 1, 1));
        assertEquals(LocalDate.of(2027, 3, 31), MonthsReleaseRules.slot(start, 2, 1));
        assertEquals(LocalDate.of(2027, 4, 30), MonthsReleaseRules.slot(start, 3, 1));
    }

    @Test
    void countsOpeningsIncludingTheStartAndTheEndDay() {
        LocalDate start = LocalDate.of(2027, 1, 17);
        assertEquals(4, MonthsReleaseRules.releaseCount(start, LocalDate.of(2027, 4, 17), 1));
        assertEquals(3, MonthsReleaseRules.releaseCount(start, LocalDate.of(2027, 4, 16), 1));
        assertEquals(2, MonthsReleaseRules.releaseCount(start, LocalDate.of(2027, 4, 16), 2));
        assertEquals(2, MonthsReleaseRules.releaseCount(start, LocalDate.of(2029, 1, 16), 12));
        assertEquals(3, MonthsReleaseRules.releaseCount(start, LocalDate.of(2029, 1, 17), 12));
    }

    @Test
    void onlyOffersAGapThatOpensAtLeastTwice() {
        LocalDate start = LocalDate.of(2027, 1, 17);
        LocalDate twoMonths = LocalDate.of(2027, 3, 16);
        assertNull(MonthsReleaseRules.rejection(start, twoMonths, 1));
        assertNotNull(MonthsReleaseRules.rejection(start, twoMonths, 2));
        assertNotNull(MonthsReleaseRules.rejection(start, LocalDate.of(2027, 2, 15), 1));
        assertNull(MonthsReleaseRules.rejection(start, LocalDate.of(2028, 1, 17), 12));
        assertNotNull(MonthsReleaseRules.rejection(start, LocalDate.of(2028, 1, 16), 12));
    }

    @Test
    void refusesGapsThatAreNotOnTheList() {
        LocalDate start = LocalDate.of(2027, 1, 1);
        LocalDate end = LocalDate.of(2029, 1, 1);
        for (int bad : new int[]{-1, 0, 4, 5, 7, 24}) {
            assertEquals("Choose every 1, 2, 3, 6 or 12 months.",
                    MonthsReleaseRules.rejection(start, end, bad), "gap " + bad);
        }
        assertThrows(IllegalArgumentException.class, () -> MonthsReleaseRules.validate(start, end, 5));
    }

    @Test
    void firstOpeningIsTheStartDayAtTheChosenTime() {
        LocalDate start = LocalDate.of(2027, 1, 17);
        LocalDateTime next = MonthsReleaseRules.nextDisbursement(start, LocalDate.of(2027, 7, 16),
                null, LocalDateTime.of(2027, 1, 17, 6, 0), EIGHT, 2, null);
        assertEquals(LocalDateTime.of(2027, 1, 17, 8, 0), next);
    }

    @Test
    void afterAReleaseTheNextOneIsNMonthsOn() {
        LocalDate start = LocalDate.of(2027, 1, 17);
        LocalDateTime next = MonthsReleaseRules.nextDisbursement(start, LocalDate.of(2027, 7, 16),
                LocalDateTime.of(2027, 1, 17, 8, 0), LocalDateTime.of(2027, 1, 17, 8, 1), EIGHT, 2, null);
        assertEquals(LocalDateTime.of(2027, 3, 17, 8, 0), next);
    }

    @Test
    void aMissedOpeningIsNotRepeatedAndNothingOpensAfterTheEnd() {
        LocalDate start = LocalDate.of(2027, 1, 17);
        LocalDate end = LocalDate.of(2027, 5, 16);
        LocalDateTime next = MonthsReleaseRules.nextDisbursement(start, end,
                LocalDateTime.of(2027, 1, 17, 8, 0), LocalDateTime.of(2027, 4, 1, 9, 0), EIGHT, 1, null);
        assertEquals(LocalDateTime.of(2027, 4, 17, 8, 0), next);
        assertNull(MonthsReleaseRules.nextDisbursement(start, end,
                LocalDateTime.of(2027, 4, 17, 8, 0), LocalDateTime.of(2027, 4, 17, 9, 0), EIGHT, 1, null));
    }

    @Test
    void windowStaysOpenUntilTheNextOpeningDay() {
        LocalDate origin = LocalDate.of(2027, 1, 17);
        LocalDate last = LocalDate.of(2027, 1, 17);
        assertTrue(MonthsReleaseRules.alreadyReleasedThisWindow(last, LocalDate.of(2027, 3, 16), 2, origin));
        assertFalse(MonthsReleaseRules.alreadyReleasedThisWindow(last, LocalDate.of(2027, 3, 17), 2, origin));
        assertFalse(MonthsReleaseRules.alreadyReleasedThisWindow(null, LocalDate.of(2027, 3, 17), 2, origin));
    }

    @Test
    void periodStartIsTheLatestOpeningDay() {
        LocalDate origin = LocalDate.of(2027, 1, 17);
        assertEquals(origin, MonthsReleaseRules.periodStart(origin, LocalDate.of(2027, 3, 16), 3));
        assertEquals(LocalDate.of(2027, 4, 17), MonthsReleaseRules.periodStart(origin, LocalDate.of(2027, 4, 17), 3));
        assertNull(MonthsReleaseRules.periodStart(origin, LocalDate.of(2027, 1, 16), 3));
    }

    @Test
    void lastReleaseIsKnown() {
        LocalDate origin = LocalDate.of(2027, 1, 17);
        LocalDate end = LocalDate.of(2027, 7, 16);
        assertFalse(MonthsReleaseRules.isLastRelease(LocalDate.of(2027, 3, 17), end, 2, origin));
        assertTrue(MonthsReleaseRules.isLastRelease(LocalDate.of(2027, 5, 17), end, 2, origin));
    }

    @Test
    void countsOnlyWhatIsLeftFromAGivenDay() {
        LocalDate origin = LocalDate.of(2027, 1, 17);
        LocalDate end = LocalDate.of(2027, 12, 31);
        assertEquals(4, MonthsReleaseRules.releaseCountOnGrid(origin, origin, end, 3));
        assertEquals(3, MonthsReleaseRules.releaseCountOnGrid(origin, LocalDate.of(2027, 1, 18), end, 3));
    }

    @Test
    void readsKeysSafely() {
        assertEquals(3, MonthsReleaseRules.readEveryMonths(Map.of("everyMonths", 3)));
        assertEquals(6, MonthsReleaseRules.readEveryMonths(Map.of("everyMonths", "6")));
        assertEquals(-1, MonthsReleaseRules.readEveryMonths(Map.of("everyMonths", 2.5)));
        assertEquals(-1, MonthsReleaseRules.readEveryMonths(Map.of()));
        assertEquals(LocalDate.of(2027, 1, 17),
                MonthsReleaseRules.readAnchorDate(Map.of("monthsAnchorDate", "2027-01-17")));
        assertEquals(EIGHT, MonthsReleaseRules.readTime(Map.of()));
    }

    @Test
    void messageSaysWhenTheNextOneComes() {
        assertTrue(MonthsReleaseRules.successMessage("50,000.00", "Rent", false, "50,000.00", 3)
                .endsWith("arrives in 3 months."));
        assertTrue(MonthsReleaseRules.successMessage("50,000.00", "Rent", false, null, 12)
                .endsWith("arrives in a year."));
        assertTrue(MonthsReleaseRules.successMessage("50,000.00", "Rent", true, null, 1)
                .contains("last release"));
    }
}
