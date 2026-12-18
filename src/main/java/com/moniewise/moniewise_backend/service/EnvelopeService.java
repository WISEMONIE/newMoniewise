package com.moniewise.moniewise_backend.service;

import com.moniewise.moniewise_backend.dto.response.WithdrawableEnvelopesResponse;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.moniewise.moniewise_backend.config.BudgetLifeCycleManager;
import com.moniewise.moniewise_backend.config.GenericNotificationEvent;
import com.moniewise.moniewise_backend.controller.BudgetController;
import com.moniewise.moniewise_backend.dto.ExternalTransferQuoteResponse;
import com.moniewise.moniewise_backend.dto.TransferFeeQuote;
import com.moniewise.moniewise_backend.dto.response.WithdrawalQuoteResponse;
import com.moniewise.moniewise_backend.dto.request.EnvelopeRequest;
import com.moniewise.moniewise_backend.dto.request.P2PTransferRequest;
import com.moniewise.moniewise_backend.dto.response.EnvelopeResponse;
import com.moniewise.moniewise_backend.dto.response.ExternalTransferResponse;
import com.moniewise.moniewise_backend.entity.*;
import com.moniewise.moniewise_backend.enums.*;
import com.moniewise.moniewise_backend.exception.EntityNotFoundException;
import com.moniewise.moniewise_backend.externalTransfers.PaymentProvider;
import com.moniewise.moniewise_backend.psp.PaymentGateway;
import com.moniewise.moniewise_backend.psp.PaymentGatewayResolver;
import com.moniewise.moniewise_backend.psp.ProvidusExpressGateway;
import com.moniewise.moniewise_backend.psp.SecureWaveGateway;
import com.moniewise.moniewise_backend.psp.TransferOutcomeUnknownException;
import com.moniewise.moniewise_backend.psp.rubies.RubiesGateway;
import com.moniewise.moniewise_backend.repository.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Lazy;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import javax.annotation.PostConstruct;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.*;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

@Service
public class EnvelopeService {

    /** The AML check before money leaves (freeze, review hold, first-day limit). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    @org.springframework.context.annotation.Lazy
    private com.moniewise.moniewise_backend.aml.OutflowGuard outflowGuard;

    private void checkOutflow(Long userId, java.math.BigDecimal amount,
                              com.moniewise.moniewise_backend.aml.OutflowGuard.Channel channel) {
        if (outflowGuard != null) {
            outflowGuard.authorize(userId, amount, channel);
        }
    }

    private TransferOnceService transferOnce;

    @org.springframework.beans.factory.annotation.Autowired
    void setTransferOnce(TransferOnceService transferOnce) {
        this.transferOnce = transferOnce;
    }

    private static final Logger logger = LoggerFactory.getLogger(EnvelopeService.class);

    /** Rubies MFB NIP bank code — used for internal (Rubies-to-Rubies) P2P book transfers. */
    private static final String RUBIES_BANK_CODE = "090175";
    private static final String RUBIES_BANK_NAME = "Rubies MFB";

    private final EnvelopeRepository envelopeRepository;
    private final BudgetRepository budgetRepository;
    private final RevenueLogRepository revenueLogRepository;
    private final UserService userService;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final TransactionLogRepository transactionLogRepository;
//    private final NotificationService notificationService;
    private final ApplicationEventPublisher eventPublisher;
    private final WalletService walletService;
    private final ScheduledTaskRepository scheduledTaskRepository;
    private final BudgetLifeCycleManager budgetLifeCycleManager;
    private final BudgetService budgetService;
    private final PendingDisbursementRepository pendingDisbursementRepository;
    private final JdbcTemplate jdbcTemplate;
    private final BeneficiaryService beneficiaryService;
    private final PaymentProvider paymentProvider;
    private final ProvidusExpressGateway providusExpressGateway;
    private final PaymentGatewayResolver paymentGatewayResolver;

    private final TransferFeeService transferFeeService;
    private final MonnieCacheInvalidationService monnieCacheInvalidationService;
    private final ProcessingTransferRecoveryScheduler transferRecoveryScheduler;
    private final PayeelordVasTransactionRepository vasTransactionRepository;
    private final ActivationJourneyNudgeService activationJourneyNudgeService;
    private final FeeReserveService feeReserveService;

    @Value("${moniewise.revenue.wallet.user-id}")
    private Long revenueWalletUserId;

    public EnvelopeService(
            EnvelopeRepository envelopeRepository,
            BudgetRepository budgetRepository,
            RevenueLogRepository revenueLogRepository,
            UserService userService,
            TransactionLogRepository transactionLogRepository,
            NotificationService notificationService,
            ApplicationEventPublisher eventPublisher, WalletService walletService,
            ScheduledTaskRepository scheduledTaskRepository,
            @Lazy BudgetLifeCycleManager budgetLifeCycleManager,
            BudgetService budgetService, PendingDisbursementRepository pendingDisbursementRepository,
            JdbcTemplate jdbcTemplate, BeneficiaryService beneficiaryService, PaymentProvider paymentProvider,
            ProvidusExpressGateway providusExpressGateway, PaymentGatewayResolver paymentGatewayResolver,
            TransferFeeService transferFeeService,
            MonnieCacheInvalidationService monnieCacheInvalidationService,
            @Lazy ProcessingTransferRecoveryScheduler transferRecoveryScheduler,
            PayeelordVasTransactionRepository vasTransactionRepository,
            ActivationJourneyNudgeService activationJourneyNudgeService,
            @Lazy FeeReserveService feeReserveService) {
        this.envelopeRepository = envelopeRepository;
        this.budgetRepository = budgetRepository;
        this.revenueLogRepository = revenueLogRepository;
        this.userService = userService;
        this.transactionLogRepository = transactionLogRepository;
        this.eventPublisher = eventPublisher;
//        this.notificationService = notificationService;
        this.walletService = walletService;
        this.scheduledTaskRepository = scheduledTaskRepository;
        this.budgetLifeCycleManager = budgetLifeCycleManager;
        this.budgetService = budgetService;
        this.pendingDisbursementRepository = pendingDisbursementRepository;
        this.jdbcTemplate = jdbcTemplate;
        this.beneficiaryService = beneficiaryService;
        this.paymentProvider = paymentProvider;
        this.providusExpressGateway = providusExpressGateway;
        this.paymentGatewayResolver = paymentGatewayResolver;
        this.transferFeeService = transferFeeService;
        this.monnieCacheInvalidationService = monnieCacheInvalidationService;
        this.transferRecoveryScheduler = transferRecoveryScheduler;
        this.vasTransactionRepository = vasTransactionRepository;
        this.activationJourneyNudgeService = activationJourneyNudgeService;
        this.feeReserveService = feeReserveService;
    }

    @PostConstruct
    public void init() {
        logger.info("Revenue Wallet User ID: {}", revenueWalletUserId);
    }

    // Ã¢Å“â€¦ TIMEZONE FIX: Uses Lagos Time for consistency
    private LocalDateTime fetchCurrentDateTimeFromDatabase() {
        return ZonedDateTime.now(ZoneId.of("Africa/Lagos")).toLocalDateTime();
    }

    // Restored this method from your original code
    private LocalDateTime fetchUserLocalTime(User user) {
        ZonedDateTime nowUTC = ZonedDateTime.now(ZoneId.of("UTC"));
        return nowUTC.withZoneSameInstant(user.getZoneId()).toLocalDateTime();
    }

    private String processProvidusP2pIfEnabled(User sender, User recipient, BigDecimal amount) {
        if (!providusExpressGateway.isEnabled()) {
            return null;
        }

        Wallet senderWallet = walletService.getWalletByUserId(sender.getId());
        Wallet recipientWallet = walletService.getWalletByUserId(recipient.getId());

        if (!isProvidusWallet(senderWallet) || !isProvidusWallet(recipientWallet)) {
            throw new IllegalStateException("Providus P2P is enabled, but both users do not have Providus wallets.");
        }

        if (senderWallet.getProviderCustomerRef() == null || senderWallet.getProviderCustomerRef().isBlank()) {
            throw new IllegalStateException("Sender Providus customer reference is missing.");
        }

        if (recipientWallet.getAccountNumber() == null || recipientWallet.getAccountNumber().isBlank()) {
            throw new IllegalStateException("Recipient Providus account number is missing.");
        }

        String reference = providusExpressGateway.initiateWalletTransfer(
                senderWallet.getProviderCustomerRef(),
                recipientWallet.getAccountNumber(),
                amount
        );

        logger.info("Providus P2P transfer completed from user {} to user {} with reference {}",
                sender.getId(), recipient.getId(), reference);

        return reference;
    }

    private boolean isProvidusWallet(Wallet wallet) {
        return wallet != null
                && wallet.getProviderName() != null
                && wallet.getProviderName().equalsIgnoreCase(ProvidusExpressGateway.PROVIDER_NAME);
    }

    private String initiateProvidusExternalTransfer(User sender,
                                                    BudgetController.ExternalAccount externalAccount,
                                                    String resolvedAccountName,
                                                    BigDecimal amount,
                                                    String reference,
                                                    String narration) {
        Wallet senderWallet = walletService.getWalletByUserId(sender.getId());

        if (!isProvidusWallet(senderWallet)) {
            throw new IllegalStateException("Providus integration is enabled, but the sender does not have a Providus wallet.");
        }

        if (senderWallet.getProviderCustomerRef() == null || senderWallet.getProviderCustomerRef().isBlank()) {
            throw new IllegalStateException("Sender Providus customer reference is missing.");
        }

        return providusExpressGateway.initiateCustomerBankTransfer(
                senderWallet.getProviderCustomerRef(),
                externalAccount.getBankCode(),
                externalAccount.getAccountNumber(),
                resolvedAccountName,
                getSafeName(sender),
                amount,
                reference,
                narration
        );
    }

    // =========================================================================
    // 1. MOVE MONEY (INTERNAL) - FIXED Ã¢Å“â€¦
    // =========================================================================
    @Transactional
    public void moveMoney(Long sourceId, Long targetId, Double amount, String email, String withdrawalReason) {
        LocalDateTime now = fetchCurrentDateTimeFromDatabase();
        if (amount <= 0) throw new IllegalArgumentException("Amount must be positive");
        if (sourceId.equals(targetId)) throw new IllegalArgumentException("Source and target envelopes must be different");

        User user = userService.findByEmail(email);
        transferOnce.claimMove(user.getId(), new TransferOnceService.Intent(
                "ENVELOPE_TO_ENVELOPE", sourceId, BigDecimal.valueOf(amount), String.valueOf(targetId)));

        List<Envelope> lockedEnvelopes = envelopeRepository.findAllByIdInForUpdate(List.of(sourceId, targetId));
        Envelope source = lockedEnvelopes.stream()
                .filter(envelope -> envelope.getId().equals(sourceId))
                .findFirst()
                .orElseThrow(() -> new EntityNotFoundException("Source not found"));
        Envelope target = lockedEnvelopes.stream()
                .filter(envelope -> envelope.getId().equals(targetId))
                .findFirst()
                .orElseThrow(() -> new EntityNotFoundException("Target not found"));

        if (!source.getBudget().getUser().getId().equals(user.getId())
                || !target.getBudget().getUser().getId().equals(user.getId())) {
            throw new EntityNotFoundException("Envelope not found");
        }

        assertNoAutoTransferInProgress(sourceId);
        Budget sourceBudget = source.getBudget();

        if (!sourceBudget.getId().equals(target.getBudget().getId())) {
            throw new IllegalArgumentException("Envelopes must belong to the same budget");
        }
        if (sourceBudget.getStatus() != BudgetStatus.ACTIVE) {
            throw new IllegalArgumentException("Budget must be active");
        }

        validateTransferRules(source, sourceBudget, now);

        // Ã°Å¸â€ºâ€˜ FIX START: RE-FETCH LOGIC FOR MOVE MONEY
        getRemainingLimit(source, email); // Force DB Update
        // Ã°Å¸â€ºâ€˜ FIX END

        BigDecimal transferAmount = BigDecimal.valueOf(amount);
        if (transferAmount.compareTo(source.getRemainingAmount()) > 0) {
            throw new IllegalArgumentException("Insufficient spendable limit. Available: Ã¢â€šÂ¦" + source.getRemainingAmount());
        }
        if (transferAmount.compareTo(source.getTotalRemainingAmount()) > 0) {
            throw new IllegalArgumentException("Insufficient funds in vault.");
        }

        // Subtract Source
        BigDecimal newSourceTotal = source.getTotalRemainingAmount().subtract(transferAmount);
        BigDecimal newSourcePocket = source.getRemainingAmount().subtract(transferAmount);
        source.setTotalRemainingAmount(newSourceTotal);
        source.setRemainingAmount(newSourcePocket);

//        recalculateTargetEnvelopeLimit(source, sourceBudget);
        envelopeRepository.save(source);
        envelopeRepository.flush();

        // Add Target
        target.setTotalRemainingAmount(target.getTotalRemainingAmount().add(transferAmount));
        target.setRemainingAmount(target.getRemainingAmount().add(transferAmount));

        recalculateTargetEnvelopeLimit(target, sourceBudget);
        envelopeRepository.save(target);

        // Logs
        String description;
        String type = (String) source.getConditions().getOrDefault("type", "");

        if ("emergency".equalsIgnoreCase(type)) {
            if (withdrawalReason == null || withdrawalReason.trim().isEmpty()) {
                throw new IllegalArgumentException("Emergency withdrawals require a valid reason.");
            } else {
                description = String.format("EMERGENCY WITHDRAWAL: %s (To: %s)",
                        withdrawalReason, target.getName());
            }
        } else {
            description = String.format("From %s Ã¢â€ â€™ %s Ã¢â‚¬Â¢ Moved Ã¢â€šÂ¦%.2f",
                    source.getName(), target.getName(), transferAmount);
        }

        TransactionLog transactionLog = new TransactionLog(
                user.getId(), sourceBudget.getId(), sourceId, targetId, transferAmount,
                TransactionType.ENVELOPE_TO_ENVELOPE, description
        );
        transactionLog.setStatus(TransactionStatus.COMPLETED);
        transactionLog.setReference("ENV-MOV-" + sourceId + "-" + System.currentTimeMillis());
        transactionLog.setCreatedAt(now);
        transactionLogRepository.save(transactionLog);

        BigDecimal remainingLimit = newSourcePocket;
        String period = source.getConditions().getOrDefault("type", "period").toString().equals("daily") ? "today" : "this period";

//        notificationService.sendNotification(
//                user.getId().toString(),
//                String.format("Moved Ã¢â€šÂ¦%.2f. %s Remaining: Ã¢â€šÂ¦%.2f.", transferAmount, period, remainingLimit),
//                NotificationType.ENVELOPE_TRANSFER,
//                sourceBudget.getId(), sourceId, "VIEW_ENVELOPE", "/envelopes/" + sourceId
//        );
        // Ã¢Å“â€¦ ADD THIS NEW BLOCK
        Map<String, Object> params = Map.of(
                "amount", String.format("%,.2f", transferAmount),
                "period", source.getConditions().getOrDefault("type", "period").equals("daily") ? "today" : "this period",
                "remaining", String.format("%,.2f", newSourcePocket)
        );

        eventPublisher.publishEvent(new GenericNotificationEvent(
                this,
                user.getId().toString(),
                NotificationType.ENVELOPE_TRANSFER,
                params,
                sourceBudget.getId(),
                sourceId,
                "/envelopes/" + sourceId
        ));
    }

    // =========================================================================
    // 2. P2P TRANSFER - FIXED & CLEANED Ã¢Å“â€¦
    // =========================================================================
    /**
     * Envelope to another Wisemonie user. Bank-backed transfers run in three steps so
     * no database connection is held while the bank answers:
     *   1. short transaction: checks, hold the amount on the envelope, PENDING log;
     *   2. bank call, outside any transaction;
     *   3. short transaction: settle (COMPLETED) or release the hold (FAILED).
     * Internal-only transfers need no bank and finish in step 1.
     *
     * @return COMPLETED, or PROCESSING when the bank's answer was lost. The money then stays held until
     *         {@link ProcessingTransferRecoveryScheduler} has found out what happened.
     */
    public TransactionStatus transferToMonieWiseUser(P2PTransferRequest request, String senderEmail) {
        PendingEnvelopeP2P pending = envelopeTx().execute(status -> startEnvelopeP2P(request, senderEmail));
        if (pending == null) {
            return TransactionStatus.COMPLETED; // internal transfer, already complete
        }

        logger.info("[P2P-RUBIES] Initiating internal transfer ref={} from={} to={} amount={}",
                pending.reference(), pending.senderWalletRef(), pending.recipientWalletRef(), pending.amount());

        String providerReference;
        try {
            // Must resolve the Rubies gateway explicitly — resolveDefault() would pick
            // whichever PSP is currently active in system_config, which may not be Rubies.
            PaymentGateway gateway = paymentGatewayResolver.resolveByProviderName(RubiesGateway.PROVIDER_NAME);
            providerReference = gateway.initiateTransferWithContext(
                    pending.senderWalletRef(),
                    pending.debitAccountName(),
                    RUBIES_BANK_CODE,
                    RUBIES_BANK_NAME,
                    pending.recipientWalletRef(),
                    pending.creditAccountName(),
                    pending.amount(),
                    pending.reference(),
                    "Wisemonie P2P: " + pending.senderName() + " to " + pending.recipientName()
            );
        } catch (TransferOutcomeUnknownException unknown) {
            logger.error("[P2P-RUBIES] The bank's answer was lost, the money stays held: ref={} cause={}",
                    pending.reference(), unknown.getMessage());
            transferRecoveryScheduler.scheduleImmediateRecovery(pending.pendingLogRef(), null);
            return TransactionStatus.PROCESSING;
        } catch (RuntimeException ex) {
            envelopeTx().executeWithoutResult(status -> failEnvelopeP2P(pending, ex.getMessage()));
            // Sanitise Rubies float-related errors — don't expose internal float state to users.
            String rawCause = ex.getMessage() != null ? ex.getMessage().toLowerCase() : "";
            if (rawCause.contains("insufficient float")
                    || rawCause.contains("not enough float")
                    || (rawCause.contains("insufficient balance") && rawCause.contains("rubies"))) {
                throw new com.moniewise.moniewise_backend.exception.TransferNotSentException(
                        "Transfer temporarily unavailable. Please try again in a few minutes or contact support.");
            }
            throw ex;
        }

        logger.info("[P2P-RUBIES] Transfer accepted: ref={} sessionId={}", pending.reference(), providerReference);
        try {
            envelopeTx().executeWithoutResult(status -> completeEnvelopeP2P(pending, providerReference));
        } catch (RuntimeException ours) {
            // The bank has paid, so this is our problem and never a refund. The follow-up finishes it.
            logger.error("[P2P-RUBIES] Sent, but the result was not saved: ref={} sessionId={}",
                    pending.reference(), providerReference, ours);
            transferRecoveryScheduler.scheduleImmediateRecovery(pending.pendingLogRef(), null);
            return TransactionStatus.PROCESSING;
        }
        try { beneficiaryService.addBeneficiary(pending.senderId(), pending.recipientEmail(), pending.recipientName()); } catch (Exception e) {}
        return TransactionStatus.COMPLETED;
    }

    /** What steps 2 and 3 need from step 1. Plain values only, no database objects. */
    record PendingEnvelopeP2P(Long logId, Long senderId, Long recipientId, String recipientEmail, Long envelopeId,
                              Long budgetId, BigDecimal amount, String reference,
                              String senderWalletRef, String recipientWalletRef,
                              String debitAccountName, String creditAccountName,
                              String senderName, String recipientName,
                              String description, LocalDateTime createdAt) {
        static final String LOG_PREFIX = "P2P-RB-DB-";

        String pendingLogRef() { return LOG_PREFIX + reference; }
    }

    /**
     * The bank's answer came late: finish a transfer to a friend that was left open. The sender is told,
     * because they last saw "processing". Does nothing when it was finished in the meantime.
     */
    @Transactional
    public void settleLateEnvelopeP2P(Long logId, boolean paid, String providerReference, String reason) {
        TransactionLog debit = transactionLogRepository.findByIdForUpdate(logId).orElseThrow();
        if (debit.getStatus() != TransactionStatus.PENDING) {
            return;
        }
        PendingEnvelopeP2P p = new PendingEnvelopeP2P(
                debit.getId(), debit.getUserId(), debit.getCounterpartyUserId(), null, debit.getSourceEnvelopeId(),
                debit.getBudgetId(), debit.getAmount().abs(),
                debit.getReference().substring(PendingEnvelopeP2P.LOG_PREFIX.length()), null, null, null, null,
                walletService.resolveDisplayNameByUserId(debit.getUserId()),
                walletService.resolveDisplayNameByUserId(debit.getCounterpartyUserId()),
                debit.getDescription(), debit.getCreatedAt());
        if (paid) {
            completeEnvelopeP2P(p, providerReference); // tells the sender itself
            return;
        }
        String backIn = failEnvelopeP2P(p, reason);
        Map<String, Object> params = new HashMap<>();
        params.put("__message", String.format(
                "Your transfer of ₦%,.2f to %s didn't go through. The money is back in your %s.",
                p.amount(), p.recipientName(), backIn));
        eventPublisher.publishEvent(new GenericNotificationEvent(
                this, p.senderId().toString(), NotificationType.ENVELOPE_TRANSFER, params,
                p.budgetId(), p.envelopeId(), "/envelopes/" + p.envelopeId()));
    }

    /** Step 1. Returns null when no bank call is needed and the transfer is already complete. */
    PendingEnvelopeP2P startEnvelopeP2P(P2PTransferRequest request, String senderEmail) {
        BigDecimal amount = request.getAmount();
        if (amount.compareTo(BigDecimal.ZERO) <= 0) {
            throw new IllegalArgumentException("Amount must be positive");
        }

        User sender = userService.findByEmail(senderEmail);
        TransferOnceService.Claim claim = transferOnce.claim(sender.getId(), new TransferOnceService.Intent(
                "ENVELOPE_TO_FRIEND", request.getSourceEnvelopeId(), amount, request.getRecipientIdentity()));
        if (request.getTransactionPin() == null || request.getTransactionPin().isBlank()) {
            throw new IllegalArgumentException("Transaction PIN is required");
        }
        if (!userService.verifyTransactionPin(sender, request.getTransactionPin())) {
            throw new IllegalArgumentException("Invalid transaction PIN");
        }
        checkOutflow(sender.getId(), amount, com.moniewise.moniewise_backend.aml.OutflowGuard.Channel.BUDGET_TO_USER);

        User recipient = userService.findByEmailOrPhone(request.getRecipientIdentity())
                .orElseThrow(() -> new EntityNotFoundException("Recipient not found"));

        if (sender.getId().equals(recipient.getId())) {
            throw new IllegalArgumentException("You cannot transfer to yourself.");
        }

        Envelope sourceEnvelope = envelopeRepository.findByIdAndBudgetUserEmailForUpdate(request.getSourceEnvelopeId(), senderEmail)
                .orElseThrow(() -> new EntityNotFoundException("Envelope not found"));

        assertNoAutoTransferInProgress(sourceEnvelope.getId());

        LocalDateTime now = fetchCurrentDateTimeFromDatabase();
        validateTransferRules(sourceEnvelope, sourceEnvelope.getBudget(), now);

        if (sourceEnvelope.getMaturedAt() != null && sourceEnvelope.getMaturedAt().isAfter(now)) {
            throw new IllegalStateException("This envelope is locked until " + sourceEnvelope.getMaturedAt().toLocalDate());
        }

        getRemainingLimit(sourceEnvelope, senderEmail); // refresh the period limit

        if (amount.compareTo(sourceEnvelope.getRemainingAmount()) > 0) {
            String cleanLimit = String.format("%,.2f", sourceEnvelope.getRemainingAmount());
            throw new IllegalStateException("Transfer exceeds your spending limit. Available: ₦" + cleanLimit);
        }

        BigDecimal availableVaultBalance =
                safeAmount(sourceEnvelope.getTotalRemainingAmount())
                        .subtract(safeAmount(sourceEnvelope.getHeldAmount()));

        if (amount.compareTo(availableVaultBalance) > 0) {
            throw new IllegalStateException("Insufficient funds in vault.");
        }

        String senderName    = getSafeName(sender);
        String recipientName = getSafeName(recipient);

        String description = "Transfer to " + recipientName;
        String type = (String) sourceEnvelope.getConditions().getOrDefault("type", "");
        if ("emergency".equalsIgnoreCase(type) && request.getWithdrawalReason() != null) {
            description = "EMERGENCY: " + request.getWithdrawalReason();
        } else if (request.getNote() != null) {
            description = request.getNote();
        }

        if (shouldUseProviderBackedP2p(sender, recipient)) {
            // Rubies-to-Rubies: hold the amount (as envelope-to-bank transfers do) so a
            // second transfer cannot spend it while the bank answers.
            sourceEnvelope.setRemainingAmount(sourceEnvelope.getRemainingAmount().subtract(amount));
            sourceEnvelope.setHeldAmount(safeAmount(sourceEnvelope.getHeldAmount()).add(amount));
            envelopeRepository.save(sourceEnvelope);

            Wallet senderWallet    = walletService.getWalletByUserId(sender.getId());
            Wallet recipientWallet = walletService.getWalletByUserId(recipient.getId());
            // P2P-RB- prefix lets the webhook handler recognise it and skip the Withdrawal lookup.
            String reference = "P2P-RB-" + sender.getId() + "-" + System.currentTimeMillis();
            TransactionLog debit = transactionLogRepository.save(TransactionLog.builder()
                    .userId(sender.getId())
                    .budgetId(sourceEnvelope.getBudget().getId())
                    .sourceEnvelopeId(sourceEnvelope.getId())
                    .counterpartyUserId(recipient.getId())
                    .amount(amount.negate())
                    .fee(BigDecimal.ZERO)
                    .transactionType(TransactionType.ENVELOPE_TO_USER)
                    .status(TransactionStatus.PENDING)
                    .reference(PendingEnvelopeP2P.LOG_PREFIX + reference)
                    .providerName(RubiesGateway.PROVIDER_NAME)
                    .description(description)
                    .createdAt(now)
                    .build());
            transferOnce.link(claim, debit.getId());
            monnieCacheInvalidationService.evictUserIdentifierAfterCommit(senderEmail);
            return new PendingEnvelopeP2P(
                    debit.getId(), sender.getId(), recipient.getId(), recipient.getEmail(), sourceEnvelope.getId(),
                    sourceEnvelope.getBudget().getId(), amount, reference,
                    senderWallet.getProviderWalletRef(), recipientWallet.getProviderWalletRef(),
                    walletService.resolveDisplayName(sender), walletService.resolveDisplayName(recipient),
                    senderName, recipientName, description, now);
        }

        // ── Internal DB-only path: no bank call, finish in this transaction ──
        sourceEnvelope.setTotalRemainingAmount(sourceEnvelope.getTotalRemainingAmount().subtract(amount));
        sourceEnvelope.setRemainingAmount(sourceEnvelope.getRemainingAmount().subtract(amount));
        envelopeRepository.save(sourceEnvelope);
        walletService.fundWallet(recipient.getId(), amount, null, true);

        String baseRef = recipient.getId() + "-" + System.currentTimeMillis();
        TransactionLog sent = writeEnvelopeP2PLogs(sender.getId(), recipient.getId(), sourceEnvelope.getBudget().getId(),
                sourceEnvelope.getId(), amount, "P2P-DB-" + baseRef, "P2P-CR-" + baseRef,
                null, null, description, senderName, now, true);
        transferOnce.link(claim, sent.getId());
        publishEnvelopeP2PEvents(sender.getId(), recipient.getId(), sourceEnvelope, amount, senderName, recipientName, false);
        try { beneficiaryService.addBeneficiary(sender.getId(), recipient.getEmail(), recipientName); } catch (Exception e) {}
        return null;
    }

    /** Step 3, bank accepted: release the hold, take the money out, settle the logs. */
    void completeEnvelopeP2P(PendingEnvelopeP2P p, String providerReference) {
        TransactionLog debit = transactionLogRepository.findByIdForUpdate(p.logId())
                .orElseThrow(() -> new IllegalStateException("Pending transfer log missing: " + p.pendingLogRef()));
        if (debit.getStatus() != TransactionStatus.PENDING) {
            return; // already settled
        }
        Envelope envelope = envelopeRepository.findByIdForUpdate(p.envelopeId())
                .orElseThrow(() -> new EntityNotFoundException("Envelope not found"));
        // Never below zero: when the budget ended in the meantime, its envelopes are already empty.
        envelope.setHeldAmount(safeAmount(envelope.getHeldAmount()).subtract(p.amount()).max(BigDecimal.ZERO));
        envelope.setTotalRemainingAmount(
                safeAmount(envelope.getTotalRemainingAmount()).subtract(p.amount()).max(BigDecimal.ZERO));
        envelopeRepository.save(envelope);

        // Same references as before the split: the deposit webhook looks for
        // "P2P-RB-CR-{sessionId}" to know the recipient was already told.
        String baseRef = providerReference != null && !providerReference.isBlank()
                ? providerReference : p.reference();
        debit.setStatus(TransactionStatus.COMPLETED);
        debit.setReference("P2P-RB-DB-" + baseRef);
        debit.setProviderReference(providerReference);
        transactionLogRepository.save(debit);

        writeEnvelopeP2PLogs(p.senderId(), p.recipientId(), p.budgetId(), p.envelopeId(), p.amount(),
                null, "P2P-RB-CR-" + baseRef, RubiesGateway.PROVIDER_NAME, providerReference,
                p.description(), p.senderName(), p.createdAt(), false);
        // Rubies P2P recipient alerts are sent by the CR webhook after the balance is credited.
        publishEnvelopeP2PEvents(p.senderId(), p.recipientId(), envelope, p.amount(), p.senderName(), p.recipientName(), true);
        monnieCacheInvalidationService.evictUserIdentifierAfterCommit(envelope.getBudget().getUser().getEmail());
    }

    /**
     * Step 3, bank refused: release the hold and mark the log FAILED.
     *
     * @return where the money is now: "envelope" or "wallet"; null when it was already settled
     */
    String failEnvelopeP2P(PendingEnvelopeP2P p, String reason) {
        TransactionLog debit = transactionLogRepository.findByIdForUpdate(p.logId())
                .orElseThrow(() -> new IllegalStateException("Pending transfer log missing: " + p.pendingLogRef()));
        if (debit.getStatus() != TransactionStatus.PENDING) {
            return null; // already settled; never release twice
        }
        Envelope envelope = envelopeRepository.findByIdForUpdate(p.envelopeId())
                .orElseThrow(() -> new EntityNotFoundException("Envelope not found"));
        String backIn = HeldBudgetMoney.giveBack(envelope, p.amount(), p.senderId(), "transfer", walletService);
        envelopeRepository.save(envelope);
        debit.setStatus(TransactionStatus.FAILED);
        debit.setDescription(p.description() + " | Failed, returned to " + backIn);
        transactionLogRepository.save(debit);
        monnieCacheInvalidationService.evictUserIdentifierAfterCommit(envelope.getBudget().getUser().getEmail());
        logger.warn("[P2P-RUBIES] Not paid, ₦{} from envelope {} is back in the {}. reason={}",
                p.amount(), p.envelopeId(), backIn, reason);
        return backIn;
    }

    /** Returns the sender's row, or null when it was not asked for. */
    private TransactionLog writeEnvelopeP2PLogs(Long senderId, Long recipientId, Long budgetId, Long envelopeId,
                                                BigDecimal amount, String debitRef, String creditRef,
                                                String providerName, String providerReference,
                                                String description, String senderName, LocalDateTime now,
                                                boolean includeDebit) {
        TransactionLog debit = null;
        if (includeDebit) {
            debit = transactionLogRepository.save(TransactionLog.builder()
                    .userId(senderId)
                    .budgetId(budgetId)
                    .sourceEnvelopeId(envelopeId)
                    .counterpartyUserId(recipientId)
                    .amount(amount.negate())
                    .fee(BigDecimal.ZERO)
                    .transactionType(TransactionType.ENVELOPE_TO_USER)
                    .status(TransactionStatus.COMPLETED)
                    .reference(debitRef)
                    .providerName(providerName)
                    .providerReference(providerReference)
                    .description(description)
                    .createdAt(now)
                    .build());
        }
        transactionLogRepository.save(TransactionLog.builder()
                .userId(recipientId)
                .counterpartyUserId(senderId)
                .amount(amount)
                .fee(BigDecimal.ZERO)
                .transactionType(TransactionType.USER_TO_ENVELOPE)
                .status(TransactionStatus.COMPLETED)
                .reference(creditRef)
                .providerName(providerName)
                .providerReference(providerReference)
                .description("Received from " + senderName)
                .createdAt(now)
                .build());
        return debit;
    }

    private void publishEnvelopeP2PEvents(Long senderId, Long recipientId, Envelope envelope, BigDecimal amount,
                                          String senderName, String recipientName, boolean providerBacked) {
        Map<String, Object> senderParams = Map.of(
                "amount", String.format("%,.2f", amount),
                "recipient", recipientName,
                "period", "today",
                "remaining", String.format("%,.2f", envelope.getRemainingAmount())
        );
        eventPublisher.publishEvent(new GenericNotificationEvent(
                this,
                senderId.toString(),
                NotificationType.ENVELOPE_TRANSFER,
                senderParams,
                envelope.getBudget().getId(),
                envelope.getId(),
                "/envelopes/" + envelope.getId()
        ));

        // Activation journey off-switch: comment out this one invocation to
        // stop the first direct-spend completion push/email.
        activationJourneyNudgeService.nudgeAfterFirstDirectSpend(
                senderId,
                envelope.getBudget().getId(),
                envelope.getId());

        if (!providerBacked) {
            Map<String, Object> recipientParams = Map.of(
                    "amount", String.format("%,.2f", amount),
                    "senderName", senderName
            );
            eventPublisher.publishEvent(new GenericNotificationEvent(
                    this,
                    recipientId.toString(),
                    NotificationType.WALLET_DEPOSIT,
                    recipientParams,
                    null,
                    null,
                    "/dashboard"
            ));
        }
    }

    private org.springframework.transaction.support.TransactionTemplate envelopeTransactionTemplate;

    @org.springframework.beans.factory.annotation.Autowired
    void setTransactionManager(org.springframework.transaction.PlatformTransactionManager transactionManager) {
        this.envelopeTransactionTemplate = new org.springframework.transaction.support.TransactionTemplate(transactionManager);
    }

    private org.springframework.transaction.support.TransactionTemplate envelopeTx() {
        if (envelopeTransactionTemplate == null) {
            throw new IllegalStateException("Transaction manager not set");
        }
        return envelopeTransactionTemplate;
    }

    // =========================================================================
    // 3. GET REMAINING LIMIT - FIXED Ã¢Å“â€¦
    // =========================================================================
    @Transactional // may reset an ended budget's envelope
    public BigDecimal getRemainingLimit(Long envelopeId, String email) {
        Envelope envelope = envelopeRepository.findByIdAndBudget_UserEmail(envelopeId, email)
                .orElseThrow(() -> new EntityNotFoundException("Envelope not found or not accessible: " + envelopeId));
        return getRemainingLimit(envelope, email);
    }

    BigDecimal getRemainingLimit(Envelope envelope, String email) {
        LocalDateTime now = fetchCurrentDateTimeFromDatabase();
        Budget budget = envelope.getBudget();

        if (budget == null || budget.getStatus() != BudgetStatus.ACTIVE || budgetStartsInFuture(budget, now)) {
            BigDecimal previousRemaining = safeAmount(envelope.getRemainingAmount());
            if (previousRemaining.compareTo(BigDecimal.ZERO) != 0) {
                envelope.setRemainingAmount(BigDecimal.ZERO);
                envelopeRepository.save(envelope);
                monnieCacheInvalidationService.evictUserIdentifierAfterCommit(email);
            }
            return BigDecimal.ZERO;
        }

        Map<String, Object> conditions = envelope.getConditions();
        if (conditions == null) {
            return BigDecimal.ZERO;
        }

        // 1. Handling Emergency Envelopes (No Limit)
        String type = conditions.getOrDefault("type", "standard").toString();
        if ("emergency".equalsIgnoreCase(type)) {
            return envelope.getRemainingAmount();
        }

        if (!conditions.containsKey("limit")) {
            throw new IllegalArgumentException("Limit missing");
        }

        BigDecimal limit = new BigDecimal(conditions.get("limit").toString());
        LocalDateTime periodStart;

        // 2. Determine the Time Window
        boolean createdToday = envelope.getCreatedAt().toLocalDate().isEqual(now.toLocalDate());

        switch (type) {
            case "daily":
                if (conditions.containsKey("disbursementTime")) {
                    String timeStr = (String) conditions.get("disbursementTime");
                    try {
                        LocalTime startTime = LocalTime.parse(timeStr);
                        // Made today and not opened yet (made before the opening time):
                        // stays shut until the scheduled release, like any other day.
                        // Made today and opened at creation: stays open.
                        boolean openedToday = createdToday && envelope.getLastDisbursedAt() != null;
                        if (!openedToday && now.toLocalTime().isBefore(startTime)) {
                            return BigDecimal.ZERO;
                        }
                    } catch (DateTimeParseException e) {
                        logger.error("Invalid time format", e);
                    }
                }
                periodStart = now.toLocalDate().atStartOfDay();
                break;

            case "interval":
            case MonthsReleaseRules.TYPE:
                LocalTime intervalTime = IntervalReleaseRules.readTime(conditions);
                if (envelope.getLastDisbursedAt() == null) {
                    LocalDate intervalStart = budget.getStartDate() != null
                            ? budget.getStartDate()
                            : now.toLocalDate();
                    LocalDateTime firstRelease = intervalStart.atTime(intervalTime);
                    if (now.isBefore(firstRelease)) {
                        envelope.setRemainingAmount(BigDecimal.ZERO);
                        envelopeRepository.save(envelope);
                        return BigDecimal.ZERO;
                    }
                    periodStart = firstRelease;
                } else {
                    // Quiet days keep the open slice. Spending counts from the release that opened it.
                    periodStart = envelope.getLastDisbursedAt();
                }
                break;

            case "weekly":
                periodStart = now.toLocalDate().minusDays(now.getDayOfWeek().getValue() - 1).atStartOfDay();
                break;
            case "monthly":
                // Calendar-anchored: resets on the 1st of each month.
                periodStart = now.toLocalDate().withDayOfMonth(1).atStartOfDay();
                break;
            case "quarterly": {
                // Calendar-anchored: resets on Jan/Apr/Jul/Oct 1.
                int qStartMonth = ((now.getMonthValue() - 1) / 3) * 3 + 1;
                periodStart = LocalDate.of(now.getYear(), qStartMonth, 1).atStartOfDay();
                break;
            }
            case "biannual": {
                // Calendar-anchored: resets on Jan 1 and Jul 1.
                int hStartMonth = now.getMonthValue() <= 6 ? 1 : 7;
                periodStart = LocalDate.of(now.getYear(), hStartMonth, 1).atStartOfDay();
                break;
            }
            case "dynamic": {
                @SuppressWarnings("unchecked")
                List<String> rawDays = (List<String>) conditions.getOrDefault("days", List.of());
                String timeStr = (String) conditions.getOrDefault("disbursementTime", "08:00");
                LocalTime targetTime;
                try {
                    targetTime = LocalTime.parse(timeStr);
                } catch (DateTimeParseException e) {
                    throw new IllegalArgumentException("Invalid disbursementTime format");
                }
                // A release stays spendable until the next one, like weekly and
                // interval envelopes. This used to return zero on every day that
                // was not a release day, so money released on Sunday night could
                // not be spent from Monday.
                LocalDateTime dynamicStart = dynamicPeriodStart(now, rawDays, targetTime,
                        envelope.getLastDisbursedAt(), budget.getStartDate());
                if (dynamicStart == null) {
                    return BigDecimal.ZERO; // nothing released yet
                }
                periodStart = dynamicStart;
                break;
            }
            case "safe_lock":
            case "strict_lock":
            case "emergency":
            case "savings_sweep":
                periodStart = now.minusYears(1);
//                periodEnd = now.plusYears(1);
                return envelope.getRemainingAmount();
            default:
                throw new IllegalArgumentException("Unsupported envelope type: " + type);
        }

        // 3. THE FIX: DEFINE WHAT COUNTS AS SPENDING
        // We strictly define: "Money leaving the envelope".
        // We do NOT include refunds or deposits here.
        // NOTE: ENVELOPE_EXTERNAL_TRANSFER_FEE is intentionally excluded — fees are
        // now deducted from the wallet, NOT from the envelope.  Including the FEE
        // companion log here would cause getRemainingLimit to overstate spending by
        // the markup fee amount and write an incorrectly low remainingAmount back to
        // the DB every time this method is called.
        List<TransactionType> spendingTypes = List.of(
                TransactionType.ENVELOPE_TO_ENVELOPE, // Moving money out
                TransactionType.ENVELOPE_TO_EXTERNAL, // Sending to Bank
                TransactionType.ENVELOPE_TO_USER      // P2P Transfer
        );

        // 4. Ã°Å¸Å¡â‚¬ EXECUTE NUCLEAR QUERY (Now returns a POSITIVE total of spending)
        BigDecimal spentAmount = transactionLogRepository.calculateTotalSpent(
                envelope.getId(),
                periodStart,
                spendingTypes,
                List.of(
                        TransactionStatus.COMPLETED,
                        TransactionStatus.PROCESSING,
                        TransactionStatus.PENDING
                )
        );

        // Also account for VAS (airtime/data) purchases — stored in payeelord_vas_transactions,
        // not TransactionLog, so the query above misses them entirely.
        BigDecimal vasSpent = safeAmount(vasTransactionRepository.sumSettledSellingAmount(
                envelope.getId(), VasTransactionStatus.SUCCESSFUL, periodStart));

        BigDecimal remainingLimit = limit.subtract(spentAmount).subtract(vasSpent);

        remainingLimit = remainingLimit.compareTo(BigDecimal.ZERO) < 0 ? BigDecimal.ZERO : remainingLimit;

        // Ã¢Å“â€¦ VAULT CAP FIX
        BigDecimal totalRemaining = envelope.getTotalRemainingAmount() != null
                ? envelope.getTotalRemainingAmount()
                : BigDecimal.ZERO;

        BigDecimal heldAmount = envelope.getHeldAmount() != null
                ? envelope.getHeldAmount()
                : BigDecimal.ZERO;

//        BigDecimal availableVaultBalance = totalRemaining.subtract(heldAmount);
        BigDecimal availableVaultBalance =
                safeAmount(envelope.getTotalRemainingAmount()).subtract(safeAmount(envelope.getHeldAmount()));

        if (remainingLimit.compareTo(availableVaultBalance) > 0) {
            remainingLimit = availableVaultBalance;
        }

//        BigDecimal vaultBalance = envelope.getTotalRemainingAmount();
//        if (remainingLimit.compareTo(vaultBalance) > 0) {
//            remainingLimit = vaultBalance;
//        }



        BigDecimal previousRemaining = safeAmount(envelope.getRemainingAmount());
        envelope.setRemainingAmount(remainingLimit);
        envelopeRepository.save(envelope);
        if (previousRemaining.compareTo(remainingLimit) != 0) {
            monnieCacheInvalidationService.evictUserIdentifierAfterCommit(email);
        }

        return envelope.getRemainingAmount();
    }

    // -------------------------------------------------------------------------
    // VAS spend (airtime/data via Payeelord) — envelope-funded
    // -------------------------------------------------------------------------
    // Mirrors the envelope side of the external-transfer flow exactly: HOLD on
    // spend, SETTLE on provider success, RELEASE on provider failure. Unlike
    // external transfers there is no separate wallet fee — the whole selling
    // amount comes out of the envelope. Called as discrete @Transactional steps
    // by PayeelordVasService (which makes the slow Payeelord HTTP call between
    // hold and settle, deliberately outside any transaction).

    /**
     * Validates ownership + period limit + vault balance + envelope rules, then
     * HOLDS {@code amount} against the envelope (remaining −= amount, held += amount).
     * Throws a user-friendly {@link IllegalStateException} if the spend isn't allowed.
     */
    @Transactional
    public Envelope holdEnvelopeForVas(Long envelopeId, String email, BigDecimal amount) {
        Envelope source = envelopeRepository.findByIdAndBudgetUserEmailForUpdate(envelopeId, email)
                .orElseThrow(() -> new EntityNotFoundException("Envelope not found or not accessible: " + envelopeId));

        assertNoAutoTransferInProgress(source.getId());
        BigDecimal availableLimit = getRemainingLimit(source, email);

        validateTransferRules(source, source.getBudget(), fetchCurrentDateTimeFromDatabase());

        if (amount.compareTo(availableLimit) > 0) {
            throw new IllegalStateException(String.format(
                    "Insufficient envelope balance. Max spendable: ₦%,.2f.", availableLimit));
        }

        BigDecimal availableVault = safeAmount(source.getTotalRemainingAmount())
                .subtract(safeAmount(source.getHeldAmount()));
        if (amount.compareTo(availableVault) > 0) {
            throw new IllegalStateException(String.format(
                    "Insufficient funds. Max spendable: ₦%,.2f.", availableVault));
        }

        source.setRemainingAmount(safeAmount(source.getRemainingAmount()).subtract(amount));
        source.setHeldAmount(safeAmount(source.getHeldAmount()).add(amount));
        envelopeRepository.save(source);
        monnieCacheInvalidationService.evictUserIdentifierAfterCommit(email);
        return source;
    }

    /**
     * Finalises a successful VAS spend: releases the hold and reduces the vault
     * (held −= amount, totalRemaining −= amount), then propagates the spend to the
     * parent budget's remaining_amount. Mirrors ExternalTransferSettlementService.
     */
    @Transactional
    public void settleEnvelopeVas(Long envelopeId, BigDecimal amount) {
        Envelope source = envelopeRepository.findByIdForUpdate(envelopeId)
                .orElseThrow(() -> new EntityNotFoundException("Envelope not found: " + envelopeId));

        source.setHeldAmount(safeAmount(source.getHeldAmount()).subtract(amount).max(BigDecimal.ZERO));
        source.setTotalRemainingAmount(safeAmount(source.getTotalRemainingAmount()).subtract(amount).max(BigDecimal.ZERO));
        envelopeRepository.save(source);

        Budget budget = source.getBudget();
        if (budget != null) {
            budget.setRemainingAmount(safeAmount(budget.getRemainingAmount()).subtract(amount).max(BigDecimal.ZERO));
            budgetRepository.save(budget);
            String ownerEmail = budget.getUser().getEmail();
            if (ownerEmail != null) {
                monnieCacheInvalidationService.evictUserIdentifierAfterCommit(ownerEmail);
            }
        }
    }

    /**
     * Reverses a held VAS spend after a provider failure: restores the period
     * limit and releases the hold (remaining += amount, held −= amount). The vault
     * was never reduced (settle didn't run), so there is nothing else to undo.
     * When the budget has ended since, the money goes to the wallet instead.
     */
    @Transactional
    public void releaseEnvelopeVasHold(Long envelopeId, BigDecimal amount) {
        Envelope source = envelopeRepository.findByIdForUpdate(envelopeId)
                .orElseThrow(() -> new EntityNotFoundException("Envelope not found: " + envelopeId));

        HeldBudgetMoney.giveBack(source, amount, source.getBudget().getUser().getId(),
                "airtime or data purchase", walletService);
        envelopeRepository.save(source);
    }

    // -------------------------------------------------------------------------
    // HELPERS & OTHER METHODS
    // -------------------------------------------------------------------------

    private void validateTransferRules(Envelope source, Budget budget, LocalDateTime now) {
        if (budget == null || budget.getStatus() != BudgetStatus.ACTIVE) {
            throw new IllegalStateException("This budget is not active yet");
        }
        if (budgetStartsInFuture(budget, now)) {
            throw new IllegalStateException("This budget starts on " + budget.getStartDate());
        }

        Map<String, Object> conditions = source.getConditions();
        if (conditions == null || !conditions.containsKey("type")) return;

        String type = ((String) conditions.get("type")).toLowerCase();
        boolean createdToday = source.getCreatedAt().toLocalDate().isEqual(now.toLocalDate());

        switch (type) {
            case "dynamic": {
                // A release stays spendable until the next one; only block
                // before the first release of this budget.
                List<String> days = (List<String>) conditions.getOrDefault("days", List.of());
                String timeStr = (String) conditions.getOrDefault("disbursementTime", "00:00");
                LocalTime startTime;
                try {
                    startTime = LocalTime.parse(timeStr);
                } catch (DateTimeParseException e) {
                    throw new IllegalArgumentException("Invalid time format");
                }
                if (!createdToday && dynamicPeriodStart(now, days, startTime, source.getLastDisbursedAt(),
                        budget.getStartDate()) == null) {
                    throw new IllegalArgumentException("Dynamic funds are locked until the first release on " + days
                            + " at " + startTime);
                }
                break;
            }

            case "daily":
                if (conditions.containsKey("disbursementTime")) {
                    String dailyTimeStr = (String) conditions.get("disbursementTime");
                    LocalTime startTime = LocalTime.parse(dailyTimeStr);
                    boolean openedToday = createdToday && source.getLastDisbursedAt() != null;
                    if (!openedToday && now.toLocalTime().isBefore(startTime)) {
                        throw new IllegalArgumentException("Daily funds are locked until " + startTime);
                    }
                }
                break;

            case "interval":
            case MonthsReleaseRules.TYPE:
                if (source.getLastDisbursedAt() == null) {
                    LocalTime intervalTime = IntervalReleaseRules.readTime(conditions);
                    LocalDate intervalStart = budget.getStartDate() != null
                            ? budget.getStartDate()
                            : now.toLocalDate();
                    if (now.isBefore(intervalStart.atTime(intervalTime))) {
                        throw new IllegalArgumentException("These funds unlock at " + intervalTime);
                    }
                }
                break;

            case "strict_lock":
            case "safe_lock":
                if (source.getMaturedAt() != null && now.isBefore(source.getMaturedAt())) {
                    throw new IllegalStateException("This envelope is locked until " + source.getMaturedAt().toLocalDate());
                }
                else if (conditions.containsKey("lockStartDate") && conditions.containsKey("lockDurationDays")) {
                    LocalDate lockStart = LocalDate.parse((String) conditions.get("lockStartDate"));
                    int duration = Integer.parseInt(conditions.get("lockDurationDays").toString());
                    LocalDate unlockDate = lockStart.plusDays(duration);
                    if (now.toLocalDate().isBefore(unlockDate)) {
                        throw new IllegalStateException("This envelope is locked until " + unlockDate);
                    }
                }
                break;
            case "emergency":
                break;
        }
    }

    /**
     * Envelope to a bank account. No database connection is held while a bank answers:
     *   0. no transaction: account lookups, PIN, and the bank's account-name check;
     *   1. short transaction: limits, fees from the wallet, hold on the envelope, logs;
     *   2. the transfer request to the bank, outside any transaction;
     *   3. short transaction: PROCESSING (settled later by webhook/TSQ, as before), or
     *      on refusal undo exactly what step 1 took.
     * When the bank's answer is lost everything stays as step 1 left it, and the follow-up asks the
     * bank what happened.
     */
    public ExternalTransferResponse transferToExternal(
            Long sourceId,
            BudgetController.ExternalAccount externalAccount,
            Double amountDouble,
            String email,
            String withdrawalReason,
            String narration,
            String transactionPin
    ) {
        BigDecimal amount = BigDecimal.valueOf(amountDouble);
        if (amount.compareTo(BigDecimal.ZERO) <= 0) throw new IllegalArgumentException("Amount must be positive");

//        User user = userService.findByEmail(email);
//        Wallet linkedWallet = hydrateExternalAccountFromLinkedBank(externalAccount, user);

        User user = userService.findByEmail(email);
        TransferOnceService.Intent intent = new TransferOnceService.Intent("ENVELOPE_TO_BANK", sourceId, amount,
                externalAccount == null ? null : externalAccount.getBankCode() + "|" + externalAccount.getAccountNumber());
        transferOnce.refuseRepeat(user.getId(), intent);

        // ── Detect PSP once so every branching point below can use it ────────
        Wallet userWallet = walletService.getWalletByUserId(user.getId());

        if (userWallet == null || userWallet.getProviderWalletRef() == null) {
            throw new IllegalStateException("Rubies wallet is not properly configured for user");
        }

        logger.info("USER WALLET DEBUG: id={}, provider={}, ref={}",
                userWallet.getId(),
                userWallet.getProviderName(),
                userWallet.getProviderWalletRef());

        boolean isRubies = RubiesGateway.PROVIDER_NAME.equalsIgnoreCase(
                userWallet != null ? userWallet.getProviderName() : null);

        Wallet linkedWallet = null;
        Map<String, Object> secureWaveBankInfo = Map.of();

        if (!isRubies) {
            // Rubies uses OPay-style transfers: destination bank details come in the request,
            // not from a pre-linked settlement account. Skip settlement account loading.
            if (providusExpressGateway.isEnabled()) {
                linkedWallet = hydrateExternalAccountFromLinkedBank(externalAccount, user);
            } else {
                secureWaveBankInfo = walletService.getLinkedBankInfo(user.getId(), user.getEmail());

                if (secureWaveBankInfo == null || secureWaveBankInfo.isEmpty()) {
                    throw new IllegalStateException("No withdrawal bank account found. Please set your withdrawal bank first.");
                }
            }
        }

        // verify transaction pin
        if (!userService.verifyTransactionPin(user, transactionPin)) {
            throw new IllegalArgumentException("Invalid transaction PIN");
        }
        String resolvedName;
        String bankName;
        String bankCode;
        String accountNumber;

        if (isRubies) {
            // OPay-style: bankCode and accountNumber are supplied in every transfer request.
            if (isBlank(externalAccount.getBankCode())) {
                throw new IllegalArgumentException("Bank code is required for Rubies transfers");
            }
            if (isBlank(externalAccount.getAccountNumber())) {
                throw new IllegalArgumentException("Account number is required for Rubies transfers");
            }
            accountNumber = externalAccount.getAccountNumber().trim();
            bankCode      = externalAccount.getBankCode().trim();
            bankName      = isBlank(externalAccount.getBankName())
                            ? bankCode
                            : externalAccount.getBankName().trim();
            // Name-enquiry against the destination bank via the Rubies gateway
            resolvedName = walletService.resolveBankAccount(user.getId(), bankCode, accountNumber);
            if (isBlank(resolvedName)) {
                throw new IllegalArgumentException("Could not resolve account name — please verify the bank code and account number.");
            }

        } else if (providusExpressGateway.isEnabled()) {
            resolvedName = resolveExternalRecipientName(externalAccount, linkedWallet);
            bankName = externalAccount.getBankName();
            bankCode = externalAccount.getBankCode() != null ? externalAccount.getBankCode().trim() : null;
            accountNumber = externalAccount.getAccountNumber();

            if (resolvedName == null) {
                throw new IllegalArgumentException("Invalid Account Number");
            }

        } else {
            resolvedName = String.valueOf(
                    secureWaveBankInfo.getOrDefault("account_name", "Saved withdrawal account")
            );

            bankName = String.valueOf(
                    secureWaveBankInfo.getOrDefault("bank_name", "Saved bank")
            );

            accountNumber = String.valueOf(
                    secureWaveBankInfo.getOrDefault("account_number", "")
            );

            bankCode = null; // Not available for legacy SecureWave/Providus path

            if (resolvedName.isBlank() || accountNumber.isBlank()) {
                throw new IllegalStateException("Withdrawal bank info is incomplete. Please update your withdrawal bank.");
            }
        }

        PendingExternal p = envelopeTx().execute(status -> startExternal(
                intent, sourceId, email, user.getId(), amount, isRubies, userWallet.getProviderWalletRef(),
                withdrawalReason, resolvedName, bankName, bankCode, accountNumber));

        String providerRef;
        try {
            String providerNarration = narration != null && !narration.trim().isEmpty()
                    ? narration.trim()
                    : "Transfer from " + p.sourceName();

            if (isRubies) {
                // OPay-style: supply destination bank details inline with every Rubies transfer.
                // The envelope reference (EXT-UUID) is echoed back as paymentReference in the
                // DR webhook, which settleExternalTransferIfExists() picks up to settle the envelope.
                PaymentGateway rubiesGateway =
                        paymentGatewayResolver.resolveByProviderName(RubiesGateway.PROVIDER_NAME);
                providerRef = rubiesGateway.initiateTransferWithContext(
                        userWallet.getProviderWalletRef(),
                        walletService.resolveDisplayName(user),
                        externalAccount.getBankCode(),
                        bankName,
                        accountNumber,
                        resolvedName,
                        amount,
                        p.reference(),
                        providerNarration
                );
                // NOTE: the markup fee is transferred to the Moniewise Rubies revenue wallet
                // only after the SUCCESS webhook confirms delivery — handled in
                // ExternalTransferSettlementService.settleExternalTransfer().
            } else if (providusExpressGateway.isEnabled()) {
                providerRef = initiateProvidusExternalTransfer(
                        user, externalAccount, resolvedName, amount, p.reference(), providerNarration);
            } else {
                providerRef = paymentProvider.initiateWithdrawal(user.getEmail(), amount, providerNarration);
            }
        } catch (TransferOutcomeUnknownException unknown) {
            logger.error("[ExternalTransfer] The bank's answer was lost, the money stays held: ref={} cause={}",
                    p.reference(), unknown.getMessage());
            return stillOpen(p, resolvedName, bankName);
        } catch (Exception e) {
            logger.error("External transfer failed: {}", e.getMessage());
            envelopeTx().executeWithoutResult(status -> failExternal(p, e.getMessage()));
            // Sanitise provider-level float errors — don't expose internal float state to users.
            String rawCause = e.getMessage() != null ? e.getMessage().toLowerCase() : "";
            if (rawCause.contains("insufficient float")
                    || rawCause.contains("not enough float")
                    || (rawCause.contains("insufficient balance") && rawCause.contains("rubies"))) {
                throw new com.moniewise.moniewise_backend.exception.TransferNotSentException(
                        "Transfer temporarily unavailable. Please try again in a few minutes or contact support.");
            }
            if (e instanceof com.moniewise.moniewise_backend.exception.TransferNotSentException notSent) {
                throw notSent;
            }
            throw new RuntimeException("Transfer failed: " + e.getMessage());
        }

        try {
            envelopeTx().executeWithoutResult(status -> acceptExternal(p, providerRef, resolvedName));
        } catch (RuntimeException ours) {
            // The bank has it, so this is our problem and never a refund. The follow-up finishes it.
            logger.error("[ExternalTransfer] Sent, but the result was not saved: ref={} sessionId={}",
                    p.reference(), providerRef, ours);
            return stillOpen(p, resolvedName, bankName);
        }

        // Rubies does NOT send DR webhooks for outbound NIP transfers.
        // Fire an async TSQ poll (at 5s / 15s / 35s) once the PROCESSING state is saved,
        // so the transfer settles within seconds rather than waiting for the 3-min scheduler cycle.
        if (isRubies && !shouldAutoSettleExternalTransfer(p.providerName())) {
            transferRecoveryScheduler.scheduleImmediateRecovery(p.reference(), providerRef);
        }

        return new ExternalTransferResponse(
                p.reference(),
                providerRef,
                amount,
                resolvedName,
                bankName,
                TransactionStatus.PROCESSING
        );
    }

    /** The money may have left: it stays held, the customer sees "processing", and we go and find out. */
    private ExternalTransferResponse stillOpen(PendingExternal p, String resolvedName, String bankName) {
        transferRecoveryScheduler.scheduleImmediateRecovery(p.reference(), null);
        return new ExternalTransferResponse(
                p.reference(),
                null, // the bank's own reference is not known yet
                p.amount(),
                resolvedName,
                bankName,
                TransactionStatus.PROCESSING
        );
    }

    /** What steps 2 and 3 need from step 1. Plain values only, no database objects. */
    record PendingExternal(Long userId, Long sourceId, String sourceName, Long budgetId, String reference,
                           String providerName, BigDecimal amount, BigDecimal totalFee,
                           BigDecimal coveredFromReserve, String description, boolean hasFeeLog) {}

    /** Step 1: limits, fees, hold and PENDING logs, in one short transaction. */
    PendingExternal startExternal(TransferOnceService.Intent intent,
                                  Long sourceId, String email, Long userId, BigDecimal amount, boolean isRubies,
                                  String providerWalletRef, String withdrawalReason,
                                  String resolvedName, String bankName, String bankCode, String accountNumber) {
        TransferOnceService.Claim claim = transferOnce.claim(userId, intent);
        User user = userService.findByEmail(email);
        Wallet userWallet = walletService.getWalletByUserId(userId);
        checkOutflow(user.getId(), amount, com.moniewise.moniewise_backend.aml.OutflowGuard.Channel.BUDGET_TO_BANK);

        Envelope source = envelopeRepository.findByIdAndBudgetUserEmailForUpdate(sourceId, email)
                .orElseThrow(() -> new EntityNotFoundException("Envelope not found"));

        // Ã°Å¸â€ºâ€˜ ADDED RE-FETCH HERE TO BE SAFE Ã°Å¸â€ºâ€˜
        assertNoAutoTransferInProgress(source.getId());
        getRemainingLimit(source, email);

        LocalDateTime now = fetchCurrentDateTimeFromDatabase();
        validateTransferRules(source, source.getBudget(), now);

        String providerName = isRubies
                ? RubiesGateway.PROVIDER_NAME
                : (providusExpressGateway.isEnabled() ? ProvidusExpressGateway.PROVIDER_NAME : SecureWaveGateway.PROVIDER_NAME);

        // markupFee  = Moniewise revenue (flat fee for Rubies; flat fee for legacy).
        // bankCharge = NIBSS NIP fee charged by Rubies at BaaS level (₦10.75/₦26.88/₦53.75).
        //              This goes to Rubies / NIBSS — Moniewise does NOT collect it.
        // stampDuty  = ₦50 on transfers > ₦10K (charged by Rubies — NOT revenue).
        // totalDebit = amount + bankCharge + markupFee + stampDuty
        BigDecimal markupFee;
        BigDecimal bankCharge;
        BigDecimal stampDuty;
        BigDecimal totalDebit;
        if (isRubies) {
            if (userWallet.getProviderWalletRef() == null) {
                throw new IllegalStateException("Rubies wallet not configured");
            }
            // Rubies: markup-tier fee (waived for premium users) + NIP bank charge + stamp duty
            WithdrawalQuoteResponse rubiesQuote = walletService.quoteWithdrawal(amount, user.getId());
            markupFee  = rubiesQuote.getFee();
            bankCharge = rubiesQuote.getBankCharge();
            stampDuty  = rubiesQuote.getStampDuty();
            totalDebit = rubiesQuote.getTotalDebit();
        } else {
            TransferFeeQuote feeQuote = transferFeeService.quoteFee(
                    providerName,
                    TransferFeeTransferType.ENVELOPE_TO_EXTERNAL,
                    amount
            );
            markupFee  = feeQuote.getFee();
            bankCharge = BigDecimal.ZERO;   // legacy providers handle their fees differently
            stampDuty  = BigDecimal.ZERO;
            totalDebit = feeQuote.getTotalDebit();
        }
        // totalFee is what goes into error messages; markupFee is what goes on txn.setFee()
        final BigDecimal fee      = markupFee;  // alias kept for downstream uses (txn log, FEE log)
        final BigDecimal totalFee = bankCharge.add(markupFee).add(stampDuty);

        // Period-limit check — only the send amount counts against the envelope limit.
        // Fees come from the main wallet, not the envelope.
        BigDecimal periodRemaining = source.getRemainingAmount();
        if (amount.compareTo(periodRemaining) > 0) {
            throw new IllegalStateException(String.format(
                    "Insufficient envelope balance. Max sendable: ₦%,.2f.",
                    periodRemaining));
        }

        // Vault balance check — physical funds in the envelope minus what's already held.
        BigDecimal availableVaultBalance =
                safeAmount(source.getTotalRemainingAmount())
                        .subtract(safeAmount(source.getHeldAmount()));

        if (amount.compareTo(availableVaultBalance) > 0) {
            throw new IllegalStateException(String.format(
                    "Insufficient funds. Max sendable: ₦%,.2f.",
                    availableVaultBalance));
        }

        // Move fee reserve funds into wallet before the deduction so the user's
        // reserved fee cover helps pay transfer charges.
        String myReference = "EXT-" + java.util.UUID.randomUUID().toString();
        BigDecimal coveredFromReserve = BigDecimal.ZERO;
        try {
            coveredFromReserve = feeReserveService.coverFeesFromReserve(user.getId(), totalFee, myReference);
        } catch (Exception e) {
            logger.warn("[FeeReserve] Reserve fee cover failed for user {} — fees from wallet only", user.getId(), e);
        }
        // Wallet fee check — deduct fees (NIP + markup) from the main wallet now.
        // If the wallet can't cover them, this throws with a user-friendly message
        // before any envelope state is touched.
        walletService.deductTransferFee(user.getId(), totalFee, bankCharge, markupFee);

        String description;
        String type = (String) source.getConditions().getOrDefault("type", "");

        if ("emergency".equalsIgnoreCase(type)) {
            if (withdrawalReason == null || withdrawalReason.trim().isEmpty()) {
                throw new IllegalArgumentException("Emergency withdrawals require a valid reason.");
            } else {
                description = String.format("EMERGENCY WITHDRAWAL: %s", withdrawalReason != null ? withdrawalReason : "Unspecified");
            }
        } else {
//            description = "Transfer to " + resolvedName + " (" + externalAccount.getBankName() + ")";
            description = "Transfer to " + resolvedName + " (" + bankName + ")";

        }

//      source.setTotalRemainingAmount(source.getTotalRemainingAmount().subtract(amount));
//      source.setRemainingAmount(source.getRemainingAmount().subtract(amount));
//      envelopeRepository.save(source);

        // Only hold the send amount against the envelope — fees came from the wallet.
        source.setRemainingAmount(source.getRemainingAmount().subtract(amount));
        source.setHeldAmount(safeAmount(source.getHeldAmount()).add(amount));
        envelopeRepository.save(source);

        TransactionLog feeTxn = null;

        if (fee.compareTo(BigDecimal.ZERO) > 0) {
            feeTxn = TransactionLog.builder()
                    .userId(user.getId())
                    .budgetId(source.getBudget().getId())
                    .sourceEnvelopeId(sourceId)
                    .externalAccountId(null)
                    .externalBankName(bankName)
                    .externalBankCode(bankCode)
                    .externalAccountNumber(accountNumber)
                    .externalAccountName(resolvedName)
                    .amount(fee.negate())
                    .fee(BigDecimal.ZERO)
                    .transactionType(TransactionType.ENVELOPE_EXTERNAL_TRANSFER_FEE)
                    .status(TransactionStatus.PENDING)
                    .reference(myReference + "-FEE")
                    .providerName(providerName)
                    .description("External transfer fee for " + myReference)
                    .createdAt(LocalDateTime.now())
                    .build();

            transactionLogRepository.save(feeTxn);
        }

        TransactionLog txn = TransactionLog.builder()
                .userId(user.getId())
                .budgetId(source.getBudget().getId())
                .sourceEnvelopeId(sourceId)
                .externalAccountId(null)
                .externalBankName(bankName)
                .externalBankCode(bankCode)
                .externalAccountNumber(accountNumber)
                .externalAccountName(resolvedName)
                .amount(amount.negate())
                .fee(fee)
                .stampDuty(stampDuty)
                .transactionType(TransactionType.ENVELOPE_TO_EXTERNAL)
                .status(TransactionStatus.PENDING)
                .reference(myReference)
                .providerName(providerName)
                .description(description)
                .createdAt(LocalDateTime.now())
                .build();
        transferOnce.link(claim, transactionLogRepository.save(txn).getId());

        // Create the wallet-side fee debit log so users can see why their wallet
        // balance dropped.  This is placed before the provider call so that if the
        // provider fails the @Transactional rollback removes the log automatically.
        // Reference: WFT-{myReference}  |  Status: PROCESSING → COMPLETED / FAILED
        if (totalFee.compareTo(BigDecimal.ZERO) > 0) {
            walletService.logTransferFeeDebit(
                    user.getId(), totalFee, bankCharge, markupFee,
                    myReference, amount, resolvedName, bankName);
        }

        return new PendingExternal(user.getId(), sourceId, source.getName(), source.getBudget().getId(),
                myReference, providerName, amount, totalFee, coveredFromReserve, description, feeTxn != null);
    }

    /** Step 3, provider accepted: PROCESSING until the webhook/TSQ settles it (unchanged). */
    void acceptExternal(PendingExternal p, String providerRef, String resolvedName) {
        TransactionLog txn = transactionLogRepository.findByReferenceForUpdate(p.reference())
                .orElseThrow(() -> new IllegalStateException("Pending transfer log missing: " + p.reference()));
        if (txn.getStatus() != TransactionStatus.PENDING) {
            return; // the bank's final answer arrived before we saved this one
        }
        if (shouldAutoSettleExternalTransfer(p.providerName())) {
            finalizeExternalTransferAcceptedWithoutWebhook(
                    p.sourceId(),
                    txn.getReference(),
                    providerRef,
                    p.amount()   // fees already came from wallet; only envelope amount settles here
            );
            // SecureWave auto-settles immediately — mark the wallet fee log COMPLETED now.
            transactionLogRepository.findByReference("WFT-" + p.reference()).ifPresent(wftLog -> {
                wftLog.setStatus(TransactionStatus.COMPLETED);
                transactionLogRepository.save(wftLog);
            });
        } else {
            txn.setProviderReference(providerRef);
            txn.setStatus(TransactionStatus.PROCESSING);
            transactionLogRepository.save(txn);
        }

        if (p.hasFeeLog()) {
            // NOTE: do NOT set providerReference on the FEE companion log — two rows with the
            // same provider_reference break settleExternalTransferIfExists (see history).
            transactionLogRepository.findByReference(p.reference() + "-FEE").ifPresent(feeTxn -> {
                feeTxn.setStatus(TransactionStatus.PROCESSING);
                transactionLogRepository.save(feeTxn);
            });
        }

        Map<String, Object> params = Map.of(
                "amount", String.format("%,.2f", p.amount()),
                "recipient", resolvedName
        );
        eventPublisher.publishEvent(new GenericNotificationEvent(
                this,
                p.userId().toString(),
                NotificationType.EXTERNAL_TRANSFER,
                params,
                p.budgetId(),
                p.sourceId(),
                "/envelopes/" + p.sourceId()
        ));
    }

    /**
     * Step 3, provider refused: undo exactly what step 1 took (what the old single
     * transaction's rollback did) — release the hold, refund the wallet fee in full,
     * and mark the logs FAILED. No push: the app shows the error straight away.
     */
    void failExternal(PendingExternal p, String reason) {
        TransactionLog txn = transactionLogRepository.findByReferenceForUpdate(p.reference()).orElse(null);
        if (txn != null && txn.getStatus() != TransactionStatus.PENDING) {
            return; // already settled; never undo twice
        }
        Envelope source = envelopeRepository.findByIdForUpdate(p.sourceId())
                .orElseThrow(() -> new EntityNotFoundException("Envelope not found"));
        HeldBudgetMoney.giveBack(source, p.amount(), p.userId(), "bank transfer", walletService);
        envelopeRepository.save(source);

        walletService.refundTransferFee(p.userId(), p.totalFee());
        // The part of the fee the reserve paid goes back to the reserve, as the old rollback did.
        feeReserveService.returnCoveredFees(p.userId(), p.coveredFromReserve(), p.reference());

        if (txn != null) {
            txn.setStatus(TransactionStatus.FAILED);
            txn.setDescription(p.description() + " | Failed: " + reason);
            transactionLogRepository.save(txn);
        }
        transactionLogRepository.findByReference(p.reference() + "-FEE").ifPresent(feeTxn -> {
            feeTxn.setStatus(TransactionStatus.FAILED);
            feeTxn.setDescription("External transfer fee failed/reversed for " + p.reference());
            transactionLogRepository.save(feeTxn);
        });
        transactionLogRepository.findByReference("WFT-" + p.reference()).ifPresent(wft -> {
            wft.setStatus(TransactionStatus.FAILED);
            transactionLogRepository.save(wft);
        });
    }

    private Wallet hydrateExternalAccountFromLinkedBank(BudgetController.ExternalAccount externalAccount, User user) {
        if (externalAccount == null) {
            throw new IllegalArgumentException("External account details are required");
        }

        Wallet wallet = walletService.getWalletByUserId(user.getId());
        boolean hasRequestAccountNumber = !isBlank(externalAccount.getAccountNumber());
        boolean matchesLinkedAccount = hasRequestAccountNumber
                && !isBlank(wallet.getSettlementAccountNumber())
                && externalAccount.getAccountNumber().trim().equals(wallet.getSettlementAccountNumber().trim());

        if (!hasRequestAccountNumber && !isBlank(wallet.getSettlementAccountNumber())) {
            externalAccount.setAccountNumber(wallet.getSettlementAccountNumber());
            matchesLinkedAccount = true;
        }

        if (matchesLinkedAccount) {
            if (isBlank(externalAccount.getBankCode())) {
                externalAccount.setBankCode(wallet.getSettlementBankCode());
            }
            if (isBlank(externalAccount.getBankName())) {
                externalAccount.setBankName(wallet.getSettlementBankName());
            }
            if (isBlank(externalAccount.getRecipientName())) {
                externalAccount.setRecipientName(wallet.getSettlementAccountName());
            }
        }

        if (isBlank(externalAccount.getAccountNumber())) {
            throw new IllegalArgumentException("Account number is required");
        }
        if (isBlank(externalAccount.getBankCode())) {
            throw new IllegalArgumentException("Bank code is required. Please refresh your linked withdrawal account.");
        }

        return wallet;
    }

    private String resolveExternalRecipientName(BudgetController.ExternalAccount externalAccount, Wallet linkedWallet) {
        boolean matchesLinkedAccount = linkedWallet != null
                && !isBlank(linkedWallet.getSettlementAccountNumber())
                && !isBlank(externalAccount.getAccountNumber())
                && externalAccount.getAccountNumber().trim().equals(linkedWallet.getSettlementAccountNumber().trim());

        if (matchesLinkedAccount && !isBlank(linkedWallet.getSettlementAccountName())) {
            return linkedWallet.getSettlementAccountName().trim();
        }

        return providusExpressGateway.isEnabled()
                ? providusExpressGateway.resolveAccount(externalAccount.getBankCode(), externalAccount.getAccountNumber())
                : paymentProvider.resolveAccount(externalAccount.getBankCode(), externalAccount.getAccountNumber());
    }

    private boolean isBlank(String value) {
        return value == null || value.trim().isEmpty();
    }

    /**
     * Part of creating a budget, which works out every exact amount and takes the money from the wallet.
     * This method takes nothing, so nothing else may call it.
     */
    Envelope createEnvelopeEntity(EnvelopeRequest request, Budget budget, String email,
                                  boolean isSilent, boolean deferScheduling) {
        BigDecimal amount = request.getExactAmount();

        long budgetDurationDays = (budget.getStartDate() != null && budget.getEndDate() != null)
                ? java.time.temporal.ChronoUnit.DAYS.between(budget.getStartDate(), budget.getEndDate()) + 1
                : (budget.getDurationDays() != null ? budget.getDurationDays() : 30L);
        if (budgetDurationDays <= 0) budgetDurationDays = 1;

        validateEnvelopeConditions(request, amount, (int) budgetDurationDays,
                budget.getStartDate(), budget.getEndDate());

        Map<String, Object> conditions = request.getConditions();
        if (conditions != null) {
            conditions.remove("releasePlanChange");
            if ("interval".equalsIgnoreCase(String.valueOf(conditions.getOrDefault("type", "")))) {
                // A new envelope always counts from the budget start. The anchor
                // is written only when someone later edits the gap.
                conditions.remove("intervalAnchorDate");
            }
            if (MonthsReleaseRules.TYPE.equalsIgnoreCase(String.valueOf(conditions.getOrDefault("type", "")))) {
                // Openings always count from the budget start.
                conditions.remove(MonthsReleaseRules.ANCHOR_KEY);
            }
        }
        String type = "standard";
        if (conditions != null && conditions.containsKey("type")) {
            type = (String) conditions.get("type");
            switch (type) {
                case "daily":
                    conditions.putIfAbsent("gracePeriodMinutes", 30);
                    break;
                case "weekly":
                    conditions.putIfAbsent("gracePeriodMinutes", 30);
                    break;
                case "dynamic":
                    conditions.putIfAbsent("gracePeriodMinutes", 30);
                    break;
                case "interval":
                case MonthsReleaseRules.TYPE:
                    conditions.putIfAbsent("gracePeriodMinutes", 30);
                    break;
                case "safe_lock":
                case "strict_lock":
                    conditions.putIfAbsent("gracePeriodMinutes", 1440);
                    break;
                case "emergency":
                    conditions.put("limit", amount);
                    conditions.putIfAbsent("gracePeriodMinutes", 0);
                    break;
            }
        }

        LocalDateTime now = fetchCurrentDateTimeFromDatabase();
        if (budgetStartsInFuture(budget, now)
                && ("safe_lock".equalsIgnoreCase(type) || "strict_lock".equalsIgnoreCase(type))
                && budget.getStartDate() != null) {
            conditions.put("lockStartDate", budget.getStartDate().toString());
        }

        Envelope envelope = new Envelope(budget, request.getName(), amount, conditions);
        envelope.setCreatedAt(now);
        envelope.setInitialAmount(amount);
        envelope.setTotalRemainingAmount(amount);
        envelope.setHeldAmount(BigDecimal.ZERO);
        envelopeRepository.save(envelope);

        recalculateTargetEnvelopeLimit(envelope, budget);

        LocalDateTime firstDisbursement = budgetLifeCycleManager.calculateNextDisbursementTime(envelope);
        envelope.setNextDisbursementAt(firstDisbursement);
        envelope.setHasMatured(false);

        String typez = (String) conditions.getOrDefault("type", "");
        if (budgetStartsInFuture(budget, now)) {
            envelope.setRemainingAmount(BigDecimal.ZERO);
        } else if ("emergency".equalsIgnoreCase(typez)) {
            envelope.setRemainingAmount(amount);
        } else if ("daily".equalsIgnoreCase(typez) || "weekly".equalsIgnoreCase(typez)
                || "dynamic".equalsIgnoreCase(typez) || "interval".equalsIgnoreCase(typez)
                || MonthsReleaseRules.TYPE.equalsIgnoreCase(typez)) {
            boolean firstDisbursementIsToday = firstDisbursement != null
                    && firstDisbursement.toLocalDate().isEqual(now.toLocalDate());
            if (firstDisbursementIsToday) {
                envelope.setRemainingAmount(BigDecimal.ZERO);
            } else {
                BigDecimal startingPocket = getPeriodLimit(envelope.getConditions());
                startingPocket = startingPocket.min(envelope.getTotalRemainingAmount());
                envelope.setRemainingAmount(startingPocket);
                envelope.setLastDisbursedAt(now);
            }
        } else {
            BigDecimal startingPocket = getPeriodLimit(envelope.getConditions());
            startingPocket = startingPocket.min(envelope.getTotalRemainingAmount());
            envelope.setRemainingAmount(startingPocket);
        }

        if (deferScheduling) {
            envelopeRepository.save(envelope);
        } else {
            budgetLifeCycleManager.scheduleDynamicTasks(envelope);
        }

        if (!isSilent) {
            Map<String, Object> params = Map.of(
                    "amount", String.format("%,.2f", amount),
                    "envelopeName", envelope.getName()
            );
            eventPublisher.publishEvent(new GenericNotificationEvent(
                    this, budget.getUser().getId().toString(), NotificationType.ENVELOPE_CREATED,
                    params, budget.getId(), envelope.getId(), "/envelopes/" + envelope.getId()
            ));
        }
        return envelope;
    }

    @Transactional
    public EnvelopeResponse getEnvelopeById(Long envelopeId, String email) {
        // This forces the backend to recalculate the current spendable pocket
        // before the frontend receives the response.
        getRemainingLimit(envelopeId, email);

        Envelope envelope = envelopeRepository.findByIdAndBudget_UserEmail(envelopeId, email)
                .orElseThrow(() -> new EntityNotFoundException("Envelope not found or not accessible"));
        return toResponse(envelope);
    }

    @Transactional
    public EnvelopeResponse updateEnvelopeConditions(Long envelopeId, EnvelopeRequest request, String email) {
        Envelope envelope = envelopeRepository.findByIdAndBudget_UserEmail(envelopeId, email)
                .orElseThrow(() -> new EntityNotFoundException("Envelope not found or not accessible"));
        Budget b = envelope.getBudget();
        // +1: see createEnvelopeEntity() above - matches the frontend's inclusive
        // day count instead of ChronoUnit.DAYS.between()'s exclusive one.
        long updDuration = (b.getStartDate() != null && b.getEndDate() != null)
                ? java.time.temporal.ChronoUnit.DAYS.between(b.getStartDate(), b.getEndDate()) + 1
                : (b.getDurationDays() != null ? b.getDurationDays() : 30L);
        if (updDuration <= 0) updDuration = 1;

        Map<String, Object> storedConditions = envelope.getConditions();
        String storedType = storedConditions == null
                ? ""
                : String.valueOf(storedConditions.getOrDefault("type", ""));
        Map<String, Object> incoming = request.getConditions();
        String updatedType = incoming == null ? "" : String.valueOf(incoming.getOrDefault("type", ""));
        boolean leavingInterval = "interval".equalsIgnoreCase(storedType)
                && !"interval".equalsIgnoreCase(updatedType);
        if (leavingInterval && !releasePlanChangeRequested(request)) {
            throw new IllegalArgumentException(
                    "This envelope releases every few days. Update Wisemonie to change that release plan.");
        }

        validateEnvelopeConditions(request, envelope.getAmount(), (int) updDuration,
                b.getStartDate(), b.getEndDate());
        if (MonthsReleaseRules.TYPE.equalsIgnoreCase(updatedType) && b.getEndDate() != null
                && b.getStartDate() != null) {
            int everyMonths = MonthsReleaseRules.readEveryMonths(incoming);
            LocalDate today = fetchCurrentDateTimeFromDatabase().toLocalDate();
            LocalDate from = b.getStartDate().isAfter(today) ? b.getStartDate() : today;
            if (MonthsReleaseRules.releaseCountOnGrid(b.getStartDate(), from, b.getEndDate(), everyMonths) < 1) {
                throw new IllegalArgumentException("No opening day is left in this plan for that choice.");
            }
        }

        Map<String, Object> nextConditions = new HashMap<>();
        if (incoming != null) {
            nextConditions.putAll(incoming);
        }
        nextConditions.remove("releasePlanChange");
        if ("interval".equalsIgnoreCase(updatedType)) {
            int previousGap = IntervalReleaseRules.readIntervalDays(storedConditions);
            int nextGap = IntervalReleaseRules.readIntervalDays(nextConditions);
            if (previousGap != nextGap) {
                LocalDate anchor = envelope.getLastDisbursedAt() != null
                        ? envelope.getLastDisbursedAt().toLocalDate()
                        : b.getStartDate();
                if (anchor != null) {
                    nextConditions.put("intervalAnchorDate", anchor.toString());
                }
            } else {
                LocalDate previousAnchor = IntervalReleaseRules.readAnchorDate(storedConditions);
                if (previousAnchor != null) {
                    nextConditions.put("intervalAnchorDate", previousAnchor.toString());
                } else {
                    nextConditions.remove("intervalAnchorDate");
                }
            }
        }
        BigDecimal previousPocket = envelope.getRemainingAmount() == null
                ? BigDecimal.ZERO
                : envelope.getRemainingAmount();
        envelope.setConditions(nextConditions);
        if ("interval".equalsIgnoreCase(updatedType)) {
            recalculateTargetEnvelopeLimit(envelope, b);
            keepOpenIntervalPocket(envelope, b, previousPocket);
        } else if (MonthsReleaseRules.TYPE.equalsIgnoreCase(updatedType)) {
            nextConditions.remove(MonthsReleaseRules.ANCHOR_KEY);
            recalculateTargetEnvelopeLimit(envelope, b);
            keepOpenMonthsPocket(envelope, b, previousPocket);
        } else {
            envelope.setRemainingAmount(getPeriodLimit(envelope.getConditions()));
        }
        envelopeRepository.save(envelope);
        if (("interval".equalsIgnoreCase(storedType) || "interval".equalsIgnoreCase(updatedType)
                || MonthsReleaseRules.TYPE.equalsIgnoreCase(storedType)
                || MonthsReleaseRules.TYPE.equalsIgnoreCase(updatedType))
                && b.getStatus() == BudgetStatus.ACTIVE) {
            budgetLifeCycleManager.scheduleDynamicTasks(envelope);
        }

        // Ã¢Å“â€¦ ADD NEW EVENT
        Map<String, Object> params = Map.of(
                "envelopeName", envelope.getName(),
                "budgetName", envelope.getBudget().getName()
        );

        eventPublisher.publishEvent(new GenericNotificationEvent(
                this,
                envelope.getBudget().getUser().getId().toString(),
                NotificationType.ENVELOPE_UPDATED,
                params,
                envelope.getBudget().getId(),
                envelope.getId(),
                "/envelopes/" + envelope.getId()
        ));
        return toResponse(envelope);
    }

    @Transactional
    public void claimDisbursement(Long pendingDisbursementId, String email) {
        LocalDateTime now = fetchCurrentDateTimeFromDatabase();
        PendingDisbursement pd = pendingDisbursementRepository.findById(pendingDisbursementId)
                .orElseThrow(() -> new IllegalArgumentException("Not found"));

        if (!pd.getStatus().equals(Status.PENDING) || now.isAfter(pd.getExpiresAt())) {
            throw new IllegalStateException("Disbursement expired");
        }

        Envelope envelope = envelopeRepository.findByIdAndBudgetUserEmailForUpdate(pd.getEnvelopeId(), email)
                .orElseThrow(() -> new SecurityException("Envelope not found or not accessible"));

        envelope.setRemainingAmount(envelope.getRemainingAmount().add(pd.getAmount()));
        envelopeRepository.save(envelope);

        pd.setStatus(Status.CLAIMED);
        pd.setProcessedAt(now);
        pendingDisbursementRepository.save(pd);

        // Ã¢Å“â€¦ ADD NEW EVENT
        Map<String, Object> params = Map.of(
                "amount", String.format("%,.2f", pd.getAmount()),
                "envelopeName", envelope.getName()
        );

        eventPublisher.publishEvent(new GenericNotificationEvent(
                this,
                envelope.getBudget().getUser().getId().toString(),
                NotificationType.DISBURSEMENT_SUCCESS,
                params,
                envelope.getBudget().getId(),
                envelope.getId(),
                "/envelopes/" + envelope.getId()
        ));
    }

    public void deleteEnvelope(Long envelopeId, String email) {
        Envelope envelope = envelopeRepository.findByIdAndBudget_UserEmail(envelopeId, email)
                .orElseThrow(() -> new EntityNotFoundException("Envelope not found or not accessible"));
        if (envelope.getBudget().getStatus() == BudgetStatus.ACTIVE
                || envelope.getBudget().getStatus() == BudgetStatus.SCHEDULED) {
            throw new IllegalStateException("Cannot delete envelope from a funded budget");
        }
        envelopeRepository.delete(envelope);

//        notificationService.sendNotification(
//                envelope.getBudget().getUser().getId().toString(),
//                String.format("Deleted envelope '%s' from budget '%s'.",
//                        envelope.getName(), envelope.getBudget().getName()),
//                NotificationType.ENVELOPE_DELETED
//        );
        // Ã¢Å“â€¦ ADD NEW EVENT
        Map<String, Object> params = Map.of(
                "envelopeName", envelope.getName(),
                "budgetName", envelope.getBudget().getName()
        );

        eventPublisher.publishEvent(new GenericNotificationEvent(
                this,
                envelope.getBudget().getUser().getId().toString(),
                NotificationType.ENVELOPE_DELETED,
                params,
                envelope.getBudget().getId(),
                null, // Envelope is deleted, no ID to link
                "/budgets/" + envelope.getBudget().getId()
        ));
    }

//    private EnvelopeResponse toResponse(Envelope envelope) {
//        // Optimization: Use the entity's stored value for speed.
//        // We only recalculate during specific events (transfers, scheduler).
//        BigDecimal visibleBalance = getSpendableBalance(envelope);
//
//        return new EnvelopeResponse(
//                envelope.getId(),
//                envelope.getBudget().getId(),
//                envelope.getName(),
//                envelope.getAmount(),
//                visibleBalance,
//                envelope.getAmount(),
//                envelope.getTotalRemainingAmount(),
//                visibleBalance, // Use visible balance for "current pocket"
//                getPeriodLimit(envelope.getConditions()), // Helper calculation (fast, no DB)
//
//                // Ã°Å¸â€ºâ€˜ Optimization: Avoid calling external service inside loop if possible.
//                // If you MUST calculate usage, do it using entity data:
//                // Usage = Limit - Pocket (if positive)
//                getPeriodLimit(envelope.getConditions()).subtract(envelope.getRemainingAmount()).max(BigDecimal.ZERO),
//
//                envelope.getConditions(),
//                envelope.getCreatedAt(),
//                envelope.getLastDisbursedAt(),
//                envelope.getNextDisbursementAt()
//        );
//    }

    private EnvelopeResponse toResponse(Envelope envelope) {
        BigDecimal periodLimit = getPeriodLimit(envelope.getConditions());
        BigDecimal periodRemaining = getSpendableBalance(envelope);

        BigDecimal usedThisPeriod = periodLimit
                .subtract(periodRemaining)
                .max(BigDecimal.ZERO);

        return new EnvelopeResponse(
                envelope.getId(),
                envelope.getBudget().getId(),
                envelope.getName(),

                envelope.getAmount(),
                periodRemaining,

                envelope.getInitialAmount(),
                envelope.getTotalRemainingAmount(),
                periodRemaining,
                periodLimit,
                usedThisPeriod,

                envelope.getHeldAmount() != null ? envelope.getHeldAmount() : BigDecimal.ZERO,

                Boolean.TRUE.equals(envelope.getIsAutomated()),

                envelope.getConditions(),
                envelope.getCreatedAt(),
                envelope.getLastDisbursedAt(),
                envelope.getNextDisbursementAt()
        );
    }

    /**
     * Envelopes for the dashboard "quick spend" row, sorted spendable-first.
     *
     * <p>Spendable-now envelopes ({@code periodRemaining > 0} — the disbursement window is open and
     * the pocket still has money, see {@link #getSpendableBalance}) come first, ordered by balance
     * desc. The remaining (locked) envelopes follow, ordered by soonest {@code nextDisbursementAt}
     * so the client can show an "unlocks in…" hint. Capped at {@code limit}. Reuses
     * {@link #toResponse} so the shape matches the regular envelope endpoints.
     */
    @Transactional(readOnly = true)
    public List<EnvelopeResponse> getDashboardEnvelopes(Long budgetId, int limit) {
        return envelopeRepository.findByBudgetId(budgetId).stream()
                .map(this::toResponse)
                .sorted((a, b) -> {
                    boolean aSpendable = isSpendableNow(a);
                    boolean bSpendable = isSpendableNow(b);
                    if (aSpendable != bSpendable) return aSpendable ? -1 : 1;
                    if (aSpendable) {
                        // both spendable now → highest balance first
                        return nz(b.getPeriodRemaining()).compareTo(nz(a.getPeriodRemaining()));
                    }
                    // both locked → soonest to unlock first (nulls last)
                    LocalDateTime an = a.getNextDisbursementAt();
                    LocalDateTime bn = b.getNextDisbursementAt();
                    if (an == null && bn == null) return 0;
                    if (an == null) return 1;
                    if (bn == null) return -1;
                    return an.compareTo(bn);
                })
                .limit(Math.max(0, limit))
                .collect(Collectors.toList());
    }

    private boolean isSpendableNow(EnvelopeResponse e) {
        return e.getPeriodRemaining() != null
                && e.getPeriodRemaining().compareTo(BigDecimal.ZERO) > 0;
    }

    private static BigDecimal nz(BigDecimal v) {
        return v == null ? BigDecimal.ZERO : v;
    }

    /**
     * When the current spending window of a "dynamic" envelope began: the latest
     * of its last actual release and the most recent scheduled release (a chosen
     * weekday at the release time) since the budget started. Null when nothing
     * has been released yet.
     */
    static LocalDateTime dynamicPeriodStart(LocalDateTime now, List<String> days, LocalTime releaseTime,
                                            LocalDateTime lastDisbursedAt, LocalDate budgetStart) {
        java.util.Set<String> allowed = new java.util.HashSet<>();
        if (days != null) {
            for (String d : days) {
                if (d != null) {
                    allowed.add(d.trim().toUpperCase(java.util.Locale.ROOT));
                }
            }
        }
        LocalDateTime scheduled = null;
        for (int back = 0; back <= 7 && !allowed.isEmpty(); back++) {
            LocalDate day = now.toLocalDate().minusDays(back);
            LocalDateTime release = day.atTime(releaseTime);
            if (allowed.contains(day.getDayOfWeek().name()) && !release.isAfter(now)) {
                scheduled = release;
                break;
            }
        }
        if (scheduled != null && budgetStart != null && scheduled.toLocalDate().isBefore(budgetStart)) {
            scheduled = null; // that release belongs to before this budget began
        }
        LocalDateTime actual = lastDisbursedAt != null && !lastDisbursedAt.isAfter(now) ? lastDisbursedAt : null;
        if (scheduled == null) {
            return actual;
        }
        if (actual == null) {
            return scheduled;
        }
        return actual.isAfter(scheduled) ? actual : scheduled;
    }

    private boolean budgetStartsInFuture(Budget budget, LocalDateTime now) {
        return budget != null
                && budget.getStartDate() != null
                && now.toLocalDate().isBefore(budget.getStartDate());
    }

    /**
     * The Withdraw screen: every envelope in the user's active budgets with
     * what can go to a bank right now, worked out by the same checks a
     * transfer makes (release rules, then the period limit). One call, so the
     * screen never waits on one request per envelope.
     */
    @Transactional
    public WithdrawableEnvelopesResponse getWithdrawableEnvelopes(String email) {
        User user = userService.findByEmail(email);
        LocalDateTime now = fetchCurrentDateTimeFromDatabase();
        List<WithdrawableEnvelopesResponse.Item> items = new ArrayList<>();
        WithdrawableEnvelopesResponse.Upcoming upcoming = null;

        List<Budget> budgets = new ArrayList<>(budgetRepository.findByUserIdWithEnvelopes(user.getId()));
        budgets.sort(Comparator.comparing(Budget::getStartDate,
                Comparator.nullsLast(Comparator.naturalOrder())));
        for (Budget budget : budgets) {
            boolean active = budget.getStatus() == BudgetStatus.ACTIVE && !budgetStartsInFuture(budget, now);
            boolean waiting = budget.getStatus() == BudgetStatus.SCHEDULED
                    || (budget.getStatus() == BudgetStatus.ACTIVE && budgetStartsInFuture(budget, now));
            if (waiting && upcoming == null) {
                upcoming = new WithdrawableEnvelopesResponse.Upcoming(
                        budget.getId(), budget.getName(), budget.getStartDate());
            }
            if (!active || budget.getEnvelopes() == null) {
                continue;
            }
            for (Envelope envelope : budget.getEnvelopes()) {
                items.add(withdrawableItem(envelope, budget, email, now));
            }
        }
        // Money you can take now first, biggest first; then what opens soonest.
        items.sort(Comparator
                .comparing((WithdrawableEnvelopesResponse.Item i) -> i.available().signum() > 0 && !i.autoTransfer())
                .reversed()
                .thenComparing(WithdrawableEnvelopesResponse.Item::available, Comparator.reverseOrder())
                .thenComparing(WithdrawableEnvelopesResponse.Item::opensAt,
                        Comparator.nullsLast(Comparator.naturalOrder())));
        return new WithdrawableEnvelopesResponse(items, upcoming);
    }

    private WithdrawableEnvelopesResponse.Item withdrawableItem(
            Envelope envelope, Budget budget, String email, LocalDateTime now) {
        Map<String, Object> conditions = envelope.getConditions();
        String type = conditions == null ? "" : String.valueOf(conditions.getOrDefault("type", ""));
        BigDecimal available;
        try {
            validateTransferRules(envelope, budget, now);
            available = safeAmount(getRemainingLimit(envelope, email));
        } catch (RuntimeException locked) {
            available = BigDecimal.ZERO;
        }
        if (available.compareTo(BigDecimal.ONE) < 0) {
            available = BigDecimal.ZERO;
        }
        LocalDateTime opensAt = null;
        if (available.signum() == 0) {
            opensAt = unlockTime(envelope, conditions, type);
            if (opensAt != null && !opensAt.isAfter(now)) {
                opensAt = null;
            }
        }
        return new WithdrawableEnvelopesResponse.Item(
                envelope.getId(),
                envelope.getName(),
                type,
                budget.getId(),
                budget.getName(),
                budget.getStartDate(),
                budget.getEndDate(),
                available,
                safeAmount(envelope.getTotalRemainingAmount()),
                opensAt,
                Boolean.TRUE.equals(envelope.getIsAutomated()));
    }

    /** When a locked envelope opens: the end of a savings lock, or the next release. */
    private LocalDateTime unlockTime(Envelope envelope, Map<String, Object> conditions, String type) {
        if ("strict_lock".equalsIgnoreCase(type) || "safe_lock".equalsIgnoreCase(type)) {
            if (envelope.getMaturedAt() != null) {
                return envelope.getMaturedAt();
            }
            try {
                if (conditions != null && conditions.containsKey("lockStartDate")
                        && conditions.containsKey("lockDurationDays")) {
                    return LocalDate.parse(String.valueOf(conditions.get("lockStartDate")))
                            .plusDays(Integer.parseInt(String.valueOf(conditions.get("lockDurationDays"))))
                            .atStartOfDay();
                }
            } catch (RuntimeException ignored) {
                return null;
            }
            return null;
        }
        return envelope.getNextDisbursementAt();
    }

    @Transactional
    public void resetEnvelopeLimits(Envelope envelope) {
        Map<String, Object> conditions = envelope.getConditions();
        if (conditions != null && conditions.containsKey("type")) {
            String type = conditions.get("type").toString();
            if (List.of("daily", "weekly", "dynamic", "interval", MonthsReleaseRules.TYPE).contains(type)) {
                envelope.setRemainingAmount(getPeriodLimit(conditions));
                envelopeRepository.save(envelope);
            }
        }
    }

    private BigDecimal getPeriodLimit(Map<String, Object> conditions) {
        if (conditions != null && conditions.containsKey("limit") && conditions.get("limit") instanceof Number) {
            return new BigDecimal(conditions.get("limit").toString());
        }
        return BigDecimal.ZERO;
    }

    private void recalculateTargetEnvelopeLimit(Envelope envelope, Budget budget) {
        recalculateTargetEnvelopeLimit(envelope, budget, false);
    }

    private void recalculateTargetEnvelopeLimit(Envelope envelope, Budget budget, boolean countThisOffGridMorning) {
        String type = (String) envelope.getConditions().get("type");
        if (type == null) return;
        if (!Set.of("daily", "weekly", "dynamic", "interval", MonthsReleaseRules.TYPE).contains(type)) {
            return;
        }

        LocalDate today = LocalDate.now();
        LocalDate effectiveStart = budget.getStartDate() != null && budget.getStartDate().isAfter(today)
                ? budget.getStartDate()
                : today;
        LocalDate budgetEnd = budget.getEndDate();
        if (budgetEnd == null || budgetEnd.isBefore(effectiveStart)) {
            return;
        }

        BigDecimal totalRemaining = envelope.getTotalRemainingAmount();
        long remainingUnits = 0;
        BigDecimal newLimit;

        switch (type) {
            case "daily" -> {
                remainingUnits = ChronoUnit.DAYS.between(effectiveStart, budgetEnd) + 1; // includes start day

                if (remainingUnits <= 0) remainingUnits = 1;
                newLimit = totalRemaining.divide(BigDecimal.valueOf(remainingUnits), 2, RoundingMode.HALF_UP);
            }
            case "weekly" -> {
                remainingUnits = ChronoUnit.WEEKS.between(effectiveStart, budgetEnd) + 1;
                if (remainingUnits <= 0) remainingUnits = 1;
                newLimit = totalRemaining.divide(BigDecimal.valueOf(remainingUnits), 2, RoundingMode.HALF_UP);
            }
            case "interval" -> {
                int intervalDays = IntervalReleaseRules.readIntervalDays(envelope.getConditions());
                if (intervalDays < IntervalReleaseRules.MINIMUM_INTERVAL_DAYS) {
                    intervalDays = IntervalReleaseRules.MINIMUM_INTERVAL_DAYS;
                }
                LocalDate origin = IntervalReleaseRules.readAnchorDate(envelope.getConditions());
                if (origin == null) {
                    origin = budget.getStartDate() != null ? budget.getStartDate() : effectiveStart;
                }
                remainingUnits = IntervalReleaseRules.releaseCountOnGrid(
                        origin, effectiveStart, budgetEnd, intervalDays);
                if (countThisOffGridMorning
                        && !IntervalReleaseRules.isOnGrid(origin, effectiveStart, intervalDays)) {
                    remainingUnits += 1;
                }
                if (remainingUnits <= 0) remainingUnits = 1;
                newLimit = totalRemaining.divide(BigDecimal.valueOf(remainingUnits), 2, RoundingMode.HALF_UP);
            }
            case MonthsReleaseRules.TYPE -> {
                int everyMonths = MonthsReleaseRules.readEveryMonths(envelope.getConditions());
                if (everyMonths < 1) everyMonths = 1;
                LocalDate origin = MonthsReleaseRules.readAnchorDate(envelope.getConditions());
                if (origin == null) {
                    origin = budget.getStartDate() != null ? budget.getStartDate() : effectiveStart;
                }
                remainingUnits = MonthsReleaseRules.releaseCountOnGrid(origin, effectiveStart, budgetEnd, everyMonths);
                if (remainingUnits <= 0) remainingUnits = 1;
                newLimit = totalRemaining.divide(BigDecimal.valueOf(remainingUnits), 2, RoundingMode.HALF_UP);
            }
            case "dynamic" -> {
                // Read the release days from "days" (the key the frontend and
                // every other backend reader use). The old code read a
                // non-existent "selectedDays" string, so it always fell through
                // to the daily count below — dividing a Sunday-only ₦4,000
                // envelope by ~30 days (₦133) instead of by the ~5 Sundays.
                List<String> selectedDays = extractReleaseDays(envelope.getConditions());
                if (selectedDays.isEmpty()) {
                    remainingUnits = ChronoUnit.DAYS.between(effectiveStart, budgetEnd) + 1;
                } else {
                    long daysUntilEnd = ChronoUnit.DAYS.between(effectiveStart, budgetEnd);
                    long remainingOccurrences = 0;
                    for (int i = 0; i <= daysUntilEnd; i++) {
                        LocalDate checkDate = effectiveStart.plusDays(i);
                        if (selectedDays.contains(checkDate.getDayOfWeek().name())) {
                            remainingOccurrences++;
                        }
                    }
                    remainingUnits = remainingOccurrences > 0 ? remainingOccurrences : 1;
                }
                newLimit = totalRemaining.divide(BigDecimal.valueOf(remainingUnits), 2, RoundingMode.HALF_UP);
            }
            default -> {
                return;
            }
        }

        envelope.getConditions().put("limit", newLimit);
        envelope.getConditions().put("limit_value", newLimit);
        envelope.getConditions().put("remaining_units", remainingUnits);
        envelopeRepository.save(envelope);
    }

    /**
     * Reads an envelope's selected release days from conditions. The frontend
     * (and every other backend reader) stores them under "days" as a List of
     * upper-case day names ("SUNDAY", ...); a legacy "selectedDays"
     * comma-separated string is accepted as a fallback. Returns upper-cased
     * names ready to compare against {@link java.time.DayOfWeek#name()}.
     */
    private List<String> extractReleaseDays(Map<String, Object> conditions) {
        Object daysObj = conditions.get("days");
        if (daysObj == null) {
            daysObj = conditions.get("selectedDays"); // legacy key/format
        }
        if (daysObj == null) {
            return List.of();
        }
        List<String> raw = (daysObj instanceof List<?>)
                ? ((List<?>) daysObj).stream().map(String::valueOf).toList()
                : Arrays.asList(daysObj.toString().split(","));
        return raw.stream()
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .map(String::toUpperCase)
                .toList();
    }

    public void triggerRecalculation(Envelope envelope) {
        triggerRecalculation(envelope, false);
    }

    /**
     * @param countThisOffGridMorning a catch-up payment is one slice even when
     *                                 today is not one of the original grid dates
     */
    public void triggerRecalculation(Envelope envelope, boolean countThisOffGridMorning) {
        recalculateTargetEnvelopeLimit(envelope, envelope.getBudget(), countThisOffGridMorning);
    }

    private boolean releasePlanChangeRequested(EnvelopeRequest request) {
        if (request == null) {
            return false;
        }
        if (Boolean.TRUE.equals(request.getReleasePlanChange())) {
            return true;
        }
        Map<String, Object> conditions = request.getConditions();
        if (conditions == null || conditions.get("releasePlanChange") == null) {
            return false;
        }
        Object flag = conditions.get("releasePlanChange");
        if (flag instanceof Boolean bool) {
            return bool;
        }
        return "true".equalsIgnoreCase(flag.toString().trim());
    }

    /**
     * An edit stores the next portion. It does not open a fresh slice.
     * Before the first clock the pocket stays empty. An open slice is left
     * as it is, including when the new portion is larger.
     */
    private void keepOpenIntervalPocket(Envelope envelope, Budget budget, BigDecimal previousPocket) {
        LocalDateTime now = fetchCurrentDateTimeFromDatabase();
        Map<String, Object> conditions = envelope.getConditions();
        BigDecimal pocket = previousPocket == null ? BigDecimal.ZERO : previousPocket;
        BigDecimal newLimit = getPeriodLimit(conditions);
        if (envelope.getLastDisbursedAt() == null) {
            LocalDate start = budget.getStartDate() != null ? budget.getStartDate() : now.toLocalDate();
            if (now.isBefore(start.atTime(IntervalReleaseRules.readTime(conditions)))) {
                envelope.setRemainingAmount(BigDecimal.ZERO);
                return;
            }
            envelope.setRemainingAmount(pocket.min(newLimit));
            return;
        }
        LocalDate origin = IntervalReleaseRules.readAnchorDate(conditions);
        if (origin == null) {
            origin = budget.getStartDate();
        }
        boolean windowOpen = IntervalReleaseRules.alreadyReleasedThisWindow(
                envelope.getLastDisbursedAt().toLocalDate(),
                now.toLocalDate(),
                IntervalReleaseRules.readIntervalDays(conditions),
                origin
        );
        if (windowOpen) {
            envelope.setRemainingAmount(pocket);
            return;
        }
        envelope.setRemainingAmount(pocket.min(newLimit));
    }

    /** Same rule as every few days: an open window keeps its money; otherwise the pocket is capped. */
    private void keepOpenMonthsPocket(Envelope envelope, Budget budget, BigDecimal previousPocket) {
        LocalDateTime now = fetchCurrentDateTimeFromDatabase();
        Map<String, Object> conditions = envelope.getConditions();
        BigDecimal pocket = previousPocket == null ? BigDecimal.ZERO : previousPocket;
        BigDecimal newLimit = getPeriodLimit(conditions);
        if (envelope.getLastDisbursedAt() == null) {
            LocalDate start = budget.getStartDate() != null ? budget.getStartDate() : now.toLocalDate();
            if (now.isBefore(start.atTime(MonthsReleaseRules.readTime(conditions)))) {
                envelope.setRemainingAmount(BigDecimal.ZERO);
                return;
            }
            envelope.setRemainingAmount(pocket.min(newLimit));
            return;
        }
        boolean windowOpen = MonthsReleaseRules.alreadyReleasedThisWindow(
                envelope.getLastDisbursedAt().toLocalDate(),
                now.toLocalDate(),
                MonthsReleaseRules.readEveryMonths(conditions),
                budget.getStartDate());
        envelope.setRemainingAmount(windowOpen ? pocket : pocket.min(newLimit));
    }

    private String getSafeName(User user) {
        if (user.getProfileData() != null) {
            Object nameObj = user.getProfileData().getOrDefault("fullName", user.getProfileData().get("name"));
            if (nameObj != null && !nameObj.toString().trim().isEmpty()) {
                return nameObj.toString();
            }
        }
        if (user.getEmail() != null) {
            String handle = user.getEmail().split("@")[0];
            return handle.substring(0, 1).toUpperCase() + handle.substring(1);
        }
        return "User";
    }

    public PendingDisbursement findPendingDisbursementByEnvelopeId(Long envelopeId, String email) {
        LocalDateTime now = fetchCurrentDateTimeFromDatabase();
        envelopeRepository.findByIdAndBudget_UserEmail(envelopeId, email)
                .orElseThrow(() -> new SecurityException("Envelope not found or not accessible"));
        return pendingDisbursementRepository.findFirstByEnvelopeIdAndStatus(envelopeId, Status.PENDING)
                .filter(pd -> pd.getExpiresAt().isAfter(now))
                .orElse(null);
    }

    /**
     * Validates envelope conditions both structurally (required fields) and
     * contextually (does the release plan make sense for the budget duration?).
     *
     * <p>Duration tiers — mirrors the Flutter add/edit envelope dialog logic:
     * <ul>
     *   <li>1 day  → only {@code emergency} is meaningful</li>
     *   <li>2–6 days  → {@code daily}, {@code dynamic}, {@code emergency}</li>
     *   <li>7 days  → {@code daily}, {@code emergency}</li>
     *   <li>8–13 days → {@code daily}, {@code dynamic}, {@code emergency}</li>
     *   <li>14+ days  → all types</li>
     * </ul>
     */
    private void validateEnvelopeConditions(EnvelopeRequest request,
                                             BigDecimal allocatedAmount,
                                             int budgetDurationDays,
                                             LocalDate budgetStart,
                                             LocalDate budgetEnd) {
        Map<String, Object> conditions = request.getConditions();
        if (conditions == null || !conditions.containsKey("type")) {
            throw new IllegalArgumentException("Envelope conditions must include 'type'");
        }
        String type = conditions.get("type").toString().toLowerCase();

        // ── Duration-based plan eligibility (same rules as the Flutter UI) ───────
        boolean isOneDayBudget    = budgetDurationDays <= 1;
        boolean isShortBudget     = budgetDurationDays >= 2 && budgetDurationDays <= 6;
        boolean isOneWeekBudget   = budgetDurationDays == 7;
        boolean isMultiWeekBudget = budgetDurationDays >= 14;

        // savings_sweep is a one-shot instant transfer — duration is irrelevant
        if ("savings_sweep".equals(type)) {
            return;
        }

        if (isOneDayBudget && !"emergency".equals(type)) {
            throw new IllegalArgumentException(
                "A 1-day budget only supports the 'emergency' release plan.");
        }
        if (isShortBudget && "weekly".equals(type)) {
            throw new IllegalArgumentException(
                "A weekly release plan requires at least 8 days. " +
                "Your budget is only " + budgetDurationDays + " day(s).");
        }
        if (isOneWeekBudget && "weekly".equals(type)) {
            throw new IllegalArgumentException(
                "A weekly release plan fires only once in a 7-day budget. " +
                "Use daily, dynamic, or emergency instead.");
        }
        if (!isMultiWeekBudget && budgetDurationDays > 7 && "weekly".equals(type)) {
            throw new IllegalArgumentException(
                "A weekly release plan requires at least 14 days. " +
                "Your budget is only " + budgetDurationDays + " day(s).");
        }
        if ("interval".equals(type)) {
            IntervalReleaseRules.validate(budgetDurationDays, IntervalReleaseRules.readIntervalDays(conditions));
        }
        if (MonthsReleaseRules.TYPE.equals(type)) {
            LocalDate start = budgetStart;
            LocalDate end = budgetEnd;
            if (start == null || end == null) {
                start = LocalDate.now();
                end = start.plusDays(Math.max(0, budgetDurationDays - 1));
            }
            MonthsReleaseRules.validate(start, end, MonthsReleaseRules.readEveryMonths(conditions));
        }

        // ── Structural field validation ───────────────────────────────────────────
        switch (type) {
            case "daily":
                if (!conditions.containsKey("limit") || !(conditions.get("limit") instanceof Number)) {
                    throw new IllegalArgumentException("Daily envelope must include a numeric 'limit'");
                }
                if (!conditions.containsKey("disbursementTime")) {
                    throw new IllegalArgumentException("Daily envelope must include 'disbursementTime'");
                }
                try {
                    LocalTime.parse((String) conditions.get("disbursementTime"));
                } catch (DateTimeParseException e) {
                    throw new IllegalArgumentException("Invalid disbursementTime format: " + conditions.get("disbursementTime"));
                }
                break;
            case "weekly":
            case "monthly":
            case "quarterly":
            case "biannual":
                if (!conditions.containsKey("limit") || !(conditions.get("limit") instanceof Number)) {
                    throw new IllegalArgumentException(type + " envelope must include a numeric 'limit'");
                }
                break;
            case "interval":
                if (!conditions.containsKey("limit") || !(conditions.get("limit") instanceof Number)) {
                    throw new IllegalArgumentException("Every few days must include a numeric 'limit'");
                }
                if (!conditions.containsKey("disbursementTime")) {
                    throw new IllegalArgumentException("Every few days must include 'disbursementTime'");
                }
                try {
                    LocalTime.parse(conditions.get("disbursementTime").toString());
                } catch (DateTimeParseException e) {
                    throw new IllegalArgumentException("Invalid disbursementTime format: " + conditions.get("disbursementTime"));
                }
                break;
            case MonthsReleaseRules.TYPE:
                if (!conditions.containsKey("limit") || !(conditions.get("limit") instanceof Number)) {
                    throw new IllegalArgumentException("Monthly or longer must include a numeric 'limit'");
                }
                if (!conditions.containsKey("disbursementTime")) {
                    throw new IllegalArgumentException("Monthly or longer must include 'disbursementTime'");
                }
                try {
                    LocalTime.parse(conditions.get("disbursementTime").toString());
                } catch (DateTimeParseException e) {
                    throw new IllegalArgumentException("Invalid disbursementTime format: " + conditions.get("disbursementTime"));
                }
                break;
            case "dynamic":
                if (!conditions.containsKey("limit") || !(conditions.get("limit") instanceof Number)) {
                    throw new IllegalArgumentException("Dynamic envelope must include a numeric 'limit'");
                }
                if (!conditions.containsKey("days") || ((List<?>) conditions.get("days")).isEmpty()) {
                    throw new IllegalArgumentException("Dynamic envelope must have non-empty 'days'");
                }
                if (!conditions.containsKey("disbursementTime")) {
                    throw new IllegalArgumentException("Dynamic envelope must include 'disbursementTime'");
                }
                try {
                    LocalTime.parse((String) conditions.get("disbursementTime"));
                } catch (DateTimeParseException e) {
                    throw new IllegalArgumentException("Invalid disbursementTime format: " + conditions.get("disbursementTime"));
                }
                @SuppressWarnings("unchecked")
                List<String> days = (List<String>) conditions.get("days");
                try {
                    days.forEach(day -> DayOfWeek.valueOf(day.toUpperCase()));
                } catch (IllegalArgumentException e) {
                    throw new IllegalArgumentException("Invalid day in dynamic condition: " + e.getMessage());
                }
                break;
            case "safe_lock":
            case "strict_lock":
                if (!conditions.containsKey("lockStartDate") || !conditions.containsKey("lockDurationDays") || !conditions.containsKey("interestRate")) {
                    throw new IllegalArgumentException("Lock envelope must include 'lockStartDate', 'lockDurationDays', and 'interestRate'");
                }
                try {
                    LocalDate.parse((String) conditions.get("lockStartDate"));
                    Integer.parseInt(conditions.get("lockDurationDays").toString());
                    new BigDecimal(conditions.get("interestRate").toString());
                } catch (Exception e) {
                    throw new IllegalArgumentException("Invalid lock conditions: " + e.getMessage());
                }
                break;
            case "emergency":
                break;
            case "savings_sweep":
                if (!conditions.containsKey("targetSavingsGoalId")) {
                    throw new IllegalArgumentException("Savings sweep envelope must include 'targetSavingsGoalId'");
                }
                break;
            default:
                throw new IllegalArgumentException("Unsupported envelope type: " + type);
        }
    }

    // Ã°Å¸â€˜â€¡ NEW HELPER METHOD FOR STRICT VISIBILITY
    private BigDecimal getSpendableBalance(Envelope envelope) {
        LocalDateTime now = fetchCurrentDateTimeFromDatabase();
        Budget budget = envelope.getBudget();
        if (budget == null || budget.getStatus() != BudgetStatus.ACTIVE || budgetStartsInFuture(budget, now)) {
            return BigDecimal.ZERO;
        }

        Map<String, Object> conditions = envelope.getConditions();
        if (conditions == null) {
            return BigDecimal.ZERO;
        }
        String type = (String) conditions.getOrDefault("type", "");

        // Graceful Start: Always show money on creation day
        boolean createdToday = envelope.getCreatedAt().toLocalDate().isEqual(now.toLocalDate());

        try {
            if ("daily".equals(type)) {
                if (conditions.containsKey("disbursementTime")) {
                    LocalTime startTime = LocalTime.parse((String) conditions.get("disbursementTime"));
                    // Early in the day nothing shows, unless the share opened when it was made today.
                    boolean openedToday = createdToday && envelope.getLastDisbursedAt() != null;
                    if (!openedToday && now.toLocalTime().isBefore(startTime)) {
                        return BigDecimal.ZERO;
                    }
                }
            }
            else if ("interval".equals(type) || MonthsReleaseRules.TYPE.equals(type)) {
                if (envelope.getLastDisbursedAt() == null && conditions.containsKey("disbursementTime")) {
                    LocalTime startTime = IntervalReleaseRules.readTime(conditions);
                    LocalDate intervalStart = budget.getStartDate() != null
                            ? budget.getStartDate()
                            : now.toLocalDate();
                    if (now.isBefore(intervalStart.atTime(startTime))) {
                        return BigDecimal.ZERO;
                    }
                }
            }
            else if ("dynamic".equals(type)) {
                // A release stays spendable until the next one. This used to
                // show zero on every day that was not a release day.
                List<String> rawDays = (List<String>) conditions.getOrDefault("days", List.of());
                LocalTime startTime = LocalTime.parse(
                        String.valueOf(conditions.getOrDefault("disbursementTime", "00:00")));
                if (!createdToday && dynamicPeriodStart(now, rawDays, startTime, envelope.getLastDisbursedAt(),
                        budget.getStartDate()) == null) {
                    return BigDecimal.ZERO; // nothing released yet
                }
            }
        } catch (Exception e) {
            logger.error("Error calculating spendable balance for envelope {}", envelope.getId(), e);
        }

        // Default: If rules pass (or it's Weekly/Emergency), show the actual pocket money
        return envelope.getRemainingAmount();
    }

    /**
     * Returns true when both sender and recipient have Rubies wallets,
     * meaning the transfer can be routed as an internal Rubies book transfer
     * (bank code 090175, no NIBSS hop, near-instant settlement).
     *
     * <p>Falls back to the internal DB-only path for any other combination
     * (legacy Providus/SecureWave wallets or mixed providers).
     */
    private boolean shouldUseProviderBackedP2p(User sender, User recipient) {
        try {
            Wallet senderWallet    = walletService.getWalletByUserId(sender.getId());
            Wallet recipientWallet = walletService.getWalletByUserId(recipient.getId());
            return senderWallet    != null
                && recipientWallet != null
                && RubiesGateway.PROVIDER_NAME.equalsIgnoreCase(senderWallet.getProviderName())
                && RubiesGateway.PROVIDER_NAME.equalsIgnoreCase(recipientWallet.getProviderName());
        } catch (Exception e) {
            logger.warn("[P2P] Could not determine provider-backed P2P eligibility — falling back to internal path: {}",
                    e.getMessage());
            return false;
        }
    }

    private void assertNoAutoTransferInProgress(Long envelopeId) {
        boolean autoTransferInProgress =
                transactionLogRepository.existsBySourceEnvelopeIdAndTransactionTypeAndStatusInAndReferenceStartingWith(
                        envelopeId,
                        TransactionType.ENVELOPE_TO_EXTERNAL,
                        List.of(TransactionStatus.PENDING, TransactionStatus.PROCESSING),
                        "AUTO-EXT-");
        if (autoTransferInProgress) {
            throw new IllegalStateException(
                    "Auto-transfer is already processing for this envelope. Please wait for it to complete or fail.");
        }
    }

    private BigDecimal safeAmount(BigDecimal value) {
        return value != null ? value : BigDecimal.ZERO;
    }

    @Transactional
    public ExternalTransferQuoteResponse quoteExternalTransfer(
            Long envelopeId,
            BigDecimal amount,
            String note,
            String email
    ) {
        if (amount == null || amount.compareTo(BigDecimal.ZERO) <= 0) {
            throw new IllegalArgumentException("Amount must be greater than zero");
        }

        User user = userService.findByEmail(email);

        Envelope source = envelopeRepository.findById(envelopeId)
                .orElseThrow(() -> new EntityNotFoundException("Envelope not found"));

        if (!source.getBudget().getUser().getId().equals(user.getId())) {
            throw new SecurityException("You are not allowed to transfer from this envelope");
        }
        if (source.getBudget() == null || source.getBudget().getStatus() != BudgetStatus.ACTIVE) {
            throw new IllegalStateException("This budget is not active yet");
        }

        BigDecimal availableLimit = getRemainingLimit(envelopeId, email);

        source = envelopeRepository.findById(envelopeId)
                .orElseThrow(() -> new EntityNotFoundException("Envelope not found during refresh"));

        // ── Load the user's wallet once to detect which PSP they are on ─────────
        Wallet wallet = walletService.getWalletByUserId(user.getId());
        boolean isRubies = RubiesGateway.PROVIDER_NAME.equalsIgnoreCase(
                wallet != null ? wallet.getProviderName() : null);

        if (isRubies) {
            // Rubies uses markup-tier fees, not the flat TransferFeeService fee table.
            // Settlement bank details are NOT pre-linked for Rubies users — they are
            // supplied at transfer time (OPay-style), so we return null for bank fields here.
            WithdrawalQuoteResponse quote = walletService.quoteWithdrawal(amount, user.getId());

            // markupFee  = Moniewise revenue (flat fee)
            // bankCharge = NIBSS NIP fee charged by Rubies (₦10.75 / ₦26.88 / ₦53.75)
            // stampDuty  = ₦50 on transfers > ₦10K
            // totalDebit = amount + bankCharge + markupFee + stampDuty
            BigDecimal markupFee   = quote.getFee();
            BigDecimal bankCharge  = quote.getBankCharge();
            BigDecimal stampDuty   = quote.getStampDuty();
            BigDecimal totalFee    = bankCharge.add(markupFee).add(stampDuty);
            BigDecimal totalDebit  = quote.getTotalDebit();

            // Fees come from the wallet — only check the send amount against the envelope limit.
            if (amount.compareTo(availableLimit) > 0) {
                throw new IllegalStateException(String.format(
                        "Insufficient envelope balance. Max sendable: ₦%,.2f.",
                        availableLimit));
            }

            BigDecimal availableVaultBalance =
                    safeAmount(source.getTotalRemainingAmount())
                            .subtract(safeAmount(source.getHeldAmount()));

            if (amount.compareTo(availableVaultBalance) > 0) {
                throw new IllegalStateException(String.format(
                        "Insufficient funds. Max sendable: ₦%,.2f.",
                        availableVaultBalance));
            }

            // Check wallet can cover the fees (show user now, before reaching review → PIN).
            BigDecimal walletBalance = safeAmount(wallet != null ? wallet.getBalance() : null);
            if (walletBalance.compareTo(totalFee) < 0) {
                BigDecimal shortfall = totalFee.subtract(walletBalance);
                throw new IllegalStateException(String.format(
                        "You need \u20A6%,.2f more in your wallet for this transfer. "
                                + "Wallet available: \u20A6%,.2f.",
                        shortfall, walletBalance));
            }

            return new ExternalTransferQuoteResponse(
                    envelopeId,
                    amount,
                    markupFee,
                    bankCharge,
                    stampDuty,
                    totalDebit,
                    quote.getRecipientReceives(),
                    RubiesGateway.PROVIDER_NAME,
                    quote.getFeePolicy(),
                    quote.getFeeSource(),
                    quote.getMessage(),
                    null,   // destination bank is supplied in the transfer request, not pre-linked
                    null,
                    null
            );
        }

        // ── Legacy path (Providus / SecureWave) ──────────────────────────────
        String providerName = providusExpressGateway.isEnabled()
                ? ProvidusExpressGateway.PROVIDER_NAME
                : SecureWaveGateway.PROVIDER_NAME;

        TransferFeeQuote feeQuote = transferFeeService.quoteFee(
                providerName,
                TransferFeeTransferType.ENVELOPE_TO_EXTERNAL,
                amount
        );

        BigDecimal fee = feeQuote.getFee();
        BigDecimal totalDebit = feeQuote.getTotalDebit();

        // Fees come from the wallet — only check the send amount against the envelope limit.
        if (amount.compareTo(availableLimit) > 0) {
            throw new IllegalStateException(String.format(
                    "Insufficient envelope balance. Max sendable: ₦%,.2f.",
                    availableLimit));
        }

        BigDecimal availableVaultBalance =
                safeAmount(source.getTotalRemainingAmount())
                        .subtract(safeAmount(source.getHeldAmount()));

        if (amount.compareTo(availableVaultBalance) > 0) {
            throw new IllegalStateException(String.format(
                    "Insufficient funds. Max sendable: ₦%,.2f.",
                    availableVaultBalance));
        }

        // Check wallet covers the service fee.
        BigDecimal legacyWalletBalance = safeAmount(wallet != null ? wallet.getBalance() : null);
        if (legacyWalletBalance.compareTo(fee) < 0) {
            BigDecimal shortfall = fee.subtract(legacyWalletBalance);
            throw new IllegalStateException(String.format(
                    "You need \u20A6%,.2f more in your wallet for the service fee. "
                            + "Wallet available: \u20A6%,.2f.",
                    shortfall, legacyWalletBalance));
        }

        if (wallet.getSettlementAccountNumber() == null || wallet.getSettlementAccountNumber().isBlank()) {
            throw new IllegalStateException("Please link a withdrawal bank account before transferring.");
        }

        return new ExternalTransferQuoteResponse(
                envelopeId,
                amount,
                fee,
                BigDecimal.ZERO,    // non-Rubies: no separate NIP bank charge to expose
                BigDecimal.ZERO,    // non-Rubies: no stamp duty
                totalDebit,
                feeQuote.getRecipientReceives(),
                providerName,
                feeQuote.getFeeType().name(),
                feeQuote.getFeeSource().name(),
                buildEnvelopeTransferFeeMessage(amount, fee, totalDebit),
                wallet.getSettlementBankName(),
                wallet.getSettlementAccountNumber(),
                wallet.getSettlementAccountName()
        );
    }

    private String buildEnvelopeTransferFeeMessage(BigDecimal amount, BigDecimal fee, BigDecimal totalDebit) {
        if (fee.compareTo(BigDecimal.ZERO) <= 0) {
            return "No transfer fee applies. ₦" + formatMoney(amount) + " will be sent.";
        }

        // Fee is deducted from the main wallet — only the send amount leaves the envelope.
        return "A ₦" + formatMoney(fee) + " service fee will be charged to your wallet. "
                + "₦" + formatMoney(amount) + " will be deducted from this envelope.";
    }

    private String formatMoney(BigDecimal amount) {
        return amount.setScale(2, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString();
    }

    private boolean shouldAutoSettleExternalTransfer(String providerName) {
        return providerName != null && providerName.equalsIgnoreCase("SECUREWAVE");
    }

    @Transactional
    public void finalizeExternalTransferAcceptedWithoutWebhook(
            Long sourceEnvelopeId,
            String transactionReference,
            String providerReference,
            BigDecimal totalDebit
    ) {
        Envelope source = envelopeRepository.findByIdForUpdate(sourceEnvelopeId)
                .orElseThrow(() -> new EntityNotFoundException("Source envelope not found"));

        BigDecimal heldAmount = source.getHeldAmount() != null
                ? source.getHeldAmount()
                : BigDecimal.ZERO;

        BigDecimal totalRemainingAmount = source.getTotalRemainingAmount() != null
                ? source.getTotalRemainingAmount()
                : BigDecimal.ZERO;

        if (heldAmount.compareTo(totalDebit) < 0) {
            logger.warn(
                    "Envelope {} heldAmount {} is less than totalDebit {} during SecureWave auto-settlement",
                    sourceEnvelopeId,
                    heldAmount,
                    totalDebit
            );
        }

        source.setHeldAmount(
                heldAmount.subtract(totalDebit).max(BigDecimal.ZERO)
        );

        source.setTotalRemainingAmount(
                totalRemainingAmount.subtract(totalDebit).max(BigDecimal.ZERO)
        );

        if (source.getRemainingAmount() != null && source.getRemainingAmount().compareTo(BigDecimal.ZERO) < 0) {
            source.setRemainingAmount(BigDecimal.ZERO);
        }

        envelopeRepository.save(source);

        transactionLogRepository.findByReference(transactionReference).ifPresent(txn -> {
            txn.setProviderReference(providerReference);
            txn.setStatus(TransactionStatus.COMPLETED);
            txn.setDescription(appendDescription(txn.getDescription(), "Confirmed by SecureWave accepted response"));
            transactionLogRepository.save(txn);
        });

        transactionLogRepository.findByReference(transactionReference + "-FEE").ifPresent(feeTxn -> {
            feeTxn.setProviderReference(providerReference);
            feeTxn.setStatus(TransactionStatus.COMPLETED);
            feeTxn.setDescription(appendDescription(feeTxn.getDescription(), "Confirmed by SecureWave accepted response"));
            transactionLogRepository.save(feeTxn);
        });

        if (source.getBudget() != null && source.getBudget().getUser() != null) {
            // Activation journey off-switch: comment out this one invocation to
            // stop the first direct-spend completion push/email.
            activationJourneyNudgeService.nudgeAfterFirstDirectSpend(
                    source.getBudget().getUser().getId(),
                    source.getBudget().getId(),
                    source.getId());
        }

        logger.info(
                "SecureWave external transfer auto-settled. envelopeId={}, reference={}, providerReference={}, totalDebit={}",
                sourceEnvelopeId,
                transactionReference,
                providerReference,
                totalDebit
        );
    }

    private String appendDescription(String oldDescription, String extra) {
        if (oldDescription == null || oldDescription.isBlank()) {
            return extra;
        }

        if (oldDescription.contains(extra)) {
            return oldDescription;
        }

        return oldDescription + " | " + extra;
    }
}
