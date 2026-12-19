package com.moniewise.moniewise_backend.utils;

import org.apache.catalina.connector.ClientAbortException;

import java.io.EOFException;
import java.io.IOException;
import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;
import java.util.Locale;

public final class ExceptionClassifier {

    private ExceptionClassifier() {
    }

    public static boolean isDatabasePoolExhausted(Throwable throwable) {
        Throwable current = throwable;
        while (current != null) {
            if (current instanceof SQLTransientConnectionException) {
                return true;
            }

            String className = current.getClass().getName();
            String message = current.getMessage();
            if (containsIgnoreCase(className, "SQLTransientConnectionException")
                    || (containsIgnoreCase(message, "HikariPool")
                    && containsIgnoreCase(message, "Connection is not available"))
                    || (containsIgnoreCase(message, "Connection is not available")
                    && containsIgnoreCase(message, "request timed out"))) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    public static boolean isTransientConnectionError(Throwable throwable) {
        if (isDatabasePoolExhausted(throwable)) return true;
        Throwable current = throwable;
        while (current != null) {
            if (current instanceof EOFException) return true;
            if (current instanceof SQLException) {
                String state = ((SQLException) current).getSQLState();
                if (state != null && state.startsWith("08")) return true;
            }
            String message = current.getMessage();
            if (containsIgnoreCase(message, "connection has been closed")
                    || containsIgnoreCase(message, "connection is closed")
                    || containsIgnoreCase(message, "An I/O error occurred while sending to the backend")
                    || containsIgnoreCase(message, "Unable to commit against JDBC Connection")) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    /**
     * The app was closed or lost its network before our answer reached it. Only the line to the app
     * counts: "Broken pipe" on the line to a bank is a different thing and must stay an error. The
     * words are the same, so we look at whether it happened while writing our answer.
     */
    public static boolean isClientGone(Throwable throwable) {
        for (Throwable current = throwable; current != null; current = current.getCause()) {
            if (current instanceof ClientAbortException) return true;
            if (current instanceof IOException && happenedWritingOurAnswer(current)) return true;
        }
        return false;
    }

    private static boolean happenedWritingOurAnswer(Throwable fault) {
        // Where it was thrown: on the socket to the app, called by Tomcat's response buffer.
        boolean socket = false;
        for (StackTraceElement step : fault.getStackTrace()) {
            if (step.getClassName().startsWith("org.apache.coyote.http11.Http11OutputBuffer")) socket = true;
            if (step.getClassName().equals("org.apache.catalina.connector.OutputBuffer")) return socket;
        }
        return false;
    }

    /** Two requests needed the same records at the same moment and the database stopped this one. */
    public static boolean isLockConflict(Throwable throwable) {
        for (Throwable current = throwable; current != null; current = current.getCause()) {
            if (current instanceof SQLException) {
                String state = ((SQLException) current).getSQLState();
                if ("40P01".equals(state) || "40001".equals(state) || "55P03".equals(state)) return true;
            }
        }
        return false;
    }

    public static String rootCauseMessage(Throwable throwable) {
        Throwable root = throwable;
        while (root != null && root.getCause() != null) {
            root = root.getCause();
        }
        if (root == null) {
            return "unknown";
        }
        String message = root.getMessage();
        return message == null || message.isBlank()
                ? root.getClass().getSimpleName()
                : message;
    }

    private static boolean containsIgnoreCase(String value, String needle) {
        return value != null
                && needle != null
                && value.toLowerCase(Locale.ROOT).contains(needle.toLowerCase(Locale.ROOT));
    }
}
