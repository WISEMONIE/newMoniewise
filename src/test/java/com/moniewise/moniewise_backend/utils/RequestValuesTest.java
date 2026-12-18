package com.moniewise.moniewise_backend.utils;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.Collections;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class RequestValuesTest {

    private static String refused(org.junit.jupiter.api.function.Executable call) {
        return assertThrows(IllegalArgumentException.class, call).getMessage();
    }

    @Test
    void goodValuesComeThroughAsNumbersOrWords() {
        assertEquals(1500.5, RequestValues.amount(Map.of("amount", 1500.5)));
        assertEquals(500, RequestValues.amount(Map.of("amount", "500")));
        assertEquals(7L, RequestValues.id(Map.of("id", 7), "id", "x"));
        assertEquals(LocalDate.of(2027, 1, 31), RequestValues.date(Map.of("d", "2027-01-31"), "d", "x"));
    }

    @Test
    void whatIsMissingOrWrongIsSaidPlainly() {
        assertEquals("Enter an amount.", refused(() -> RequestValues.amount(Map.of())));
        assertEquals("Enter an amount.", refused(() -> RequestValues.amount(Collections.singletonMap("amount", null))));
        for (Object bad : new Object[]{"abc", -5, 0, "NaN", "Infinity"}) {
            assertEquals("Enter a valid amount.", refused(() -> RequestValues.amount(Map.of("amount", bad))));
        }
        assertEquals("Pick one.", refused(() -> RequestValues.id(Map.of("id", "abc"), "id", "Pick one.")));
        assertEquals("Pick a day.", refused(() -> RequestValues.date(Map.of("d", "31/01/2027"), "d", "Pick a day.")));
        assertEquals("Pick a day.", refused(() -> RequestValues.date(Map.of(), "d", "Pick a day.")));
    }
}
