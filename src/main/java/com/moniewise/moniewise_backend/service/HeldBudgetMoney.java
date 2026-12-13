package com.moniewise.moniewise_backend.service;

import com.moniewise.moniewise_backend.entity.Budget;
import com.moniewise.moniewise_backend.entity.Envelope;
import com.moniewise.moniewise_backend.enums.BudgetStatus;

import java.math.BigDecimal;

/** Money an envelope holds for a payment that, in the end, was not made. */
final class HeldBudgetMoney {

    static final String TO_ENVELOPE = "envelope";
    static final String TO_WALLET = "wallet";

    private HeldBudgetMoney() {
    }

    /**
     * Gives the money back. It goes to the envelope, or to the wallet when the budget has ended or was
     * deleted in the meantime: its envelopes were emptied then, without the held part, and nobody can
     * reach them any more.
     *
     * <p>The caller holds the lock on the envelope and saves it.
     *
     * @param payment what did not go through, for the customer's history: "bank transfer"
     * @return where the money is now, {@link #TO_ENVELOPE} or {@link #TO_WALLET}
     */
    static String giveBack(Envelope envelope, BigDecimal amount, Long userId, String payment, WalletService wallets) {
        envelope.setHeldAmount(orZero(envelope.getHeldAmount()).subtract(amount).max(BigDecimal.ZERO));
        Budget budget = envelope.getBudget();
        if (budget != null
                && (budget.getStatus() == BudgetStatus.COMPLETED || budget.getStatus() == BudgetStatus.CANCELLED)) {
            wallets.fundWallet(userId, amount, String.format("Refund ₦%,.2f — %s failed after budget '%s' ended",
                    amount, payment, budget.getName() != null ? budget.getName() : budget.getId()), false);
            return TO_WALLET;
        }
        envelope.setRemainingAmount(orZero(envelope.getRemainingAmount()).add(amount));
        return TO_ENVELOPE;
    }

    private static BigDecimal orZero(BigDecimal value) {
        return value != null ? value : BigDecimal.ZERO;
    }
}
