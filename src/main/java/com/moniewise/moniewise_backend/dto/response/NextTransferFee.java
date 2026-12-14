package com.moniewise.moniewise_backend.dto.response;

import java.math.BigDecimal;

/**
 * What the next bank transfer from a budget will cost, and whether the customer can pay it.
 *
 * @param amount the fee, with the bank's charge and stamp duty
 */
public record NextTransferFee(BigDecimal amount, Status status) {

    public enum Status {
        /** It can be paid, and nothing needs to move. */
        COVERED,
        /** The fee money is short, but free wallet money can fill it. */
        TOP_UP,
        /** Fee money and free wallet money together are not enough. */
        LOW
    }
}
