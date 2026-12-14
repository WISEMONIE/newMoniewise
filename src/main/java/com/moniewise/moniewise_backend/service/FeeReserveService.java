package com.moniewise.moniewise_backend.service;

import com.moniewise.moniewise_backend.entity.Budget;
import com.moniewise.moniewise_backend.entity.Envelope;
import com.moniewise.moniewise_backend.entity.FeeReserve;
import com.moniewise.moniewise_backend.entity.FeeReserveEstimate;
import com.moniewise.moniewise_backend.entity.FeeReserveTransaction;
import com.moniewise.moniewise_backend.entity.User;
import com.moniewise.moniewise_backend.entity.Wallet;
import com.moniewise.moniewise_backend.enums.FeeReserveTransactionType;
import com.moniewise.moniewise_backend.repository.FeeReserveEstimateRepository;
import com.moniewise.moniewise_backend.repository.FeeReserveRepository;
import com.moniewise.moniewise_backend.repository.FeeReserveTransactionRepository;
import com.moniewise.moniewise_backend.repository.WalletRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

@Service
public class FeeReserveService {

    private static final Logger logger = LoggerFactory.getLogger(FeeReserveService.class);

    private final FeeReserveRepository feeReserveRepository;
    private final FeeReserveTransactionRepository feeReserveTransactionRepository;
    private final FeeReserveEstimateRepository feeReserveEstimateRepository;
    private final WalletRepository walletRepository;

    public FeeReserveService(FeeReserveRepository feeReserveRepository,
                             FeeReserveTransactionRepository feeReserveTransactionRepository,
                             FeeReserveEstimateRepository feeReserveEstimateRepository,
                             WalletRepository walletRepository) {
        this.feeReserveRepository = feeReserveRepository;
        this.feeReserveTransactionRepository = feeReserveTransactionRepository;
        this.feeReserveEstimateRepository = feeReserveEstimateRepository;
        this.walletRepository = walletRepository;
    }

    // ── Estimation ─────────────────────────────────────────────────

    private static final BigDecimal DAILY_RATE_LOW  = new BigDecimal("13");
    private static final BigDecimal DAILY_RATE_HIGH = new BigDecimal("26");
    private static final BigDecimal TIER_THRESHOLD  = new BigDecimal("5000");

    public record EnvelopeFeeEstimate(
            Long envelopeId,
            BigDecimal envelopeAmount,
            BigDecimal dailyRate,
            int durationDays,
            BigDecimal total
    ) {}

    public record ReserveEstimationResult(
            List<EnvelopeFeeEstimate> estimates,
            BigDecimal totalEstimatedFees,
            BigDecimal walletSurplus,
            BigDecimal reserveAmount,
            BigDecimal shortfall
    ) {}

    public ReserveEstimationResult estimateForBudget(User user, Budget budget, List<Envelope> envelopes) {
        List<EnvelopeFeeEstimate> estimates = new ArrayList<>();
        BigDecimal totalEstimated = BigDecimal.ZERO;

        int durationDays = budget.getDurationDays() != null ? budget.getDurationDays() : 30;

        for (Envelope envelope : envelopes) {
            Map<String, Object> conditions = envelope.getConditions();
            if (conditions != null && "savings_sweep".equals(conditions.get("type"))) continue;

            BigDecimal amount = envelope.getInitialAmount();
            if (amount == null || amount.compareTo(BigDecimal.ZERO) <= 0) continue;

            BigDecimal dailyRate = amount.compareTo(TIER_THRESHOLD) < 0
                    ? DAILY_RATE_LOW : DAILY_RATE_HIGH;
            BigDecimal envelopeTotal = dailyRate.multiply(BigDecimal.valueOf(durationDays));

            estimates.add(new EnvelopeFeeEstimate(
                    envelope.getId(), amount, dailyRate, durationDays, envelopeTotal
            ));
            totalEstimated = totalEstimated.add(envelopeTotal);
        }

        FeeReserve existing = feeReserveRepository.findByUserId(user.getId()).orElse(null);
        BigDecimal existingBalance = existing != null ? existing.getBalance() : BigDecimal.ZERO;

        BigDecimal additionalNeeded = totalEstimated.subtract(existingBalance).max(BigDecimal.ZERO);

        BigDecimal walletAfterBudget = walletRepository.findByUserId(user.getId())
                .map(Wallet::getBalance)
                .orElse(BigDecimal.ZERO)
                .max(BigDecimal.ZERO);

        BigDecimal canFund = walletAfterBudget.min(additionalNeeded);
        BigDecimal reserveAmount = existingBalance.add(canFund);
        BigDecimal shortfall = totalEstimated.subtract(reserveAmount).max(BigDecimal.ZERO);

        return new ReserveEstimationResult(estimates, totalEstimated, walletAfterBudget, reserveAmount, shortfall);
    }

    // ── Fund reserve at budget creation ────────────────────────────

    @Transactional
    public FeeReserve fundReserveForBudget(User user, Budget budget, List<Envelope> envelopes) {
        walletRepository.findByUserIdForUpdate(user.getId()); // wallet before reserve, the same order everywhere
        feeReserveRepository.findByUserIdForUpdate(user.getId());
        ReserveEstimationResult estimation = estimateForBudget(user, budget, envelopes);

        if (estimation.totalEstimatedFees.compareTo(BigDecimal.ZERO) <= 0) {
            logger.info("[FeeReserve] No fees estimated for budget {} — skipping reserve.", budget.getId());
            return feeReserveRepository.findByUserId(user.getId()).orElse(null);
        }

        FeeReserve reserve = feeReserveRepository.findByUserId(user.getId())
                .orElseGet(() -> {
                    FeeReserve r = new FeeReserve();
                    r.setUser(user);
                    return r;
                });

        BigDecimal additionalFunding = estimation.reserveAmount.subtract(reserve.getBalance()).max(BigDecimal.ZERO);

        if (additionalFunding.compareTo(BigDecimal.ZERO) > 0) {
            Wallet wallet = walletRepository.findByUserIdForUpdate(user.getId())
                    .orElseThrow(() -> new IllegalStateException("Wallet not found"));

            if (wallet.getBalance().compareTo(additionalFunding) < 0) {
                additionalFunding = wallet.getBalance().max(BigDecimal.ZERO);
            }

            if (additionalFunding.compareTo(BigDecimal.ZERO) > 0) {
                wallet.setBalance(wallet.getBalance().subtract(additionalFunding));
                walletRepository.save(wallet);
            }
        }

        reserve.setBalance(reserve.getBalance().add(additionalFunding));
        reserve.setInitialAmount(reserve.getBalance());
        feeReserveRepository.save(reserve);

        // Recalculate totals from ALL active estimates (not just this budget's)
        recalculateReserveTotals(reserve);

        for (EnvelopeFeeEstimate est : estimation.estimates) {
            FeeReserveEstimate estimate = new FeeReserveEstimate();
            estimate.setFeeReserve(reserve);
            estimate.setBudgetId(budget.getId());
            estimate.setEnvelopeId(est.envelopeId());
            estimate.setEnvelopeAmount(est.envelopeAmount());
            estimate.setEstimatedNipFee(est.dailyRate());
            estimate.setEstimatedStampDuty(BigDecimal.ZERO);
            estimate.setEstimatedMarkup(BigDecimal.valueOf(est.durationDays()));
            estimate.setEstimatedTotal(est.total());
            feeReserveEstimateRepository.save(estimate);
        }

        if (additionalFunding.compareTo(BigDecimal.ZERO) > 0) {
            boolean isTopUp = reserve.getId() != null && reserve.getBalance().compareTo(additionalFunding) > 0;
            recordTransaction(reserve,
                    isTopUp ? FeeReserveTransactionType.TOP_UP : FeeReserveTransactionType.FUND,
                    additionalFunding,
                    "budget:" + budget.getId(),
                    String.format("Budget #%d creation — %d envelopes", budget.getId(), envelopes.size()));
        }

        logger.info("[FeeReserve] User {} budget {} — estimated={}, funded={}, shortfall={}",
                user.getId(), budget.getId(),
                estimation.totalEstimatedFees, additionalFunding, reserve.getShortfall());

        return reserve;
    }

    // ── Cover fees at transfer time (reserve → wallet) ──────────────

    /** Moves up to {@code feeAmount} from the reserve into the wallet. Returns the amount moved. */
    @Transactional
    public BigDecimal coverFeesFromReserve(Long userId, BigDecimal feeAmount) {
        return coverFeesFromReserve(userId, feeAmount, null);
    }

    /**
     * Same as {@link #coverFeesFromReserve(Long, BigDecimal)}, recorded against the transfer
     * {@code transferRef} so a late bank failure can give exactly this cover back to the reserve.
     */
    @Transactional
    public BigDecimal coverFeesFromReserve(Long userId, BigDecimal feeAmount, String transferRef) {
        if (feeAmount == null || feeAmount.compareTo(BigDecimal.ZERO) <= 0) return BigDecimal.ZERO;

        walletRepository.findByUserIdForUpdate(userId); // wallet before reserve, the same order everywhere
        FeeReserve reserve = feeReserveRepository.findByUserIdForUpdate(userId).orElse(null);
        if (reserve == null || reserve.getBalance().compareTo(BigDecimal.ZERO) <= 0) return BigDecimal.ZERO;

        BigDecimal covered = feeAmount.min(reserve.getBalance());
        reserve.setBalance(reserve.getBalance().subtract(covered));
        feeReserveRepository.save(reserve);

        Wallet wallet = walletRepository.findByUserIdForUpdate(userId)
                .orElseThrow(() -> new IllegalStateException("Wallet not found"));
        wallet.setBalance(wallet.getBalance().add(covered));
        walletRepository.save(wallet);

        recordTransaction(reserve, FeeReserveTransactionType.DEBIT, covered,
                transferRef != null ? COVER_PREFIX + transferRef : "fee-cover:" + System.currentTimeMillis(),
                String.format("Transfer fee covered from reserve (requested=%s, covered=%s)", feeAmount, covered));

        logger.info("[FeeReserve] User {} — covered ₦{} of ₦{} fees from reserve → wallet. Reserve remaining={}",
                userId, covered, feeAmount, reserve.getBalance());
        return covered;
    }

    /**
     * Undoes {@link #coverFeesFromReserve} when the transfer it paid for was refused:
     * moves {@code covered} back from the wallet into the reserve.
     */
    @Transactional
    public void returnCoveredFees(Long userId, BigDecimal covered) {
        returnCoveredFees(userId, covered, null);
    }

    /** As above; with a transfer reference it is done at most once per transfer. */
    @Transactional
    public void returnCoveredFees(Long userId, BigDecimal covered, String transferRef) {
        if (covered == null || covered.compareTo(BigDecimal.ZERO) <= 0) return;
        if (transferRef != null && feeReserveTransactionRepository.existsByReference(RETURN_PREFIX + transferRef)) return;
        walletRepository.findByUserIdForUpdate(userId); // wallet before reserve, the same order everywhere
        FeeReserve reserve = feeReserveRepository.findByUserIdForUpdate(userId).orElse(null);
        if (reserve == null) return;
        if (feeReserveEstimateRepository.findByFeeReserveIdAndActiveTrue(reserve.getId()).isEmpty()) {
            return; // No budget uses the reserve any more, so the money stays where the customer can reach it.
        }
        Wallet wallet = walletRepository.findByUserIdForUpdate(userId)
                .orElseThrow(() -> new IllegalStateException("Wallet not found"));
        // Never push the wallet below zero if the user has already spent the refunded fee.
        covered = covered.min(wallet.getBalance().max(BigDecimal.ZERO));
        if (covered.compareTo(BigDecimal.ZERO) <= 0) return;
        wallet.setBalance(wallet.getBalance().subtract(covered));
        walletRepository.save(wallet);
        reserve.setBalance(reserve.getBalance().add(covered));
        feeReserveRepository.save(reserve);
        recordTransaction(reserve, FeeReserveTransactionType.TOP_UP, covered,
                transferRef != null ? RETURN_PREFIX + transferRef : "fee-cover-return:" + System.currentTimeMillis(),
                "Transfer refused; fee cover returned to reserve");
        logger.info("[FeeReserve] User {} — returned ₦{} fee cover to reserve after a refused transfer", userId, covered);
    }

    /**
     * A transfer the bank failed AFTER accepting it: its whole fee was refunded to the wallet.
     * The part the reserve paid for goes back to the reserve, as when the bank refuses at once.
     * Transfers made before covers were linked to their reference are left as they are.
     */
    @Transactional
    public void returnCoveredFeesForFailedTransfer(Long userId, String transferRef, BigDecimal refundedFee) {
        if (transferRef == null || refundedFee == null || refundedFee.compareTo(BigDecimal.ZERO) <= 0) return;
        feeReserveTransactionRepository.findFirstByReference(COVER_PREFIX + transferRef).ifPresent(cover ->
                returnCoveredFees(userId, cover.getAmount().min(refundedFee), transferRef));
    }

    // ── Fill the reserve for the next transfer (wallet → reserve) ──

    /** Whether money put in the reserve now is given back when a budget ends. */
    @Transactional(readOnly = true)
    public boolean hasBudgetUsingReserve(Long userId) {
        return feeReserveRepository.findByUserId(userId)
                .map(r -> !feeReserveEstimateRepository.findByFeeReserveIdAndActiveTrue(r.getId()).isEmpty())
                .orElse(false);
    }

    /**
     * Brings the reserve up to {@code needed} with free wallet money. All or nothing: part of a fee
     * would leave the wallet with less and still not pay for a transfer. Returns the amount moved.
     */
    @Transactional
    public BigDecimal fillFromWallet(Long userId, BigDecimal needed) {
        Wallet wallet = walletRepository.findByUserIdForUpdate(userId).orElse(null); // wallet before reserve
        FeeReserve reserve = feeReserveRepository.findByUserIdForUpdate(userId).orElse(null);
        if (wallet == null || reserve == null || !hasBudgetUsingReserve(userId)) return BigDecimal.ZERO;

        BigDecimal missing = needed.subtract(reserve.getBalance());
        if (missing.signum() <= 0 || wallet.getBalance().compareTo(missing) < 0) return BigDecimal.ZERO;

        wallet.setBalance(wallet.getBalance().subtract(missing));
        walletRepository.save(wallet);
        reserve.setBalance(reserve.getBalance().add(missing));
        recalculateReserveTotals(reserve);
        recordTransaction(reserve, FeeReserveTransactionType.TOP_UP, missing,
                "next-transfer:" + System.currentTimeMillis(), "Set aside from the wallet for the next transfer fee");
        logger.info("[FeeReserve] User {} — set ₦{} aside for the next transfer fee", userId, missing);
        return missing;
    }

    static final String COVER_PREFIX = "fee-cover:";
    static final String RETURN_PREFIX = "fee-cover-return:";

    // ── Debit reserve at transfer time ─────────────────────────────

    @Transactional
    public BigDecimal debitFeeFromReserve(Long userId, BigDecimal feeAmount, String transferReference) {
        if (feeAmount == null || feeAmount.compareTo(BigDecimal.ZERO) <= 0) {
            return BigDecimal.ZERO;
        }

        FeeReserve reserve = feeReserveRepository.findByUserIdForUpdate(userId).orElse(null);
        if (reserve == null || reserve.getBalance().compareTo(BigDecimal.ZERO) <= 0) {
            return BigDecimal.ZERO;
        }

        BigDecimal debitAmount = feeAmount.min(reserve.getBalance());
        reserve.setBalance(reserve.getBalance().subtract(debitAmount));
        feeReserveRepository.save(reserve);

        recordTransaction(reserve, FeeReserveTransactionType.DEBIT, debitAmount,
                transferReference,
                String.format("Transfer fee debit (requested=%s, covered=%s)", feeAmount, debitAmount));

        logger.info("[FeeReserve] User {} debit {} from reserve for transfer {}. Remaining={}",
                userId, debitAmount, transferReference, reserve.getBalance());

        return debitAmount;
    }

    // ── Release reserve when budget ends ───────────────────────────

    @Transactional
    public void releaseForBudget(Long userId, Long budgetId) {
        walletRepository.findByUserIdForUpdate(userId); // wallet before reserve, the same order everywhere
        FeeReserve reserve = feeReserveRepository.findByUserIdForUpdate(userId).orElse(null);
        if (reserve == null) return;

        BigDecimal budgetEstimate = feeReserveEstimateRepository.sumEstimatedTotalByBudgetId(budgetId);
        feeReserveEstimateRepository.deactivateByBudgetId(budgetId);

        // After the last budget nothing needs the reserve, so all of it goes back. It can hold more
        // than the estimates when it was filled for a single transfer.
        boolean stillNeeded = !feeReserveEstimateRepository.findByFeeReserveIdAndActiveTrue(reserve.getId()).isEmpty();
        BigDecimal releaseAmount = stillNeeded ? budgetEstimate.min(reserve.getBalance()) : reserve.getBalance();
        if (releaseAmount.compareTo(BigDecimal.ZERO) <= 0) {
            recalculateReserveTotals(reserve);
            return;
        }

        reserve.setBalance(reserve.getBalance().subtract(releaseAmount));
        feeReserveRepository.save(reserve);

        Wallet wallet = walletRepository.findByUserIdForUpdate(userId)
                .orElseThrow(() -> new IllegalStateException("Wallet not found"));
        wallet.setBalance(wallet.getBalance().add(releaseAmount));
        walletRepository.save(wallet);

        recordTransaction(reserve, FeeReserveTransactionType.RELEASE, releaseAmount,
                "budget:" + budgetId,
                String.format("Budget #%d ended — released to wallet", budgetId));

        recalculateReserveTotals(reserve);

        logger.info("[FeeReserve] User {} budget {} ended — released {} to wallet. Reserve remaining={}",
                userId, budgetId, releaseAmount, reserve.getBalance());
    }

    // ── Query ──────────────────────────────────────────────────────

    @Transactional(readOnly = true)
    public FeeReserve getReserve(Long userId) {
        return feeReserveRepository.findByUserId(userId).orElse(null);
    }

    @Transactional(readOnly = true)
    public List<FeeReserveEstimate> getActiveEstimates(Long userId) {
        FeeReserve reserve = feeReserveRepository.findByUserId(userId).orElse(null);
        if (reserve == null) return List.of();
        return feeReserveEstimateRepository.findByFeeReserveIdAndActiveTrue(reserve.getId());
    }

    @Transactional(readOnly = true)
    public List<FeeReserveTransaction> getTransactionHistory(Long userId) {
        FeeReserve reserve = feeReserveRepository.findByUserId(userId).orElse(null);
        if (reserve == null) return List.of();
        return feeReserveTransactionRepository.findByFeeReserveIdOrderByCreatedAtDesc(reserve.getId());
    }

    // ── Internals ──────────────────────────────────────────────────

    private void recordTransaction(FeeReserve reserve, FeeReserveTransactionType type,
                                   BigDecimal amount, String reference, String description) {
        FeeReserveTransaction txn = new FeeReserveTransaction();
        txn.setFeeReserve(reserve);
        txn.setType(type);
        txn.setAmount(amount);
        txn.setBalanceAfter(reserve.getBalance());
        txn.setReference(reference);
        txn.setDescription(description);
        feeReserveTransactionRepository.save(txn);
    }

    private void recalculateReserveTotals(FeeReserve reserve) {
        List<FeeReserveEstimate> activeEstimates =
                feeReserveEstimateRepository.findByFeeReserveIdAndActiveTrue(reserve.getId());

        BigDecimal newTotal = activeEstimates.stream()
                .map(FeeReserveEstimate::getEstimatedTotal)
                .reduce(BigDecimal.ZERO, BigDecimal::add);

        reserve.setEstimatedTotalFees(newTotal);
        reserve.setShortfall(newTotal.subtract(reserve.getBalance()).max(BigDecimal.ZERO));
        feeReserveRepository.save(reserve);
    }
}
