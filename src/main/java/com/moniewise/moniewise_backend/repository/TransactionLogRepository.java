package com.moniewise.moniewise_backend.repository;

import com.moniewise.moniewise_backend.entity.TransactionLog;
import com.moniewise.moniewise_backend.enums.TransactionStatus;
import com.moniewise.moniewise_backend.enums.TransactionType;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import javax.persistence.LockModeType;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.Set;

@Repository
public interface TransactionLogRepository extends JpaRepository<TransactionLog, Long> {

    // KEEP ALL THESE — THEY ARE PERFECT
    @Query("SELECT t FROM TransactionLog t WHERE t.sourceEnvelopeId = :envelopeId AND t.createdAt >= :startTime AND t.createdAt < :endTime")
    List<TransactionLog> findBySourceEnvelopeIdAndTimeRange(Long envelopeId, LocalDateTime startTime, LocalDateTime endTime);

    Page<TransactionLog> findByUserIdOrderByCreatedAtDesc(Long userId, Pageable pageable);
    Page<TransactionLog> findByBudgetIdOrderByCreatedAtDesc(Long budgetId, Pageable pageable);

    @Query("""
        SELECT t FROM TransactionLog t
        WHERE (t.sourceEnvelopeId = :envelopeId OR t.targetEnvelopeId = :envelopeId)
          AND t.userId = :userId
        ORDER BY t.createdAt DESC
        """)
    Page<TransactionLog> findByEnvelopeId(
            @Param("userId") Long userId,
            @Param("envelopeId") Long envelopeId,
            Pageable pageable);

    // Same as findByEnvelopeId but restricted to a caller-supplied set of
    // user-visible types (mirrors findUserVisibleTransactions) — used for the
    // envelope-scoped transaction history screen, which must not surface
    // internal-only transaction types.
    @Query("""
        SELECT t FROM TransactionLog t
        WHERE (t.sourceEnvelopeId = :envelopeId OR t.targetEnvelopeId = :envelopeId)
          AND t.userId = :userId
          AND t.transactionType IN :types
        ORDER BY t.createdAt DESC
        """)
    Page<TransactionLog> findByEnvelopeIdAndTransactionTypeIn(
            @Param("userId") Long userId,
            @Param("envelopeId") Long envelopeId,
            @Param("types") Set<TransactionType> types,
            Pageable pageable);

    Page<TransactionLog> findByUserIdAndCreatedAtBetweenOrderByCreatedAtDesc(
            Long userId, LocalDateTime start, LocalDateTime end, Pageable pageable);

    // Only keep ONE of these (this is the best)
    List<TransactionLog> findTop20ByUserIdOrderByCreatedAtDesc(Long userId);

    // Keep your old ones if you use them elsewhere
    List<TransactionLog> findByUserId(Long userId);
    List<TransactionLog> findByBudgetId(Long budgetId);

    @Query("""
        SELECT t FROM TransactionLog t
        WHERE t.userId = :userId
          AND (
              t.budgetId = :budgetId
              OR t.sourceEnvelopeId IN (
                  SELECT e.id FROM Envelope e WHERE e.budget.id = :budgetId
              )
              OR t.targetEnvelopeId IN (
                  SELECT e.id FROM Envelope e WHERE e.budget.id = :budgetId
              )
          )
        """)
    List<TransactionLog> findBudgetActivityLogs(
            @Param("userId") Long userId,
            @Param("budgetId") Long budgetId);

    List<TransactionLog> findByBudgetIdAndTransactionTypeOrderByCreatedAtAsc(
            Long budgetId,
            TransactionType transactionType);

    @Query("SELECT t FROM TransactionLog t WHERE t.userId = :userId " +
            "AND t.transactionType IN :types " +
            "ORDER BY t.createdAt DESC")
    Page<TransactionLog> findUserVisibleTransactions(
            @Param("userId") Long userId,
            @Param("types") Set<TransactionType> types,
            Pageable pageable);

    @Query("""
        SELECT t FROM TransactionLog t
        WHERE t.userId = :userId
        AND (:types IS NULL OR t.transactionType IN :types)
        ORDER BY t.createdAt DESC
    """)
    List<TransactionLog> findUserTransactions(
            @Param("userId") Long userId,
            @Param("types") Set<TransactionType> types
    );

    Optional<TransactionLog> findByReference(String reference);

    /** Just what happened, read straight from the database. */
    interface Outcome {
        TransactionStatus getStatus();
        String getReference();
    }

    @Query("SELECT t.status AS status, t.reference AS reference FROM TransactionLog t WHERE t.id = :id")
    Optional<Outcome> findOutcomeById(@Param("id") Long id);

    /**
     * Bank transfers of this amount whose money the bank may now be sending back: the open ones first,
     * then those it had accepted and we refunded. One it refused at once never left, so it cannot return.
     */
    @Query("""
        SELECT t FROM TransactionLog t
        WHERE t.userId = :userId
          AND ABS(t.amount) = :amount
          AND t.createdAt > :since
          AND (t.reference LIKE 'WD-%' OR t.reference LIKE 'EXT-%' OR t.reference LIKE 'AUTO-EXT-%')
          AND t.reference NOT LIKE '%-FEE'
          AND (t.description IS NULL OR t.description NOT LIKE '%The bank sent the money back')
          AND (t.status IN (com.moniewise.moniewise_backend.enums.TransactionStatus.PENDING,
                            com.moniewise.moniewise_backend.enums.TransactionStatus.PROCESSING)
               OR (t.providerReference IS NOT NULL
                   AND t.status IN (com.moniewise.moniewise_backend.enums.TransactionStatus.FAILED,
                                    com.moniewise.moniewise_backend.enums.TransactionStatus.REVERSED)))
        ORDER BY CASE WHEN t.status IN (com.moniewise.moniewise_backend.enums.TransactionStatus.PENDING,
                                        com.moniewise.moniewise_backend.enums.TransactionStatus.PROCESSING)
                      THEN 0 ELSE 1 END, t.createdAt DESC
        """)
    List<TransactionLog> findTransfersTheBankMayReturn(@Param("userId") Long userId, @Param("amount") BigDecimal amount,
                                                       @Param("since") LocalDateTime since, Pageable pageable);

    /** True when money the bank sent back after this moment was already added to the wallet as a deposit. */
    @Query("""
        SELECT COUNT(t) > 0 FROM TransactionLog t
        WHERE t.userId = :userId
          AND t.amount = :amount
          AND t.createdAt > :after
          AND t.description LIKE 'Inbound transfer: %'
          AND (LOWER(t.description) LIKE '%reversal%' OR LOWER(t.description) LIKE '%reversed%')
        """)
    boolean wasReturnedAsDeposit(@Param("userId") Long userId, @Param("amount") BigDecimal amount,
                                 @Param("after") LocalDateTime after);

    /** True when the friend's wallet was already credited for the payment we sent with this reference. */
    @Query("""
        SELECT COUNT(t) > 0 FROM TransactionLog t
        WHERE t.userId = :friendId
          AND t.amount = :amount
          AND t.status = com.moniewise.moniewise_backend.enums.TransactionStatus.COMPLETED
          AND (t.reference = :sentAs OR t.reference = CONCAT('P2P-RB-WH-', :sentAs) OR t.providerReference = :sentAs)
        """)
    boolean friendWasCredited(@Param("friendId") Long friendId, @Param("amount") BigDecimal amount,
                              @Param("sentAs") String sentAs);

    boolean existsByReference(String transactionReference);

    boolean existsByReferenceStartingWith(String referencePrefix);

    boolean existsByUserIdAndTransactionTypeInAndStatusIn(
            Long userId,
            Set<TransactionType> transactionTypes,
            Set<TransactionStatus> statuses);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT t FROM TransactionLog t WHERE t.reference = :reference")
    Optional<TransactionLog> findByReferenceForUpdate(@Param("reference") String reference);

    /** By id, because a reference changes when the bank's own reference arrives. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT t FROM TransactionLog t WHERE t.id = :id")
    Optional<TransactionLog> findByIdForUpdate(@Param("id") Long id);

    boolean existsBySourceEnvelopeIdAndTransactionTypeAndStatusInAndReferenceStartingWith(
            Long sourceEnvelopeId,
            TransactionType transactionType,
            List<TransactionStatus> statuses,
            String referencePrefix);

    // 👇 ADD THIS NUCLEAR METHOD 👇
    // 👇 FIX: Use ABS() to handle both negative and positive log entries correctly
    @Query("""
    SELECT COALESCE(SUM(ABS(t.amount)), 0)
    FROM TransactionLog t
    WHERE t.sourceEnvelopeId = :envelopeId
      AND t.createdAt >= :startDate
      AND t.transactionType IN :types
      AND t.status IN :statuses
""")
    BigDecimal calculateTotalSpent(
            @Param("envelopeId") Long envelopeId,
            @Param("startDate") LocalDateTime startDate,
            @Param("types") List<TransactionType> types,
            @Param("statuses") List<TransactionStatus> statuses
    );

    @Query("""
        SELECT COALESCE(SUM(ABS(t.amount)), 0) FROM TransactionLog t
        WHERE t.userId = :userId
          AND t.createdAt >= :start
          AND t.createdAt < :end
          AND t.transactionType IN :types
          AND t.status IN :statuses
    """)
    BigDecimal sumAbsoluteAmountByUserAndDateRangeAndTypes(
            @Param("userId") Long userId,
            @Param("start") LocalDateTime start,
            @Param("end") LocalDateTime end,
            @Param("types") Set<TransactionType> types,
            @Param("statuses") Set<TransactionStatus> statuses
    );

    @Query("""
        SELECT COALESCE(SUM(COALESCE(t.fee, 0)), 0) FROM TransactionLog t
        WHERE t.userId = :userId
          AND t.createdAt >= :start
          AND t.createdAt < :end
          AND t.transactionType IN :types
          AND t.status IN :statuses
    """)
    BigDecimal sumFeesByUserAndDateRangeAndTypes(
            @Param("userId") Long userId,
            @Param("start") LocalDateTime start,
            @Param("end") LocalDateTime end,
            @Param("types") Set<TransactionType> types,
            @Param("statuses") Set<TransactionStatus> statuses
    );

    Optional<TransactionLog> findByProviderReference(String providerReference);

    boolean existsByProviderNameAndProviderReference(String providerName, String providerReference);

    @Query("""
        SELECT t FROM TransactionLog t
        WHERE t.createdAt >= :fromInclusive
          AND t.createdAt < :toExclusive
          AND t.transactionType IN :types
          AND t.status = :status
        ORDER BY t.createdAt ASC
        """)
    List<TransactionLog> findByTypesAndStatusBetween(
            @Param("fromInclusive") LocalDateTime fromInclusive,
            @Param("toExclusive") LocalDateTime toExclusive,
            @Param("types") Set<TransactionType> types,
            @Param("status") TransactionStatus status);

    /**
     * Finds an envelope external transfer (sourceEnvelopeId IS NOT NULL) by provider reference.
     *
     * <p>Used by {@code settleExternalTransferIfExists} as a safe fallback when the Rubies
     * DR webhook carries the NIP session ID as {@code paymentReference}.  The companion
     * {@code -FEE} TransactionLog previously shared the same {@code provider_reference},
     * which caused {@link #findByProviderReference} to throw
     * {@code IncorrectResultSizeDataAccessException} (2 rows, 1 expected).
     * This query filters to rows that have a {@code sourceEnvelopeId}, which uniquely
     * identifies the main EXT- record and skips the FEE companion.
     */
    @Query("""
        SELECT t FROM TransactionLog t
        WHERE t.providerReference = :ref
          AND t.sourceEnvelopeId IS NOT NULL
        ORDER BY t.createdAt ASC
        """)
    Optional<TransactionLog> findEnvelopeTransferByProviderReference(@Param("ref") String ref);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("""
        SELECT t FROM TransactionLog t
        WHERE t.providerReference = :ref
          AND t.sourceEnvelopeId IS NOT NULL
          AND t.transactionType = com.moniewise.moniewise_backend.enums.TransactionType.ENVELOPE_TO_EXTERNAL
        ORDER BY t.createdAt ASC
        """)
    Optional<TransactionLog> findEnvelopeTransferByProviderReferenceForUpdate(@Param("ref") String ref);

    Optional<TransactionLog> findFirstByUserIdAndTransactionTypeAndReferenceInOrderByCreatedAtDesc(
            Long userId,
            TransactionType transactionType,
            Set<String> references);

    Optional<TransactionLog> findFirstByUserIdAndTransactionTypeAndProviderReferenceOrderByCreatedAtDesc(
            Long userId,
            TransactionType transactionType,
            String providerReference);

    /** Used by AiInsightService to detect the user's habitual transfer day/time pattern. */
    @Query("""
        SELECT t FROM TransactionLog t
        WHERE t.userId = :userId
          AND t.createdAt >= :since
          AND t.transactionType IN (
              com.moniewise.moniewise_backend.enums.TransactionType.ENVELOPE_TO_EXTERNAL,
              com.moniewise.moniewise_backend.enums.TransactionType.WALLET_TO_EXTERNAL,
              com.moniewise.moniewise_backend.enums.TransactionType.USER_TO_USER,
              com.moniewise.moniewise_backend.enums.TransactionType.WALLET_TO_USER,
              com.moniewise.moniewise_backend.enums.TransactionType.ENVELOPE_TO_USER,
              com.moniewise.moniewise_backend.enums.TransactionType.WALLET_WITHDRAWAL
          )
        ORDER BY t.createdAt DESC
    """)
    List<TransactionLog> findRecentOutgoingTransfers(
            @Param("userId") Long userId,
            @Param("since") LocalDateTime since
    );


    @Query("""
       SELECT COALESCE(SUM(ABS(t.amount)), 0)
       FROM TransactionLog t
       WHERE t.sourceEnvelopeId = :envelopeId
       AND t.transactionType IN :types
       AND t.status IN :statuses
       """)
    BigDecimal sumAbsAmountBySourceEnvelopeAndTypesAndStatuses(
            @Param("envelopeId") Long envelopeId,
            @Param("types") List<TransactionType> types,
            @Param("statuses") List<TransactionStatus> statuses
    );

    @Query("""
       SELECT COALESCE(SUM(ABS(t.amount)), 0)
       FROM TransactionLog t
       WHERE t.targetEnvelopeId = :envelopeId
       AND t.transactionType IN :types
       AND t.status IN :statuses
       """)
    BigDecimal sumAbsAmountByTargetEnvelopeAndTypesAndStatuses(
            @Param("envelopeId") Long envelopeId,
            @Param("types") List<TransactionType> types,
            @Param("statuses") List<TransactionStatus> statuses
    );

    /**
     * Recent envelope-to-bank transfers for a given user, newest first.
     * Includes both COMPLETED and PROCESSING records — PROCESSING means the Rubies
     * NIP transfer went through but our webhook hasn't confirmed it yet; the account
     * number was verified at initiation time, so it is still a valid auto-suggest entry.
     * FAILED / REVERSED records are excluded to avoid surfacing mistyped accounts.
     *
     * <p>Used by {@code WalletService.getRecentRecipients()} to power the "transferred
     * before" auto-suggest dropdown — supplement to the Withdrawal-table query so
     * EXT- envelope transfers also appear as suggestions.
     */
    @Query("""
        SELECT t FROM TransactionLog t
        WHERE t.userId = :userId
          AND t.status IN (
              com.moniewise.moniewise_backend.enums.TransactionStatus.COMPLETED,
              com.moniewise.moniewise_backend.enums.TransactionStatus.PROCESSING
          )
          AND t.sourceEnvelopeId IS NOT NULL
          AND t.externalAccountNumber IS NOT NULL
        ORDER BY t.createdAt DESC
        """)
    List<TransactionLog> findRecentCompletedEnvelopeExternalTransfers(
            @Param("userId") Long userId,
            org.springframework.data.domain.Pageable pageable
    );

    /**
     * Transfers through Rubies that still have no final answer, oldest first.
     * <ul>
     *   <li>Budget to a bank, accepted: however old, as long as it is open.</li>
     *   <li>The bank's answer was lost, or the server stopped in between: for a week. An admin was told
     *       long before that.</li>
     *   <li>Wallet to a bank, accepted: for a day. Older ones date from before we asked about these.</li>
     * </ul>
     * The "-FEE" row beside a transfer follows the transfer, so it is left out.
     */
    @Query("""
        SELECT t FROM TransactionLog t
        WHERE t.createdAt < :olderThan
          AND t.reference NOT LIKE '%-FEE'
          AND (
            (t.status = com.moniewise.moniewise_backend.enums.TransactionStatus.PROCESSING
              AND t.transactionType = com.moniewise.moniewise_backend.enums.TransactionType.ENVELOPE_TO_EXTERNAL
              AND t.sourceEnvelopeId IS NOT NULL
              AND t.providerReference IS NOT NULL)
            OR (t.status = com.moniewise.moniewise_backend.enums.TransactionStatus.PENDING
              AND t.providerName = 'RUBIES'
              AND t.createdAt > :weekAgo
              AND (t.reference LIKE 'WP2P-RB-DB-%' OR t.reference LIKE 'P2P-RB-DB-P2P-RB-%'
                   OR t.reference LIKE 'P2P-RB-SV-DB-P2P-RB-SV-%'
                   OR t.reference LIKE 'EXT-%' OR t.reference LIKE 'AUTO-EXT-%'))
            OR (t.status = com.moniewise.moniewise_backend.enums.TransactionStatus.PROCESSING
              AND t.providerName = 'RUBIES'
              AND t.transactionType = com.moniewise.moniewise_backend.enums.TransactionType.WALLET_WITHDRAWAL
              AND t.reference LIKE 'WD-%'
              AND (t.createdAt > :dayAgo OR (t.providerReference IS NULL AND t.createdAt > :weekAgo)))
          )
        ORDER BY t.createdAt ASC
        """)
    List<TransactionLog> findOpenBankTransfers(
            @Param("olderThan") LocalDateTime olderThan,
            @Param("dayAgo") LocalDateTime dayAgo,
            @Param("weekAgo") LocalDateTime weekAgo
    );

    /** Budget-to-bank transfers the bank accepted before this moment and has not confirmed yet. */
    @Query("""
        SELECT t.reference FROM TransactionLog t
        WHERE t.status = com.moniewise.moniewise_backend.enums.TransactionStatus.PROCESSING
          AND t.sourceEnvelopeId IS NOT NULL
          AND (t.reference LIKE 'EXT-%' OR t.reference LIKE 'AUTO-EXT-%')
          AND t.reference NOT LIKE '%-FEE'
          AND t.createdAt < :olderThan
        ORDER BY t.createdAt ASC
        """)
    List<String> findReferencesOfProcessingEnvelopeTransfers(@Param("olderThan") LocalDateTime olderThan);

    /** Bank transfers that surely arrived and that the bank gave its own reference for, newest first. */
    @Query("""
        SELECT t FROM TransactionLog t
        WHERE t.status = com.moniewise.moniewise_backend.enums.TransactionStatus.COMPLETED
          AND t.providerName = 'RUBIES'
          AND t.createdAt > :since
          AND (t.reference LIKE 'WD-%' OR t.reference LIKE 'EXT-%' OR t.reference LIKE 'AUTO-EXT-%')
          AND t.reference NOT LIKE '%-FEE'
          AND t.providerReference IS NOT NULL
          AND t.providerReference <> t.reference
        ORDER BY t.createdAt DESC
        """)
    List<TransactionLog> findLatestPaidBankTransfers(@Param("since") LocalDateTime since, Pageable pageable);

    /** Fees we moved to our own Rubies account, newest first. Their reference is the one the bank got from us. */
    @Query("""
        SELECT t FROM TransactionLog t
        WHERE t.status = com.moniewise.moniewise_backend.enums.TransactionStatus.COMPLETED
          AND t.createdAt > :since
          AND t.reference LIKE 'REV-%'
        ORDER BY t.createdAt DESC
        """)
    List<TransactionLog> findLatestCollectedFees(@Param("since") LocalDateTime since, Pageable pageable);

    @Query("""
        SELECT t FROM TransactionLog t
        WHERE t.status = com.moniewise.moniewise_backend.enums.TransactionStatus.COMPLETED
          AND t.sourceEnvelopeId IS NOT NULL
          AND t.fee IS NOT NULL
          AND t.fee > 0
          AND t.reference NOT LIKE '%-FEE'
        """)
    List<TransactionLog> findCompletedTransfersWithFees();


    /** One savings' money in and out: rows linked to it, and older unlinked rows that name it. */
    @org.springframework.data.jpa.repository.Query("SELECT t FROM TransactionLog t WHERE t.userId = :userId "
            + "AND (t.savingsGoalId = :goalId OR (t.savingsGoalId IS NULL AND t.description IN :oldWords)) "
            + "ORDER BY t.createdAt DESC, t.id DESC")
    java.util.List<com.moniewise.moniewise_backend.entity.TransactionLog> findSavingsHistory(
            @org.springframework.data.repository.query.Param("userId") Long userId,
            @org.springframework.data.repository.query.Param("goalId") Long goalId,
            @org.springframework.data.repository.query.Param("oldWords") java.util.List<String> oldWords);
}
