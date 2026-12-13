package com.moniewise.moniewise_backend.service;

import com.moniewise.moniewise_backend.dto.request.AutoTransferSetupRequest;
import com.moniewise.moniewise_backend.dto.response.AutoTransferResponse;
import com.moniewise.moniewise_backend.dto.response.WithdrawalQuoteResponse;
import com.moniewise.moniewise_backend.entity.*;
import com.moniewise.moniewise_backend.enums.NotificationType;
import com.moniewise.moniewise_backend.enums.TransactionStatus;
import com.moniewise.moniewise_backend.enums.TransactionType;
import com.moniewise.moniewise_backend.exception.EntityNotFoundException;
import com.moniewise.moniewise_backend.psp.PaymentGateway;
import com.moniewise.moniewise_backend.psp.PaymentGatewayResolver;
import com.moniewise.moniewise_backend.psp.TransferOutcomeUnknownException;
import com.moniewise.moniewise_backend.psp.rubies.RubiesGateway;
import com.moniewise.moniewise_backend.repository.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
public class EnvelopeAutoTransferService {

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    @org.springframework.context.annotation.Lazy
    private com.moniewise.moniewise_backend.aml.OutflowGuard outflowGuard;

    private static final Logger logger = LoggerFactory.getLogger(EnvelopeAutoTransferService.class);

    /** The app sends people without a PIN to More, then Security & Privacy. */
    public static final String NO_PIN_MESSAGE = "Create a transaction PIN first.";

    private final EnvelopeAutoTransferRepository autoTransferRepository;
    private final EnvelopeRepository envelopeRepository;
    private final UserService userService;
    private final WalletService walletService;
    private final PaymentGatewayResolver paymentGatewayResolver;
    private final TransactionLogRepository transactionLogRepository;
    private final OutboxEventRepository outboxEventRepository;
    private final ScheduledTaskRepository scheduledTaskRepository;
    private final ProcessingTransferRecoveryScheduler transferRecoveryScheduler;
    private final MonnieCacheInvalidationService monnieCacheInvalidationService;

    /** The customer's "Fee Cover": money set aside from the wallet to pay transfer charges. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    @org.springframework.context.annotation.Lazy
    private FeeReserveService feeReserveService;

    public EnvelopeAutoTransferService(
            EnvelopeAutoTransferRepository autoTransferRepository,
            EnvelopeRepository envelopeRepository,
            UserService userService,
            WalletService walletService,
            PaymentGatewayResolver paymentGatewayResolver,
            TransactionLogRepository transactionLogRepository,
            OutboxEventRepository outboxEventRepository,
            ScheduledTaskRepository scheduledTaskRepository,
            @Lazy ProcessingTransferRecoveryScheduler transferRecoveryScheduler,
            MonnieCacheInvalidationService monnieCacheInvalidationService) {
        this.autoTransferRepository = autoTransferRepository;
        this.envelopeRepository = envelopeRepository;
        this.userService = userService;
        this.walletService = walletService;
        this.paymentGatewayResolver = paymentGatewayResolver;
        this.transactionLogRepository = transactionLogRepository;
        this.outboxEventRepository = outboxEventRepository;
        this.scheduledTaskRepository = scheduledTaskRepository;
        this.transferRecoveryScheduler = transferRecoveryScheduler;
        this.monnieCacheInvalidationService = monnieCacheInvalidationService;
    }

    @Transactional
    public AutoTransferResponse setupAutoTransfer(Long envelopeId, AutoTransferSetupRequest request, String email) {
        User user = userService.findByEmail(email);

        if (!userService.hasPin(user)) {
            throw new IllegalArgumentException(NO_PIN_MESSAGE);
        }
        if (!userService.verifyTransactionPin(user, request.getTransactionPin())) {
            throw new IllegalArgumentException("Invalid transaction PIN");
        }

        Envelope envelope = envelopeRepository.findByIdAndBudgetUserEmailForUpdate(envelopeId, email)
                .orElseThrow(() -> new EntityNotFoundException("Envelope not found"));

        String resolvedName = walletService.resolveBankAccount(
                user.getId(), request.getBankCode(), request.getAccountNumber());
        if (resolvedName == null || resolvedName.isBlank()) {
            throw new IllegalArgumentException("Could not resolve account name — please verify the bank code and account number.");
        }

        EnvelopeAutoTransfer config = autoTransferRepository.findByEnvelopeId(envelopeId)
                .orElse(new EnvelopeAutoTransfer());
        config.setEnvelope(envelope);
        config.setUser(user);
        config.setBankCode(request.getBankCode());
        config.setBankName(request.getBankName());
        config.setAccountNumber(request.getAccountNumber());
        config.setAccountName(resolvedName);
        config.setUpdatedAt(LocalDateTime.now());
        if (config.getCreatedAt() == null) {
            config.setCreatedAt(LocalDateTime.now());
        }
        autoTransferRepository.save(config);

        envelope.setIsAutomated(true);
        envelopeRepository.save(envelope);

        monnieCacheInvalidationService.evictUserAfterCommit(user.getId());

        return buildResponse(config, envelope);
    }

    @Transactional
    public void disableAutoTransfer(Long envelopeId, String email) {
        User user = userService.findByEmail(email);
        Envelope envelope = envelopeRepository.findByIdAndBudgetUserEmailForUpdate(envelopeId, email)
                .orElseThrow(() -> new EntityNotFoundException("Envelope not found"));

        autoTransferRepository.deleteByEnvelopeId(envelopeId);

        envelope.setIsAutomated(false);
        envelopeRepository.save(envelope);

        scheduledTaskRepository.cancelPendingByEnvelopeIdAndTaskType(envelopeId, "AUTO_TRANSFER");

        monnieCacheInvalidationService.evictUserAfterCommit(user.getId());
    }

    public AutoTransferResponse getAutoTransferStatus(Long envelopeId, String email) {
        User user = userService.findByEmail(email);
        Envelope envelope = envelopeRepository.findByIdAndBudget_UserEmail(envelopeId, email)
                .orElseThrow(() -> new EntityNotFoundException("Envelope not found"));

        EnvelopeAutoTransfer config = autoTransferRepository.findByEnvelopeIdAndUserId(envelopeId, user.getId())
                .orElse(null);

        if (config == null && !isAutoTransferProcessStarted(envelopeId)) return null;
        return buildResponse(config, envelope);
    }

    /**
     * Sends an envelope's money to its saved bank account. No database connection is
     * held while the bank answers:
     *   1. short transaction: checks, fees, hold on the envelope, PENDING logs;
     *   2. the transfer request to the bank, outside any transaction;
     *   3. short transaction: PROCESSING (settled later by TSQ/webhook, as before), or
     *      on refusal undo exactly what step 1 took, then rethrow so the scheduler retries.
     * From the moment the bank may have the transfer nothing is thrown any more: the scheduler would
     * send it again. The money stays held and the follow-up asks the bank what happened.
     */
    public void executeAutoTransfer(Long envelopeId) {
        PendingAuto p = autoTx().execute(status -> startAutoTransfer(envelopeId));
        if (p == null) {
            return; // skipped; any notice was saved in step 1
        }

        String providerRef;
        try {
            PaymentGateway rubiesGateway = paymentGatewayResolver.resolveByProviderName(RubiesGateway.PROVIDER_NAME);
            providerRef = rubiesGateway.initiateTransferWithContext(
                    p.providerWalletRef(),
                    p.senderName(),
                    p.bankCode(),
                    p.bankName(),
                    p.accountNumber(),
                    p.accountName(),
                    p.amount(),
                    p.reference(),
                    "Auto-transfer from " + p.envelopeName()
            );
        } catch (TransferOutcomeUnknownException unknown) {
            logger.error("Auto-transfer: the bank's answer was lost, the money stays held: envelope={}, ref={}, cause={}",
                    envelopeId, p.reference(), unknown.getMessage());
            transferRecoveryScheduler.scheduleImmediateRecovery(p.reference(), null);
            return;
        } catch (RuntimeException e) {
            autoTx().executeWithoutResult(status -> failAutoTransfer(p, e.getMessage()));
            throw e;
        }

        try {
            autoTx().executeWithoutResult(status -> acceptAutoTransfer(p, providerRef));
        } catch (RuntimeException ours) {
            logger.error("Auto-transfer sent, but the result was not saved: envelope={}, ref={}, sessionId={}",
                    envelopeId, p.reference(), providerRef, ours);
        }

        // After the PROCESSING state is saved, so the status poll can find it.
        transferRecoveryScheduler.scheduleImmediateRecovery(p.reference(), providerRef);

        logger.info("Auto-transfer initiated: envelope={}, amount=₦{}, ref={}, recipient={}",
                envelopeId, p.amount(), p.reference(), p.accountName());
    }

    /** What steps 2 and 3 need from step 1. Plain values only, no database objects. */
    record PendingAuto(Long userId, Long envelopeId, String envelopeName, String reference,
                       BigDecimal amount, BigDecimal totalFee, BigDecimal coveredFromReserve,
                       String providerWalletRef, String senderName,
                       String bankCode, String bankName, String accountNumber, String accountName) {}

    /** Step 1. Returns null when the transfer is skipped. */
    PendingAuto startAutoTransfer(Long envelopeId) {
        Envelope envelope = envelopeRepository.findByIdForUpdate(envelopeId).orElse(null);
        if (envelope == null) {
            logger.warn("Auto-transfer: envelope {} not found", envelopeId);
            return null;
        }

        if (!Boolean.TRUE.equals(envelope.getIsAutomated())) {
            logger.info("Auto-transfer skipped for envelope {}: automation disabled", envelopeId);
            return null;
        }

        EnvelopeAutoTransfer config = autoTransferRepository.findByEnvelopeId(envelopeId).orElse(null);
        if (config == null) {
            logger.warn("Auto-transfer: no config for envelope {}", envelopeId);
            return null;
        }

        BigDecimal amount = envelope.getRemainingAmount();
        if (amount == null || amount.compareTo(BigDecimal.ZERO) <= 0) {
            logger.info("Auto-transfer skipped for envelope {}: no disbursed amount available", envelopeId);
            return null;
        }

        User user = config.getUser();
        Long userId = user.getId();

        // A review hold or freeze keeps the money in the budget. Nothing is lost:
        // it stays in the envelope until the review clears.
        if (outflowGuard != null) {
            try {
                outflowGuard.authorize(userId, amount, com.moniewise.moniewise_backend.aml.OutflowGuard.Channel.SCHEDULED_RELEASE);
            } catch (com.moniewise.moniewise_backend.aml.OutflowBlockedException blocked) {
                logger.warn("Auto-transfer for envelope {} held: {}", envelopeId, blocked.getCode());
                saveNotification(NotificationType.AUTO_TRANSFER_FAILED, envelope,
                        Map.of("envelopeName", safeName(envelope), "reason", blocked.getMessage()));
                return null;
            }
        }

        Wallet wallet = walletService.getWalletByUserId(userId);

        if (wallet == null || wallet.getProviderWalletRef() == null) {
            logger.error("Auto-transfer: wallet not configured for user {}", userId);
            saveNotification(NotificationType.AUTO_TRANSFER_FAILED, envelope,
                    Map.of("envelopeName", safeName(envelope), "reason", "Wallet not configured"));
            return null;
        }

        boolean isRubies = RubiesGateway.PROVIDER_NAME.equalsIgnoreCase(wallet.getProviderName());
        if (!isRubies) {
            logger.error("Auto-transfer: only Rubies wallets are supported. User {} has {}", userId, wallet.getProviderName());
            saveNotification(NotificationType.AUTO_TRANSFER_FAILED, envelope,
                    Map.of("envelopeName", safeName(envelope), "reason", "Wallet provider not supported for auto-transfers"));
            return null;
        }

        WithdrawalQuoteResponse quote = walletService.quoteWithdrawal(amount, userId);
        BigDecimal markupFee = quote.getFee();
        BigDecimal bankCharge = quote.getBankCharge();
        BigDecimal stampDuty = quote.getStampDuty();
        BigDecimal totalFee = bankCharge.add(markupFee).add(stampDuty);

        BigDecimal walletBalance = wallet.getBalance() != null ? wallet.getBalance() : BigDecimal.ZERO;
        // Fee Cover exists to pay exactly these charges, so count it, the same
        // way a manual transfer does. Only the free wallet balance used to be
        // checked, so a transfer was skipped even with enough Fee Cover.
        BigDecimal feeCover = feeCoverBalance(userId);
        if (walletBalance.add(feeCover).compareTo(totalFee) < 0) {
            logger.warn("Auto-transfer skipped for envelope {}: wallet and fee cover cannot cover fees. "
                    + "Need ₦{}, wallet ₦{}, fee cover ₦{}", envelopeId, totalFee, walletBalance, feeCover);
            saveNotification(NotificationType.AUTO_TRANSFER_INSUFFICIENT_FUNDS, envelope,
                    Map.of("envelopeName", safeName(envelope),
                            "amount", String.format("%,.2f", amount),
                            "fee", String.format("%,.2f", totalFee)));
            return null;
        }

        BigDecimal availableVault = safeAmount(envelope.getTotalRemainingAmount())
                .subtract(safeAmount(envelope.getHeldAmount()));
        if (amount.compareTo(availableVault) > 0) {
            logger.warn("Auto-transfer skipped for envelope {}: insufficient vault balance. Need ₦{}, available ₦{}",
                    envelopeId, amount, availableVault);
            saveNotification(NotificationType.AUTO_TRANSFER_INSUFFICIENT_FUNDS, envelope,
                    Map.of("envelopeName", safeName(envelope),
                            "amount", String.format("%,.2f", amount),
                            "fee", String.format("%,.2f", totalFee)));
            return null;
        }

        // Same order as a manual transfer: Fee Cover pays first, the wallet the rest.
        String reference = "AUTO-EXT-" + UUID.randomUUID();
        BigDecimal coveredFromReserve = feeReserveService != null
                ? feeReserveService.coverFeesFromReserve(userId, totalFee, reference)
                : BigDecimal.ZERO;
        walletService.deductTransferFee(userId, totalFee, bankCharge, markupFee);

        envelope.setRemainingAmount(envelope.getRemainingAmount().subtract(amount));
        envelope.setHeldAmount(safeAmount(envelope.getHeldAmount()).add(amount));
        envelopeRepository.save(envelope);

        TransactionLog feeTxn = null;
        if (markupFee.compareTo(BigDecimal.ZERO) > 0) {
            feeTxn = TransactionLog.builder()
                    .userId(userId)
                    .budgetId(envelope.getBudget().getId())
                    .sourceEnvelopeId(envelopeId)
                    .externalBankName(config.getBankName())
                    .externalBankCode(config.getBankCode())
                    .externalAccountNumber(config.getAccountNumber())
                    .externalAccountName(config.getAccountName())
                    .amount(markupFee.negate())
                    .fee(BigDecimal.ZERO)
                    .transactionType(TransactionType.ENVELOPE_EXTERNAL_TRANSFER_FEE)
                    .status(TransactionStatus.PENDING)
                    .reference(reference + "-FEE")
                    .providerName(RubiesGateway.PROVIDER_NAME)
                    .description("Auto-transfer fee for " + reference)
                    .createdAt(LocalDateTime.now())
                    .build();
            transactionLogRepository.save(feeTxn);
        }

        TransactionLog txn = TransactionLog.builder()
                .userId(userId)
                .budgetId(envelope.getBudget().getId())
                .sourceEnvelopeId(envelopeId)
                .externalBankName(config.getBankName())
                .externalBankCode(config.getBankCode())
                .externalAccountNumber(config.getAccountNumber())
                .externalAccountName(config.getAccountName())
                .amount(amount.negate())
                .fee(markupFee)
                .stampDuty(stampDuty)
                .transactionType(TransactionType.ENVELOPE_TO_EXTERNAL)
                .status(TransactionStatus.PENDING)
                .reference(reference)
                .providerName(RubiesGateway.PROVIDER_NAME)
                .description("Auto-transfer to " + config.getAccountName() + " (" + config.getBankName() + ")")
                .createdAt(LocalDateTime.now())
                .build();
        transactionLogRepository.save(txn);

        if (totalFee.compareTo(BigDecimal.ZERO) > 0) {
            walletService.logTransferFeeDebit(
                    userId, totalFee, bankCharge, markupFee,
                    reference, amount, config.getAccountName(), config.getBankName());
        }

        return new PendingAuto(userId, envelopeId, envelope.getName(), reference, amount, totalFee,
                coveredFromReserve, wallet.getProviderWalletRef(), walletService.resolveDisplayName(user),
                config.getBankCode(), config.getBankName(), config.getAccountNumber(), config.getAccountName());
    }

    /** Step 3, bank accepted: PROCESSING until the bank confirms it. */
    private void acceptAutoTransfer(PendingAuto p, String providerRef) {
        TransactionLog txn = transactionLogRepository.findByReferenceForUpdate(p.reference())
                .orElseThrow(() -> new IllegalStateException("Pending auto-transfer log missing: " + p.reference()));
        if (txn.getStatus() != TransactionStatus.PENDING) {
            return; // the bank's final answer arrived before we saved this one
        }
        txn.setProviderReference(providerRef);
        txn.setStatus(TransactionStatus.PROCESSING);
        transactionLogRepository.save(txn);
        transactionLogRepository.findByReference(p.reference() + "-FEE").ifPresent(feeTxn -> {
            feeTxn.setStatus(TransactionStatus.PROCESSING);
            transactionLogRepository.save(feeTxn);
        });
        monnieCacheInvalidationService.evictUserAfterCommit(p.userId());
    }

    /** Step 3, bank refused: undo exactly what step 1 took (what the old rollback did). */
    void failAutoTransfer(PendingAuto p, String reason) {
        TransactionLog txn = transactionLogRepository.findByReferenceForUpdate(p.reference()).orElse(null);
        if (txn != null && txn.getStatus() != TransactionStatus.PENDING) {
            return; // already settled; never undo twice
        }
        Envelope envelope = envelopeRepository.findByIdForUpdate(p.envelopeId()).orElse(null);
        if (envelope != null) {
            HeldBudgetMoney.giveBack(envelope, p.amount(), p.userId(), "bank transfer", walletService);
            envelopeRepository.save(envelope);
        }
        walletService.refundTransferFee(p.userId(), p.totalFee());
        if (feeReserveService != null) {
            feeReserveService.returnCoveredFees(p.userId(), p.coveredFromReserve(), p.reference());
        }
        if (txn != null) {
            txn.setStatus(TransactionStatus.FAILED);
            txn.setDescription(txn.getDescription() + " | Failed: " + reason);
            transactionLogRepository.save(txn);
        }
        transactionLogRepository.findByReference(p.reference() + "-FEE").ifPresent(feeTxn -> {
            feeTxn.setStatus(TransactionStatus.FAILED);
            transactionLogRepository.save(feeTxn);
        });
        transactionLogRepository.findByReference("WFT-" + p.reference()).ifPresent(wft -> {
            wft.setStatus(TransactionStatus.FAILED);
            transactionLogRepository.save(wft);
        });
        monnieCacheInvalidationService.evictUserAfterCommit(p.userId());
    }

    private org.springframework.transaction.support.TransactionTemplate autoTransactionTemplate;

    @org.springframework.beans.factory.annotation.Autowired
    void setTransactionManager(org.springframework.transaction.PlatformTransactionManager transactionManager) {
        this.autoTransactionTemplate = new org.springframework.transaction.support.TransactionTemplate(transactionManager);
    }

    private org.springframework.transaction.support.TransactionTemplate autoTx() {
        if (autoTransactionTemplate == null) {
            throw new IllegalStateException("Transaction manager not set");
        }
        return autoTransactionTemplate;
    }

    private BigDecimal feeCoverBalance(Long userId) {
        if (feeReserveService == null) {
            return BigDecimal.ZERO;
        }
        com.moniewise.moniewise_backend.entity.FeeReserve reserve = feeReserveService.getReserve(userId);
        return reserve == null || reserve.getBalance() == null ? BigDecimal.ZERO : reserve.getBalance();
    }

    public void notifyAutoTransferExhausted(Envelope envelope) {
        saveNotification(NotificationType.AUTO_TRANSFER_FAILED, envelope,
                Map.of("envelopeName", safeName(envelope),
                        "reason", "Auto-transfer failed after 3 attempts. Please check your envelope and try a manual transfer."));
    }

    private void saveNotification(NotificationType type, Envelope envelope, Map<String, Object> params) {
        Long userId = envelope.getBudget().getUser().getId();
        Long budgetId = envelope.getBudget().getId();

        OutboxEvent event = new OutboxEvent();
        event.setEventType(type.name());
        event.setUserId(userId);
        event.setBudgetId(budgetId);
        event.setEnvelopeId(envelope.getId());
        event.setPayload(new HashMap<>(params));
        event.setStatus("PENDING");
        event.setRetryCount(0);
        event.setCreatedAt(LocalDateTime.now());
        event.setTtlSeconds(86_400L);
        outboxEventRepository.save(event);
    }

    private AutoTransferResponse buildResponse(EnvelopeAutoTransfer config, Envelope envelope) {
        AutoTransferResponse response = new AutoTransferResponse();
        boolean processing = isAutoTransferProcessStarted(envelope.getId());
        response.setId(config != null ? config.getId() : null);
        response.setEnvelopeId(envelope.getId());
        response.setBankCode(config != null ? config.getBankCode() : null);
        response.setBankName(config != null ? config.getBankName() : null);
        response.setAccountNumber(config != null ? config.getAccountNumber() : null);
        response.setAccountName(config != null ? config.getAccountName() : null);
        response.setAutomated(Boolean.TRUE.equals(envelope.getIsAutomated()));
        response.setProcessing(processing);
        response.setProcessStatus(processing
                ? "PROCESSING"
                : (Boolean.TRUE.equals(envelope.getIsAutomated()) ? "ACTIVE" : "DISABLED"));
        response.setProcessMessage(processing
                ? "Auto-transfer has started and is awaiting final confirmation."
                : null);
        response.setCreatedAt(config != null ? config.getCreatedAt() : null);
        return response;
    }

    private boolean isAutoTransferProcessStarted(Long envelopeId) {
        return transactionLogRepository.existsBySourceEnvelopeIdAndTransactionTypeAndStatusInAndReferenceStartingWith(
                envelopeId,
                TransactionType.ENVELOPE_TO_EXTERNAL,
                List.of(TransactionStatus.PENDING, TransactionStatus.PROCESSING),
                "AUTO-EXT-");
    }

    private BigDecimal safeAmount(BigDecimal value) {
        return value != null ? value : BigDecimal.ZERO;
    }

    private String safeName(Envelope envelope) {
        return envelope.getName() != null ? envelope.getName() : "Envelope";
    }
}
