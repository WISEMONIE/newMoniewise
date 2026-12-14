package com.moniewise.moniewise_backend.repository;

import com.moniewise.moniewise_backend.entity.User;
import com.moniewise.moniewise_backend.entity.Wallet;
import com.moniewise.moniewise_backend.enums.WalletStatus;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import javax.persistence.LockModeType;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;

@Repository
public interface WalletRepository extends JpaRepository<Wallet, Long> {
    Optional<Wallet> findByUserId(Long userId);

    /** The wallet's current values, without loading the record into the session. */
    @Query("""
            SELECT w.id AS id, w.balance AS balance, w.currency AS currency, w.status AS status,
                   w.accountNumber AS accountNumber, w.accountName AS accountName, w.bankName AS bankName,
                   w.updatedAt AS updatedAt, w.openedAt AS openedAt,
                   w.settlementAccountNumber AS settlementAccountNumber,
                   w.settlementBankCode AS settlementBankCode, w.settlementBankName AS settlementBankName,
                   w.settlementAccountName AS settlementAccountName,
                   w.providerName AS providerName, w.providerCustomerRef AS providerCustomerRef,
                   w.providerWalletRef AS providerWalletRef, w.providerMetadata AS providerMetadata
            FROM Wallet w
            WHERE w.user.id = :userId
            """)
    Optional<WalletSnapshot> findSnapshotByUserId(@Param("userId") Long userId);

    interface WalletSnapshot {
        Long getId();
        BigDecimal getBalance();
        String getCurrency();
        WalletStatus getStatus();
        String getAccountNumber();
        String getAccountName();
        String getBankName();
        LocalDateTime getUpdatedAt();
        LocalDateTime getOpenedAt();
        String getSettlementAccountNumber();
        String getSettlementBankCode();
        String getSettlementBankName();
        String getSettlementAccountName();
        String getProviderName();
        String getProviderCustomerRef();
        String getProviderWalletRef();
        Map<String, Object> getProviderMetadata();
    }

    Optional<Wallet> findFirstByUserIdOrderByUpdatedAtDesc(Long userId);

    boolean existsByUserId(Long userId);

    @Query("""
            SELECT CASE WHEN COUNT(w) > 0 THEN true ELSE false END
            FROM Wallet w
            WHERE w.user.id = :userId
              AND w.revenueWallet = false
              AND w.balance > 0
            """)
    boolean existsFundedUserWallet(@Param("userId") Long userId);

    @Query(value = """
            SELECT EXISTS (
                SELECT 1
                FROM wallets w
                WHERE w.user_id = :userId
                  AND w.status = 'ACTIVE'
                  AND coalesce(w.is_revenue_wallet, false) = false
                  AND w.account_number IS NOT NULL
                  AND btrim(w.account_number) <> ''
            )
            """, nativeQuery = true)
    boolean existsReadyUserWallet(@Param("userId") Long userId);

    Optional<Wallet> findByUser(User user);

    boolean existsByUser(User user); // Add this method

    Optional<Wallet> findByRevenueWalletTrue();

    /**
     * Everything a customer holds, read in one statement. Read one by one, money that moves in
     * between would be counted twice or not at all.
     * Savings count until the money is taken out, not only until their day comes.
     */
    @Query("SELECT new com.moniewise.moniewise_backend.dto.response.WalletHoldings("
            + " (SELECT SUM(e.totalRemainingAmount) FROM Envelope e WHERE e.budget.user.id = :userId"
            + "   AND e.deletedAt IS NULL AND e.budget.status IN ("
            + "     com.moniewise.moniewise_backend.enums.BudgetStatus.ACTIVE,"
            + "     com.moniewise.moniewise_backend.enums.BudgetStatus.SCHEDULED)),"
            + " (SELECT SUM(s.currentBalance) FROM SavingsGoal s WHERE s.user.id = :userId AND s.status IN ("
            + "     com.moniewise.moniewise_backend.enums.SavingsStatus.ACTIVE,"
            + "     com.moniewise.moniewise_backend.enums.SavingsStatus.MATURED)),"
            + " (SELECT SUM(w.balance) FROM Wallet w WHERE w.user.id = :userId),"
            + " (SELECT SUM(r.balance) FROM FeeReserve r WHERE r.user.id = :userId))"
            + " FROM User u WHERE u.id = :userId")
    Optional<com.moniewise.moniewise_backend.dto.response.WalletHoldings> findHoldings(@Param("userId") Long userId);

    /**
     * Customer Rubies wallets whose opening fee was never written, either as
     * WALLET-OPEN-{userId} or as the older KYC-BVN-{userId}- row.
     */
    @Query(value = """
            SELECT COUNT(*)
            FROM wallets w
            WHERE COALESCE(w.is_revenue_wallet, false) = false
              AND w.account_number IS NOT NULL
              AND btrim(w.account_number) <> ''
              AND (
                    upper(w.provider_name) = 'RUBIES'
                 OR w.bank_name = 'Rubies MFB'
              )
              AND NOT EXISTS (
                    SELECT 1 FROM transaction_logs t
                    WHERE t.transaction_type IN ('kyc_bvn_fee', 'wallet_open_fee')
                      AND (
                            t.reference = 'WALLET-OPEN-' || CAST(w.user_id AS text)
                         OR t.reference LIKE 'KYC-BVN-' || CAST(w.user_id AS text) || '-%'
                      )
              )
            """, nativeQuery = true)
    long countRubiesWalletsMissingOpeningFee();

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT w FROM Wallet w WHERE w.user.id = :userId")
    Optional<Wallet> findByUserIdForUpdate(@Param("userId") Long userId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT w FROM Wallet w WHERE w.revenueWallet = true")
    Optional<Wallet> findRevenueWalletForUpdate();

    Optional<Wallet> findByProviderWalletRef(String providerWalletRef);
    Optional<Wallet> findBySubWalletRef(String subWalletRef);
    Optional<Wallet> findByProviderCustomerRef(String providerCustomerRef);
    Optional<Wallet> findByAccountNumber(String accountNumber);
    List<Wallet> findByProviderName(String providerName);

    List<Wallet> findTop100ByStatusOrderByUpdatedAtDesc(com.moniewise.moniewise_backend.enums.WalletStatus status);
}
