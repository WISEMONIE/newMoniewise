package com.moniewise.moniewise_backend.service;

import com.moniewise.moniewise_backend.dto.response.NextTransferFee;
import com.moniewise.moniewise_backend.dto.response.WalletHoldings;
import com.moniewise.moniewise_backend.entity.Envelope;
import com.moniewise.moniewise_backend.entity.TransactionLog;
import com.moniewise.moniewise_backend.entity.Wallet;
import com.moniewise.moniewise_backend.enums.BudgetStatus;
import com.moniewise.moniewise_backend.enums.TransactionStatus;
import com.moniewise.moniewise_backend.enums.TransactionType;
import com.moniewise.moniewise_backend.enums.WalletStatus;
import com.moniewise.moniewise_backend.psp.rubies.RubiesGateway;
import com.moniewise.moniewise_backend.repository.EnvelopeRepository;
import com.moniewise.moniewise_backend.repository.TransactionLogRepository;
import com.moniewise.moniewise_backend.repository.WalletRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Looks one transfer ahead. Fees for money sent from a budget come from the fee reserve first and
 * the free wallet balance after it, so a customer can have a full budget and still be unable to send.
 * This says so before it happens, and fills the reserve from the wallet when the wallet can pay.
 */
@Service
public class NextTransferFeeService {

    private final EnvelopeRepository envelopes;
    private final WalletRepository wallets;
    private final MarkupCalculatorService fees;
    private final FeeReserveService reserves;
    private final TransactionLogRepository logs;
    private final MonnieCacheInvalidationService monnieCache;

    public NextTransferFeeService(EnvelopeRepository envelopes, WalletRepository wallets,
                                  MarkupCalculatorService fees, FeeReserveService reserves,
                                  TransactionLogRepository logs, MonnieCacheInvalidationService monnieCache) {
        this.envelopes = envelopes;
        this.wallets = wallets;
        this.fees = fees;
        this.reserves = reserves;
        this.logs = logs;
        this.monnieCache = monnieCache;
    }

    /** Null when no running budget has money to send, or the wallet cannot send to banks. */
    @Transactional(readOnly = true)
    public NextTransferFee forWallet(Long userId, Wallet wallet, WalletHoldings holdings) {
        if (!sendsToBanks(wallet) || holdings.budgets().signum() <= 0) {
            return null;
        }
        BigDecimal fee = nextFee(userId);
        if (fee == null) {
            return null;
        }
        NextTransferFee.Status status;
        if (holdings.fees().compareTo(fee) >= 0) {
            status = NextTransferFee.Status.COVERED;
        } else if (holdings.fees().add(holdings.available()).compareTo(fee) < 0) {
            status = NextTransferFee.Status.LOW;
        } else {
            // The wallet still pays at sending time when there is no reserve to fill.
            status = wallet.getStatus() == WalletStatus.ACTIVE && reserves.hasBudgetUsingReserve(userId)
                    ? NextTransferFee.Status.TOP_UP : NextTransferFee.Status.COVERED;
        }
        return new NextTransferFee(fee, status);
    }

    /**
     * Moves just enough free wallet money into the fee reserve for the next transfer. Everything is
     * worked out again under the wallet's lock, so asking twice moves the money once.
     *
     * @return the amount moved, zero when nothing had to or could move
     */
    @Transactional
    public BigDecimal topUp(Long userId) {
        Wallet wallet = wallets.findByUserIdForUpdate(userId).orElse(null);
        if (wallet == null || wallet.getStatus() != WalletStatus.ACTIVE || !sendsToBanks(wallet)) {
            return BigDecimal.ZERO;
        }
        BigDecimal fee = nextFee(userId);
        BigDecimal moved = fee == null ? BigDecimal.ZERO : reserves.fillFromWallet(userId, fee);
        if (moved.signum() > 0) {
            logs.save(TransactionLog.builder()
                    .userId(userId)
                    .amount(moved)
                    .fee(BigDecimal.ZERO)
                    .reference("FEE-SET-ASIDE-" + UUID.randomUUID())
                    .status(TransactionStatus.COMPLETED)
                    .transactionType(TransactionType.TRANSFER_FEE_SET_ASIDE)
                    .description("Moved from Available to cover your next transaction fee")
                    .createdAt(LocalDateTime.now())
                    .build());
            monnieCache.evictUserAfterCommit(userId);
        }
        return moved;
    }

    private static boolean sendsToBanks(Wallet wallet) {
        return RubiesGateway.PROVIDER_NAME.equalsIgnoreCase(wallet.getProviderName());
    }

    /** The fee for the largest amount that can be sent now, or for the next release when nothing is open. */
    private BigDecimal nextFee(Long userId) {
        List<Envelope> withMoney = envelopes.findLiveByUserIdAndBudgetStatus(userId, BudgetStatus.ACTIVE).stream()
                .filter(e -> !"savings_sweep".equals(type(e)) && left(e).signum() > 0)
                .toList();
        Optional<BigDecimal> now = withMoney.stream()
                .map(e -> orZero(e.getRemainingAmount()).min(left(e)))
                .filter(amount -> amount.signum() > 0)
                .max(Comparator.naturalOrder());
        BigDecimal amount = now.orElseGet(() -> withMoney.stream()
                .filter(e -> e.getNextDisbursementAt() != null)
                .min(Comparator.comparing(Envelope::getNextDisbursementAt))
                .map(NextTransferFeeService::nextRelease)
                .orElse(null));
        if (amount == null) {
            return null;
        }
        MarkupCalculatorService.FeeBreakdown fee = fees.buildBreakdown(amount, userId);
        return fee.bankCharge().add(fee.markupFee()).add(fee.stampDuty());
    }

    private static BigDecimal nextRelease(Envelope e) {
        Object limit = e.getConditions() == null ? null : e.getConditions().get("limit");
        BigDecimal release = limit instanceof Number n ? new BigDecimal(n.toString()) : BigDecimal.ZERO;
        return release.signum() > 0 ? release.min(left(e)) : left(e);
    }

    private static Object type(Envelope e) {
        return e.getConditions() == null ? null : e.getConditions().get("type");
    }

    private static BigDecimal left(Envelope e) {
        return orZero(e.getTotalRemainingAmount()).subtract(orZero(e.getHeldAmount()));
    }

    private static BigDecimal orZero(BigDecimal amount) {
        return amount != null ? amount : BigDecimal.ZERO;
    }
}
