package com.moniewise.moniewise_backend.service;

import com.moniewise.moniewise_backend.entity.TransactionLog;
import com.moniewise.moniewise_backend.enums.TransactionStatus;
import com.moniewise.moniewise_backend.exception.EntityNotFoundException;
import com.moniewise.moniewise_backend.psp.PaymentGateway;
import com.moniewise.moniewise_backend.psp.PaymentGatewayResolver;
import com.moniewise.moniewise_backend.psp.TransferCheck;
import com.moniewise.moniewise_backend.psp.rubies.RubiesGateway;
import com.moniewise.moniewise_backend.repository.TransactionLogRepository;
import com.moniewise.moniewise_backend.repository.WithdrawalRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Lazy;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import javax.annotation.PreDestroy;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Finds out what happened to every bank transfer that has no final answer yet, and finishes it.
 *
 * <p>A transfer is open when the bank accepted it but has not confirmed it, when the bank's answer to
 * our request was lost, or when this server stopped between taking the money and saving the answer. In
 * all three the customer's money is held. Rubies does not message us about outgoing transfers, so asking
 * (a status query, "TSQ") is the only way to finish them.
 *
 * <p>Holding money a little longer can be put right. Paying twice, or refunding a transfer that was
 * paid, cannot. So only a clear "paid" or "not paid" changes anything; see {@link #whatHappened}.
 * Transfers that stay open are reported to the admins by {@link StuckPendingTransferWatch}.
 */
@Component
public class ProcessingTransferRecoveryScheduler {

    private static final Logger logger =
            LoggerFactory.getLogger(ProcessingTransferRecoveryScheduler.class);

    /** By now the request that sent the transfer has ended, so nobody else is still working on it. */
    static final int STALE_AFTER_MINUTES = 3;

    /** How often the job runs, in milliseconds. */
    static final long POLL_INTERVAL_MS = 3L * 60 * 1000; // 3 minutes

    /** Earlier than this, "no record" may only mean that the bank is slow. */
    static final int NO_RECORD_COUNTS_AFTER_MINUTES = 15;

    /** After this many failed questions in a row the bank is down, so the rest waits for the next run. */
    private static final int GIVE_UP_AFTER = 3;

    private final TransactionLogRepository logs;
    private final WithdrawalRepository withdrawals;
    private final ExternalTransferSettlementService budgetTransfers;
    private final PaymentGatewayResolver gateways;
    private final WalletService walletService;
    private final EnvelopeService envelopeService;
    private final SavingsService savingsService;
    private final int[] quickCheckSeconds;

    /** Its own small pool: waiting here must not use up the threads that send notifications. */
    private final ScheduledExecutorService quickChecks = Executors.newScheduledThreadPool(2, task -> {
        Thread thread = new Thread(task, "transfer-check");
        thread.setDaemon(true);
        return thread;
    });

    public ProcessingTransferRecoveryScheduler(
            TransactionLogRepository logs,
            WithdrawalRepository withdrawals,
            ExternalTransferSettlementService budgetTransfers,
            PaymentGatewayResolver gateways,
            @Lazy WalletService walletService,
            @Lazy EnvelopeService envelopeService,
            @Lazy SavingsService savingsService,
            @Value("${moniewise.transfers.check-after-seconds:5,15,35}") int[] quickCheckSeconds) {
        this.logs = logs;
        this.withdrawals = withdrawals;
        this.budgetTransfers = budgetTransfers;
        this.gateways = gateways;
        this.walletService = walletService;
        this.envelopeService = envelopeService;
        this.savingsService = savingsService;
        this.quickCheckSeconds = quickCheckSeconds;
    }

    @PreDestroy
    void stopQuickChecks() {
        quickChecks.shutdownNow();
    }

    // ── When we ask ───────────────────────────────────────────────────────────

    /**
     * Asks a few times within the first minute, when most transfers get their final answer. Whatever is
     * still open after that is picked up by {@link #recoverStuckTransfers()}.
     *
     * <p>Never throws: the money may have left by now, and an error would make that look like a failure.
     *
     * @param reference         the reference of the transfer's row in transaction_logs
     * @param providerReference the bank's own reference, or null when its answer was lost (for the log only)
     */
    public void scheduleImmediateRecovery(String reference, String providerReference) {
        logger.debug("[TransferRecovery] Quick checks booked: ref={} providerRef={}", reference, providerReference);
        try {
            for (int seconds : quickCheckSeconds) {
                quickChecks.schedule(() -> checkNow(reference), seconds, TimeUnit.SECONDS);
            }
        } catch (RejectedExecutionException stopping) {
            logger.info("[TransferRecovery] This server is stopping; the next one asks about ref={}", reference);
        }
    }

    /** Asks about one transfer now. Does nothing when it is already finished. */
    public void checkNow(String reference) {
        try {
            logs.findByReference(reference)
                    .filter(log -> isOpen(log) && RubiesGateway.PROVIDER_NAME.equalsIgnoreCase(log.getProviderName()))
                    .ifPresent(log -> check(log, new Bank()));
        } catch (RuntimeException e) {
            logger.warn("[TransferRecovery] Quick check failed ref={}: {}", reference, e.getMessage(), e);
        }
    }

    /** {@code fixedDelay}, so slow answers from the bank never make two runs overlap. */
    @Scheduled(fixedDelay = POLL_INTERVAL_MS)
    public void recoverStuckTransfers() {
        LocalDateTime now = LocalDateTime.now();
        List<TransactionLog> open = logs.findOpenBankTransfers(
                now.minusMinutes(STALE_AFTER_MINUTES), now.minusDays(1), now.minusDays(7));
        if (open.isEmpty()) {
            return; // nothing to do — avoid noisy logs on quiet servers
        }
        logger.info("[TransferRecovery] {} transfer(s) without a final answer — asking the bank", open.size());

        Bank bank = new Bank();
        for (TransactionLog log : open) {
            if (bank.isDown()) {
                logger.warn("[TransferRecovery] The bank does not answer. The rest waits for the next run.");
                return;
            }
            try {
                check(log, bank);
            } catch (Exception e) {
                // One bad record must not stop the others.
                logger.warn("[TransferRecovery] Error recovering ref={}: {}", log.getReference(), e.getMessage(), e);
            }
        }
    }

    /**
     * A person asked the bank and closes a transfer that stayed open: the last way out when the bank's
     * answers are not clear enough for us.
     *
     * @return false when it was already finished, so nothing changed
     */
    public boolean closeByHand(String reference, boolean paid, String who) {
        TransactionLog log = logs.findByReference(reference)
                .filter(ProcessingTransferRecoveryScheduler::isOurTransfer)
                .orElseThrow(() -> new EntityNotFoundException("No bank transfer with reference " + reference));
        if (!isOpen(log)) {
            return false;
        }
        logger.warn("[TransferRecovery] ref={} closed by hand as {} by {}", reference, paid ? "paid" : "not paid", who);
        finish(log, paid ? Finding.paid(null) : Finding.notPaid("the bank told us it was not paid"));
        return true;
    }

    private static boolean isOpen(TransactionLog log) {
        return log.getStatus() == TransactionStatus.PENDING || log.getStatus() == TransactionStatus.PROCESSING;
    }

    private static boolean isOurTransfer(TransactionLog log) {
        String reference = log.getReference();
        return !reference.endsWith("-FEE") && TRANSFER_PREFIXES.stream().anyMatch(reference::startsWith);
    }

    private static final List<String> FRIEND_PREFIXES = List.of(
            WalletService.PendingWalletP2P.LOG_PREFIX,
            SavingsService.PendingSavingsP2P.LOG_PREFIX,
            EnvelopeService.PendingEnvelopeP2P.LOG_PREFIX);

    private static final List<String> TRANSFER_PREFIXES = List.of(
            WalletService.PendingWalletP2P.LOG_PREFIX,
            SavingsService.PendingSavingsP2P.LOG_PREFIX,
            EnvelopeService.PendingEnvelopeP2P.LOG_PREFIX,
            "EXT-", "AUTO-EXT-", "WD-");

    // ── What we make of the answer ────────────────────────────────────────────

    public enum Verdict { PAID, NOT_PAID, WAIT }

    /**
     * @param sessionId the bank's own reference, when we only learned it now
     * @param reason    the bank's words, for our records and logs
     */
    public record Finding(Verdict verdict, String sessionId, String reason) {

        static Finding paid(String sessionId) {
            return new Finding(Verdict.PAID, sessionId, null);
        }

        static Finding notPaid(String reason) {
            return new Finding(Verdict.NOT_PAID, null, reason);
        }

        static Finding waitBecause(String reason) {
            return new Finding(Verdict.WAIT, null, reason);
        }
    }

    /** Asks the bank about one payment we sent, without changing anything. */
    public Finding whatHappened(TransactionLog log) {
        return whatHappened(log, new Bank());
    }

    private Finding whatHappened(TransactionLog log, Bank bank) {
        String sentAs = sentAs(log);
        BigDecimal amount = log.getAmount().abs();

        // The friend's bank message may have reached us although the answer to our own request did not.
        if (log.getCounterpartyUserId() != null
                && logs.friendWasCredited(log.getCounterpartyUserId(), amount, sentAs)) {
            return Finding.paid(null);
        }
        return log.getProviderReference() != null
                ? whatHappenedToAccepted(log.getProviderReference(), sentAs, amount, bank)
                : whatHappenedToUnanswered(log, sentAs, amount, bank);
    }

    /** The bank took this one, so it must know it. "No record" is then the bank's mistake, never a refund. */
    private static Finding whatHappenedToAccepted(String sessionId, String sentAs, BigDecimal amount, Bank bank) {
        TransferCheck answer = bank.ask(sessionId);
        if (answer.state() == TransferCheck.State.UNCLEAR && !sessionId.equals(sentAs)) {
            TransferCheck byOurReference = bank.ask(sentAs);
            if (byOurReference.isAbout(sentAs, amount)) {
                answer = byOurReference;
            }
        }
        return switch (answer.state()) {
            case PAID -> Finding.paid(null);
            case NOT_PAID -> Finding.notPaid(answer.detail());
            case PENDING, UNCLEAR, NO_ANSWER -> Finding.waitBecause(answer.detail());
        };
    }

    /**
     * We never got the bank's answer, so it may not know this transfer at all. All we have is our own
     * reference, and nothing in Rubies' documents says what it answers for a reference it does not have,
     * or even that it looks transfers up by ours. So an answer only counts when it carries details of this
     * transfer. Without details we first ask two questions whose answers we know:
     * <ol>
     *   <li>a transfer of the same kind that the bank surely paid, by our reference: it must be found;</li>
     *   <li>a reference that never existed: the bank must say the same as about our transfer.</li>
     * </ol>
     * Both true means the bank would have found it and did not, so the money never left.
     */
    private static Finding whatHappenedToUnanswered(TransactionLog log, String sentAs, BigDecimal amount, Bank bank) {
        TransferCheck answer = bank.ask(sentAs);
        if (answer.state() == TransferCheck.State.PENDING || answer.state() == TransferCheck.State.NO_ANSWER) {
            return Finding.waitBecause(answer.detail());
        }
        if (answer.isAbout(sentAs, amount)) {
            return switch (answer.state()) {
                case PAID -> Finding.paid(answer.sessionId());
                case NOT_PAID -> Finding.notPaid(answer.detail());
                default -> Finding.waitBecause(answer.detail());
            };
        }
        if (answer.isForAnotherAmount(amount)) {
            return Finding.waitBecause("the bank has this reference for another amount: " + answer.detail());
        }
        if (log.getCreatedAt() == null
                || log.getCreatedAt().isAfter(LocalDateTime.now().minusMinutes(NO_RECORD_COUNTS_AFTER_MINUTES))) {
            return Finding.waitBecause("no details yet: " + answer.detail());
        }
        if (!bank.findsOurReferences(staysInsideRubies(log))) {
            return Finding.waitBecause("the bank does not find transfers by our reference: " + answer.detail());
        }
        if (answer.state() == TransferCheck.State.NOT_PAID || answer.saysTheSameAs(bank.aboutNothing())) {
            return Finding.notPaid("the bank has no record of it " + answer.detail());
        }
        return Finding.waitBecause("the bank knows something we cannot read: " + answer.detail());
    }

    /** The bank may keep transfers between its own accounts apart from those to other banks. */
    private static boolean staysInsideRubies(TransactionLog log) {
        return log.getCounterpartyUserId() != null
                || log.getReference().startsWith("REV-")
                || log.getExternalBankName() != null
                        && log.getExternalBankName().toLowerCase(Locale.ROOT).contains("rubies");
    }

    /** The questions of one run. Remembers the control answers, so they are asked once per run. */
    private final class Bank {

        private PaymentGateway gateway;
        private final Map<Boolean, Boolean> findsOurReferences = new HashMap<>();
        private TransferCheck aboutNothing;
        private int failedInARow;

        TransferCheck ask(String reference) {
            TransferCheck answer;
            try {
                if (gateway == null) {
                    gateway = gateways.resolveByProviderName(RubiesGateway.PROVIDER_NAME);
                }
                answer = gateway.checkTransfer(reference);
            } catch (RuntimeException e) {
                answer = TransferCheck.of(TransferCheck.State.NO_ANSWER, e.getMessage());
            }
            if (answer == null) {
                answer = TransferCheck.of(TransferCheck.State.NO_ANSWER, "no answer");
            }
            boolean nothingCameBack = answer.state() == TransferCheck.State.NO_ANSWER && answer.code() == null;
            failedInARow = nothingCameBack ? failedInARow + 1 : 0;
            return answer;
        }

        boolean isDown() {
            return failedInARow >= GIVE_UP_AFTER;
        }

        /** @param insideRubies whether to try it with a transfer inside Rubies or with one to another bank */
        boolean findsOurReferences(boolean insideRubies) {
            return findsOurReferences.computeIfAbsent(insideRubies, inside -> {
                LocalDateTime weekAgo = LocalDateTime.now().minusDays(7);
                PageRequest latest = PageRequest.of(0, 20);
                // Our own fees move between two Rubies accounts and keep the reference we sent them with.
                List<TransactionLog> paid = inside
                        ? logs.findLatestCollectedFees(weekAgo, latest)
                        : logs.findLatestPaidBankTransfers(weekAgo, latest);
                return paid.stream()
                        .filter(log -> staysInsideRubies(log) == inside)
                        .findFirst()
                        .map(log -> {
                            TransferCheck answer = ask(log.getReference());
                            return answer.state() == TransferCheck.State.PAID
                                    && answer.isAbout(log.getReference(), log.getAmount());
                        })
                        .orElse(false);
            });
        }

        TransferCheck aboutNothing() {
            if (aboutNothing == null) {
                aboutNothing = ask("WD-0-" + UUID.randomUUID());
            }
            return aboutNothing;
        }
    }

    // ── What we do about it ───────────────────────────────────────────────────

    private void check(TransactionLog log, Bank bank) {
        Finding finding = whatHappened(log, bank);
        if (finding.verdict() == Verdict.NOT_PAID && log.getCounterpartyUserId() == null
                && logs.wasReturnedAsDeposit(log.getUserId(), log.getAmount().abs(), log.getCreatedAt())) {
            finding = Finding.waitBecause("the bank's return was already added as a deposit, so a person must close this one");
        }
        if (finding.verdict() == Verdict.WAIT) {
            logger.info("[TransferRecovery] ref={} stays held: {}", log.getReference(), finding.reason());
            return;
        }
        finish(log, finding);
        logger.info("[TransferRecovery] ref={} → {} {}", log.getReference(), finding.verdict(),
                finding.reason() == null ? "" : finding.reason());
    }

    /** Every one of these locks the records and checks again, so finishing twice changes nothing. */
    private void finish(TransactionLog log, Finding finding) {
        boolean paid = finding.verdict() == Verdict.PAID;
        String reference = log.getReference();
        if (reference.startsWith(WalletService.PendingWalletP2P.LOG_PREFIX)) {
            walletService.settleLateWalletP2P(log.getId(), paid, finding.sessionId(), finding.reason());
        } else if (reference.startsWith(SavingsService.PendingSavingsP2P.LOG_PREFIX)) {
            savingsService.settleLateSavingsP2P(log.getId(), paid, finding.sessionId(), finding.reason());
        } else if (reference.startsWith(EnvelopeService.PendingEnvelopeP2P.LOG_PREFIX)) {
            envelopeService.settleLateEnvelopeP2P(log.getId(), paid, finding.sessionId(), finding.reason());
        } else if (log.getSourceEnvelopeId() != null) {
            budgetTransfers.settleExternalTransfer(reference, paid ? "SUCCESS" : "FAILED", finding.sessionId());
        } else {
            withdrawals.findIdByClientReference(reference).ifPresent(id -> {
                if (paid) {
                    walletService.confirmWithdrawalPaid(id, finding.sessionId());
                } else {
                    walletService.markWithdrawalFailed(id, finding.reason());
                }
            });
        }
    }

    /** The reference the bank got from us. Rows for a friend's transfer carry a prefix in front of it. */
    private static String sentAs(TransactionLog log) {
        String reference = log.getReference();
        for (String prefix : FRIEND_PREFIXES) {
            if (reference.startsWith(prefix)) {
                return reference.substring(prefix.length());
            }
        }
        return reference;
    }
}
