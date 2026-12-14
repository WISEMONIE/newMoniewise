package com.moniewise.moniewise_backend.dto.response;

import java.math.BigDecimal;

/** Where a customer's money is right now. The four parts always add up to {@link #total()}. */
public record WalletHoldings(BigDecimal budgets, BigDecimal savings, BigDecimal available, BigDecimal fees) {

    public WalletHoldings {
        budgets = budgets != null ? budgets : BigDecimal.ZERO;
        savings = savings != null ? savings : BigDecimal.ZERO;
        available = available != null ? available : BigDecimal.ZERO;
        fees = fees != null ? fees : BigDecimal.ZERO;
    }

    public BigDecimal total() {
        return budgets.add(savings).add(available).add(fees);
    }
}
