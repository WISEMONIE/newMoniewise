package com.moniewise.moniewise_backend.exception;

/** "Yes, that's me" for a check that is no longer waiting: it expired, or a newer one replaced it. */
public class BvnConfirmationException extends RuntimeException {

    public static final String CODE = "BVN_CONFIRMATION_GONE";

    public BvnConfirmationException() {
        super("This check has expired. Enter your BVN again.");
    }
}
