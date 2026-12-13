package com.moniewise.moniewise_backend.config;

import com.moniewise.moniewise_backend.repository.TransactionLogRepository;
import com.moniewise.moniewise_backend.service.ExternalTransferSettlementService;
import com.moniewise.moniewise_backend.service.ProcessingTransferRecoveryScheduler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.List;

/**
 * On every startup, asks the bank about envelope-to-bank transfers that are still PROCESSING, so a
 * restart never leaves one waiting for the next run of the follow-up job.
 *
 * <p>It used to mark all of them as sent without asking. That was made for one old batch that an admin
 * had checked with the bank, but it ran on every restart: a transfer the bank refused during a deploy
 * was then shown as sent, and the customer's money was gone. Now only the bank's answer counts.
 *
 * <p>Runs {@link Async}, so it never delays startup.
 */
@Component
public class StartupSettlementRunner {

    private static final Logger logger = LoggerFactory.getLogger(StartupSettlementRunner.class);

    /** Younger ones are covered by the follow-up job, which starts with the server. */
    private static final int MIN_AGE_MINUTES = 10;

    private final TransactionLogRepository transactionLogRepository;
    private final ExternalTransferSettlementService settlementService;
    private final ProcessingTransferRecoveryScheduler transferFollowUps;

    public StartupSettlementRunner(TransactionLogRepository transactionLogRepository,
                                   ExternalTransferSettlementService settlementService,
                                   ProcessingTransferRecoveryScheduler transferFollowUps) {
        this.transactionLogRepository = transactionLogRepository;
        this.settlementService        = settlementService;
        this.transferFollowUps        = transferFollowUps;
    }

    @Async
    @EventListener(ApplicationReadyEvent.class)
    public void settleStuckTransfersOnStartup() {
        List<String> open = transactionLogRepository.findReferencesOfProcessingEnvelopeTransfers(
                LocalDateTime.now().minusMinutes(MIN_AGE_MINUTES));
        if (open.isEmpty()) {
            logger.info("[StartupSettlement] No PROCESSING envelope transfers found — nothing to do.");
            return;
        }

        logger.info("[StartupSettlement] {} envelope transfer(s) still PROCESSING after {} min — asking the bank",
                open.size(), MIN_AGE_MINUTES);
        open.forEach(transferFollowUps::checkNow);

        // ── Retry failed revenue fee collections ──────────────────────────────
        // Catches COMPLETED transfers whose fee was never collected (Rubies API blip,
        // revenue account not yet configured). The bank is asked first whether it already was.
        try {
            int retried = settlementService.retryFailedFeeCollections();
            logger.info("[StartupSettlement] Fee collections tried again: {}", retried);
        } catch (Exception e) {
            logger.warn("[StartupSettlement] Retrying fee collections failed: {}", e.getMessage());
        }
    }
}
