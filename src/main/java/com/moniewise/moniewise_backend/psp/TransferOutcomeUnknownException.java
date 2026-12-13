package com.moniewise.moniewise_backend.psp;

/**
 * We asked the bank to send money and cannot say what it did: the line dropped,
 * it took too long to answer, or its answer says neither yes nor no.
 *
 * <p>The money may have left, so never refund because of this. Keep the money
 * held, tell the customer the transfer is processing, and ask the bank again
 * ({@code ProcessingTransferRecoveryScheduler} does that). A clear refusal is a plain
 * {@link RuntimeException}, and only that may be refunded at once.
 */
public class TransferOutcomeUnknownException extends RuntimeException {

    public TransferOutcomeUnknownException(String message) {
        super(message);
    }

    public TransferOutcomeUnknownException(String message, Throwable cause) {
        super(message, cause);
    }
}
