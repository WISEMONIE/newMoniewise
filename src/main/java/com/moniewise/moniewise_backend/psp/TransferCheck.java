package com.moniewise.moniewise_backend.psp;

import java.math.BigDecimal;
import java.util.Objects;

/**
 * What the bank says happened to one transfer.
 *
 * @param state     the answer, in our words
 * @param code      the bank's own code, otherwise null
 * @param sessionId the bank's own reference when it gave one, otherwise null
 * @param amount    the amount the bank has for it, otherwise null
 * @param detail    the bank's code and words, for our logs only
 */
public record TransferCheck(State state, String code, String sessionId, BigDecimal amount, String detail) {

    public enum State {
        /** The bank says the money reached the receiver. */
        PAID,
        /** The bank is still working on it. */
        PENDING,
        /** The bank says it did not pay. */
        NOT_PAID,
        /** The bank answered, but not with a yes or a no (for example "unable to locate record"). */
        UNCLEAR,
        /** We could not ask: no connection, our bank login expired, or the bank is having trouble. */
        NO_ANSWER
    }

    public static TransferCheck of(State state) {
        return of(state, null);
    }

    public static TransferCheck of(State state, String detail) {
        return new TransferCheck(state, null, null, null, detail);
    }

    /**
     * True when the answer carries details only a real record has: our amount, or the bank's own
     * reference. A bare "ok" may only mean that our question was fine, and our own reference coming
     * back proves nothing, because we sent it.
     */
    public boolean isAbout(String askedWith, BigDecimal ourAmount) {
        if (amount != null) {
            return ourAmount != null && amount.abs().compareTo(ourAmount.abs()) == 0;
        }
        return sessionId != null && !sessionId.equals(askedWith);
    }

    /** True when the bank has a record under this reference but for another amount. A person must look. */
    public boolean isForAnotherAmount(BigDecimal ourAmount) {
        return amount != null && ourAmount != null && amount.abs().compareTo(ourAmount.abs()) != 0;
    }

    /** True when both answers say the same thing, whatever the reference was. */
    public boolean saysTheSameAs(TransferCheck other) {
        return state == other.state && Objects.equals(code, other.code)
                && amount == null && other.amount == null;
    }
}
