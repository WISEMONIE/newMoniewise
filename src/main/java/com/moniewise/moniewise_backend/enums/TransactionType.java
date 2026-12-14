package com.moniewise.moniewise_backend.enums;

public enum TransactionType {
    BUDGET_COMPLETION_REFUND,
    WALLET_DEPOSIT,
    WALLET_DEDUCTION,
    ENVELOPE_DISBURSEMENT,
    DISBURSEMENT_REFUNDED,
    BUDGET_UNALLOCATED_REFUNDED,
    BUDGET_ALLOCATION,
    BUDGET_EXTENSION,
    STRICT_LOCK_ROLLBACK,
    BUDGET_CREATION_FEE,
    ENVELOPE_TO_ENVELOPE,
    ENVELOPE_TO_EXTERNAL,
    FAILED,
    USER_TO_USER,
    WALLET_TO_BUDGET,
    BUDGET_TOP_UP,
    WALLET_TO_EXTERNAL,
    WALLET_TO_USER,
    WALLET_DEPOSIT_FEE,
    ENVELOPE_TO_USER,
    USER_TO_ENVELOPE,
    ROLLOVER_REFUND,
    WALLET_WITHDRAWAL,
    WALLET_WITHDRAWAL_FEE,
    SAVINGS_DEPOSIT,
    SAVINGS_WITHDRAWAL,
    ENVELOPE_EXTERNAL_TRANSFER_FEE,
    P2P_RUBIES_SETTLEMENT,
    /**
     * Wallet-side debit log for the NIP + service fee charged at envelope-to-bank
     * transfer initiation.  Unlike the envelope-side {@link #ENVELOPE_EXTERNAL_TRANSFER_FEE}
     * (which is an internal accounting entry), this type IS user-visible — it
     * explains the wallet balance drop that accompanies an envelope transfer.
     *
     * <p>Reference pattern: {@code WFT-{envelopeTransferRef}}
     * Status lifecycle: PROCESSING (on initiation) → COMPLETED (on TSQ/webhook success)
     *                                              → FAILED    (on TSQ/webhook failure, fee refunded)
     */
    WALLET_ENVELOPE_TRANSFER_FEE,
    /**
     * Internal Rubies-to-Rubies P2P used to physically move the Moniewise markup fee
     * from the user's Rubies wallet into the Moniewise revenue wallet.
     * These transactions are platform-internal and must NOT appear in user-facing
     * transaction history (do not add to the findUserVisibleTransactions type set).
     * Reference pattern: REV-{originalTransferRef}
     */
    MARKUP_FEE_COLLECTION,

    /**
     * Internal Rubies-to-Rubies P2P used to physically move the full payment for an
     * airtime/data (VAS) purchase from the user's Rubies wallet into the Moniewise
     * revenue/internal wallet. Platform-internal — must NOT appear in user-facing
     * history. Reference pattern: REV-{vasReference}
     */
    VAS_PAYMENT_COLLECTION,

    /**
     * Internal Rubies-to-Rubies P2P used to physically move budget creation fees
     * from the user's Rubies wallet into the Moniewise revenue wallet.
     * Platform-internal — keep it out of user-facing transaction history.
     * Reference pattern: REV-{budgetFeeReference}
     */
    BUDGET_FEE_COLLECTION,

    /**
     * User-facing airtime/data (VAS) purchase — the debit that left the funding
     * envelope. Unlike {@link #VAS_PAYMENT_COLLECTION} (platform-internal), this IS
     * shown in the user's Activity and the envelope's history.
     * Reference pattern: {@code VAS-AT-...} / {@code VAS-DT-...}
     */
    VAS_PURCHASE,

    /**
     * User-facing wallet credit created by the reconciliation self-healer after
     * proving Rubies received a credit webhook we never processed.
     */
    RECONCILIATION_CREDIT,

    /**
     * Internal deduction from the revenue wallet to record the BaaS KYC/BVN
     * verification fee charged by Rubies at the provider level.
     * Platform-internal — must NOT appear in user-facing transaction history.
     * Reference pattern: KYC-BVN-{userId}-{timestamp}
     */
    KYC_BVN_FEE,

    /**
     * Internal deduction from the revenue wallet for the fee Rubies takes
     * when it opens a customer wallet. One row per user.
     * Reference pattern: WALLET-OPEN-{userId}
     * Platform-internal — keep it out of user-facing history.
     */
    WALLET_OPEN_FEE,

    /**
     * A posted line on the Rubies revenue-account statement that our own
     * collections did not already explain: a transfer out, a Rubies charge,
     * or an unknown credit. Platform-internal. Reference pattern: STMT-{rubies reference}.
     */
    REVENUE_STATEMENT_ENTRY,

    /**
     * Refund of the budget creation fee when a scheduled budget is cancelled
     * before activation. User-visible — shows in Activity.
     * Reference pattern: BUD-FEE-REFUND-{budgetId}-{timestamp}
     */
    BUDGET_CREATION_FEE_REFUND,

    /**
     * Free wallet money put into the customer's own fee reserve for their next transfer. Shown in
     * Activity, but never counted as spending or income: the fee itself is counted when it is charged.
     * Reference pattern: FEE-SET-ASIDE-{uuid}
     */
    TRANSFER_FEE_SET_ASIDE

    }
