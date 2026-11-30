package com.moniewise.moniewise_backend.service;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A "dynamic" envelope releases on chosen weekdays at a set time. Money
 * released stays spendable until the next release.
 */
class DynamicReleaseWindowTest {

    private static final LocalTime ELEVEN_PM = LocalTime.of(23, 0);
    private static final LocalDate SUN_NOV_29 = LocalDate.of(2026, 11, 29);

    @Test
    void sundayNightsReleaseIsStillSpendableOnMonday() {
        // The reported case: budget Nov 29 - Dec 19, Transport releases Sundays at 11 PM.
        LocalDateTime mondayMorning = LocalDateTime.of(2026, 11, 30, 6, 18);
        LocalDateTime start = EnvelopeService.dynamicPeriodStart(mondayMorning, List.of("SUNDAY"), ELEVEN_PM,
                SUN_NOV_29.atTime(ELEVEN_PM), SUN_NOV_29);
        assertEquals(SUN_NOV_29.atTime(ELEVEN_PM), start, "the window opened at Sunday's release, so Monday can spend");
    }

    @Test
    void stillSpendableLateInTheWeekUntilTheNextRelease() {
        LocalDateTime saturday = LocalDateTime.of(2026, 12, 5, 21, 0);
        assertEquals(SUN_NOV_29.atTime(ELEVEN_PM), EnvelopeService.dynamicPeriodStart(saturday, List.of("sunday"),
                ELEVEN_PM, SUN_NOV_29.atTime(ELEVEN_PM), SUN_NOV_29));
    }

    @Test
    void theNextReleaseOpensANewWindowEvenBeforeItsTaskRecordsIt() {
        LocalDateTime nextSundayLate = LocalDateTime.of(2026, 12, 6, 23, 5);
        assertEquals(LocalDate.of(2026, 12, 6).atTime(ELEVEN_PM), EnvelopeService.dynamicPeriodStart(nextSundayLate,
                List.of("SUNDAY"), ELEVEN_PM, SUN_NOV_29.atTime(ELEVEN_PM), SUN_NOV_29));
    }

    @Test
    void beforeTheFirstReleaseNothingIsSpendable() {
        LocalDateTime sundayAfternoon = SUN_NOV_29.atTime(15, 0);
        assertNull(EnvelopeService.dynamicPeriodStart(sundayAfternoon, List.of("SUNDAY"), ELEVEN_PM, null, SUN_NOV_29),
                "last week's Sunday was before the budget began");
    }

    @Test
    void aStartingPocketGivenAtActivationCountsFromThatMoment() {
        // Budget began on a Wednesday; activation released a starting pocket then.
        LocalDate wed = LocalDate.of(2026, 12, 2);
        LocalDateTime activation = wed.atTime(9, 30);
        LocalDateTime friday = LocalDateTime.of(2026, 12, 4, 12, 0);
        assertEquals(activation, EnvelopeService.dynamicPeriodStart(friday, List.of("SUNDAY"), ELEVEN_PM, activation, wed));
    }

    @Test
    void withSeveralReleaseDaysTheLatestOneCounts() {
        LocalDateTime thursdayEvening = LocalDateTime.of(2026, 12, 3, 20, 0);
        LocalTime eight = LocalTime.of(8, 0);
        assertEquals(LocalDate.of(2026, 12, 3).atTime(eight), EnvelopeService.dynamicPeriodStart(thursdayEvening,
                List.of("MONDAY", "THURSDAY"), eight, LocalDate.of(2026, 11, 30).atTime(eight), SUN_NOV_29));
    }

    @Test
    void noDaysChosenFallsBackToTheLastActualRelease() {
        LocalDateTime last = SUN_NOV_29.atTime(ELEVEN_PM);
        assertEquals(last, EnvelopeService.dynamicPeriodStart(LocalDateTime.of(2026, 12, 1, 9, 0), List.of(),
                ELEVEN_PM, last, SUN_NOV_29));
        assertNull(EnvelopeService.dynamicPeriodStart(LocalDateTime.of(2026, 12, 1, 9, 0), null, ELEVEN_PM, null, SUN_NOV_29));
    }
}
