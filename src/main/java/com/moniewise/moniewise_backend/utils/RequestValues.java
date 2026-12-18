package com.moniewise.moniewise_backend.utils;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.Map;

/** Reads a value the app sent. One that is missing or wrong is the request's fault, never a server error. */
public final class RequestValues {

    private RequestValues() {}

    public static double amount(Map<String, ?> body) {
        try {
            BigDecimal amount = new BigDecimal(text(body, "amount", "Enter an amount."));
            if (amount.signum() > 0) return amount.doubleValue();
        } catch (NumberFormatException notANumber) {
            // said below
        }
        throw new IllegalArgumentException("Enter a valid amount.");
    }

    public static Long id(Map<String, ?> body, String key, String message) {
        try {
            return Long.valueOf(text(body, key, message));
        } catch (NumberFormatException notANumber) {
            throw new IllegalArgumentException(message);
        }
    }

    public static LocalDate date(Map<String, ?> body, String key, String message) {
        try {
            return LocalDate.parse(text(body, key, message));
        } catch (DateTimeParseException notADate) {
            throw new IllegalArgumentException(message);
        }
    }

    public static String text(Map<String, ?> body, String key, String message) {
        Object value = body.get(key);
        if (value == null || value.toString().isBlank()) throw new IllegalArgumentException(message);
        return value.toString().trim();
    }
}
