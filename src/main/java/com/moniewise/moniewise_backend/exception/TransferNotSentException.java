package com.moniewise.moniewise_backend.exception;

/**
 * The bank did not take the transfer, so the money is back where it came from. Not a fault of ours, and
 * asking again is safe. {@link #getMessage()} keeps the bank's own words for our records and logs; the
 * customer sees {@link #getUserMessage()}.
 */
public class TransferNotSentException extends RuntimeException {

    public static final String CODE = "TRANSFER_NOT_SENT";
    public static final String UNREACHABLE = "We couldn't reach the bank, so nothing was sent. Please try again.";
    public static final String REFUSED = "The bank did not take this transfer, so nothing was sent. Please try again.";

    private final String userMessage;

    public TransferNotSentException(String detail, String userMessage, Throwable cause) {
        super(detail, cause);
        this.userMessage = userMessage;
    }

    /** The detail is already safe to show. */
    public TransferNotSentException(String message) {
        this(message, message, null);
    }

    public String getUserMessage() {
        return userMessage;
    }
}
