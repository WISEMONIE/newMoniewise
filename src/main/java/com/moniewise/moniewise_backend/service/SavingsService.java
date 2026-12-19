package com.moniewise.moniewise_backend.service;

import com.moniewise.moniewise_backend.config.SavingsLifeCycleManager;
import com.moniewise.moniewise_backend.dto.request.CreateSavingsGoalRequest;
import com.moniewise.moniewise_backend.dto.request.SavingsP2PTransferRequest;
import com.moniewise.moniewise_backend.dto.request.UpdateSavingsGoalRequest;
import com.moniewise.moniewise_backend.dto.request.WithdrawalRequest;
import com.moniewise.moniewise_backend.entity.*;
import com.moniewise.moniewise_backend.enums.EventCategory;
import com.moniewise.moniewise_backend.enums.NotificationType;
import com.moniewise.moniewise_backend.enums.SavingsStatus;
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
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

@Service
public class SavingsService {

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
    private ProcessingTransferRecoveryScheduler transferFollowUps;

    @org.springframework.beans.factory.annotation.Autowired
    void setTransferOnce(TransferOnceService transferOnce) {
        this.transferOnce = transferOnce;
    }

    @org.springframework.beans.factory.annotation.Autowired
    void setTransferFollowUps(
            @org.springframework.context.annotation.Lazy ProcessingTransferRecoveryScheduler transferFollowUps) {
        this.transferFollowUps = transferFollowUps;
    }

    private static final Logger logger = LoggerFactory.getLogger(SavingsService.class);
    private final SavingsGoalRepository savingsGoalRepository;
    private final UserRepository userRepository;
    private final WalletService walletService;
    private final TransactionLogRepository transactionLogRepository;
    private final EnvelopeRepository envelopeRepository;
    private final NotificationService notificationService;
    private final SavingsCacheService savingsCacheService;
    private final SavingsLifeCycleManager savingsLifeCycleManager;
    private final UserService userService;
    private final PaymentGatewayResolver paymentGatewayResolver;
    private final BeneficiaryService beneficiaryService;
    private final MarkupCalculatorService markupCalculatorService;
    private final SavingsProjectionWebSocketService savingsProjectionWebSocketService;

    private static final String RUBIES_BANK_CODE = "090175";
    private static final String RUBIES_BANK_NAME = "Rubies MFB";
    private static final BigDecimal SAVINGS_BANK_FEE_UNDER_50K = new BigDecimal("100");
    private static final BigDecimal SAVINGS_BANK_FEE_50K_AND_ABOVE = new BigDecimal("200");
    private static final BigDecimal SAVINGS_BANK_FEE_THRESHOLD = new BigDecimal("50000");
    /** Names stay reserved only while money can still be in the event. */
    private static final Set<SavingsStatus> OPEN_EVENT_STATUSES = Set.of(
            SavingsStatus.ACTIVE, SavingsStatus.MATURED);

    public SavingsService(SavingsGoalRepository savingsGoalRepository,
                          UserRepository userRepository,
                          WalletService walletService,
                           TransactionLogRepository transactionLogRepository,
                           EnvelopeRepository envelopeRepository,
                           NotificationService notificationService,
                           SavingsCacheService savingsCacheService,
                           SavingsLifeCycleManager savingsLifeCycleManager,
                          UserService userService,
                          PaymentGatewayResolver paymentGatewayResolver,
                          BeneficiaryService beneficiaryService,
                          MarkupCalculatorService markupCalculatorService,
                          SavingsProjectionWebSocketService savingsProjectionWebSocketService) {
        this.savingsGoalRepository = savingsGoalRepository;
        this.userRepository = userRepository;
        this.walletService = walletService;
        this.transactionLogRepository = transactionLogRepository;
        this.envelopeRepository = envelopeRepository;
        this.notificationService = notificationService;
        this.savingsCacheService = savingsCacheService;
        this.savingsLifeCycleManager = savingsLifeCycleManager;
        this.userService = userService;
        this.paymentGatewayResolver = paymentGatewayResolver;
        this.beneficiaryService = beneficiaryService;
        this.markupCalculatorService = markupCalculatorService;
        this.savingsProjectionWebSocketService = savingsProjectionWebSocketService;
    }

    /**
     * Lazy maturity reconciliation: any ACTIVE goal whose maturityDate has passed
     * is flipped to MATURED (with its comms fired once) the moment the user's goals
     * are read — so the "Ready to Withdraw" UI never depends on the scheduled job
     * having run. The status flip inside matureGoal() is the once-only guard: the
     * scheduled job no longer sees the goal as ACTIVE, and vice versa.
     */
    private void reconcileMaturedGoals(Long userId) {
        LocalDate today = LocalDate.now(ZoneId.of("Africa/Lagos"));
        List<SavingsGoal> activeGoals =
                savingsGoalRepository.findByUserIdAndStatus(userId, SavingsStatus.ACTIVE);
        for (SavingsGoal goal : activeGoals) {
            try {
                if (goal.getMaturityDate() != null && !today.isBefore(goal.getMaturityDate())) {
                    savingsLifeCycleManager.matureGoal(goal.getId());
                }
            } catch (Exception e) {
                // Never let a reconciliation hiccup break the goals screen.
                logger.error("Failed to lazily mature Savings Goal ID: {}", goal.getId(), e);
            }
        }
    }

    /**
     * Push on the same transaction as the money change. The outbox insert rolls back
     * with the event if the save fails. A notification error is swallowed inside
     * sendTitledNotification and cannot undo the money move.
     */
    private void notifyEvent(Long userId, Long goalId, String title, String message, NotificationType type) {
        notificationService.sendTitledNotification(
                userId.toString(),
                title,
                message,
                type,
                "VIEW_SAVINGS",
                goalId == null ? null : "/savings/" + goalId
        );
    }

    /**
     * The current store build creates a pot without a type or a terms flag.
     * The Events app sends both. Require the terms only when this is an Events request,
     * so shipping the server does not block create on phones that have not updated.
     */
    private static boolean isEventsRequest(CreateSavingsGoalRequest request) {
        return request.getTermsAccepted() != null
                || (request.getCategory() != null && !request.getCategory().isBlank())
                || request.getRemindWeek() != null
                || request.getRemindDayBefore() != null
                || request.getRemindMorning() != null;
    }

    /**
     * Phase 1: Creating the pot and making the initial deposit
     */
    @Transactional(rollbackFor = Exception.class)
    public SavingsGoal createSavingsGoal(Long userId, CreateSavingsGoalRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("Accept the savings terms to continue.");
        }
        boolean eventsRequest = isEventsRequest(request);
        EventCategory category = null;
        if (eventsRequest) {
            if (!Boolean.TRUE.equals(request.getTermsAccepted())) {
                throw new IllegalArgumentException("Accept the savings terms to continue.");
            }
            category = EventCategory.parse(request.getCategory());
            if (category == null) {
                throw new IllegalArgumentException("Choose what this savings is.");
            }
        }
        String name = request.getName() == null ? "" : request.getName().trim();
        if (name.isEmpty()) {
            throw new IllegalArgumentException("Enter a savings name.");
        }
        BigDecimal targetAmount = request.getTargetAmount();
        BigDecimal initialDeposit = request.getInitialDeposit();
        LocalDate maturityDate = request.getMaturityDate();

        transferOnce.claimMove(userId, new TransferOnceService.Intent("NEW_SAVINGS", null, initialDeposit,
                name + '|' + targetAmount + '|' + maturityDate));

        User user = userRepository.findById(userId)
                .orElseThrow(() -> new RuntimeException("User not found"));

        // 1. Safety Check: an open event already uses this name. Closed ones do not.
        if (savingsGoalRepository.existsByUserIdAndNameIgnoreCaseAndStatusIn(
                userId, name, OPEN_EVENT_STATUSES)) {
            throw new IllegalArgumentException("You already have a savings named '" + name + "'");
        }

        // 2. Create the Pot. New events do not earn interest, whatever the request sends.
        SavingsGoal goal = new SavingsGoal();
        goal.setUser(user);
        goal.setName(name);
        goal.setTargetAmount(targetAmount);
        goal.setStartDate(LocalDate.now(ZoneId.of("Africa/Lagos")));
        goal.setMaturityDate(maturityDate);
        goal.setInterestRate(BigDecimal.ZERO);
        goal.setStatus(SavingsStatus.ACTIVE);
        if (eventsRequest) {
            goal.setCategory(category);
            goal.setRemindWeek(request.getRemindWeek() == null || request.getRemindWeek());
            goal.setRemindDayBefore(request.getRemindDayBefore() == null || request.getRemindDayBefore());
            goal.setRemindMorning(Boolean.TRUE.equals(request.getRemindMorning()));
            goal.setTermsAcceptedAt(LocalDateTime.now(ZoneId.of("Africa/Lagos")));
        }
        if (request.getRemindEvery() != null || request.getCheerMarks() != null) {
            applyNudgeChoices(goal, request.getRemindEvery(), request.getRemindDay(),
                    request.getRemindAmount(), request.getCheerMarks());
        }
        
        // 3. Handle Initial Deposit (e.g., the 800k)
        TransactionLog firstDepositLog = null;
        if (initialDeposit != null && initialDeposit.compareTo(BigDecimal.ZERO) > 0) {
            // Deduct from Main Wallet
            walletService.debitWalletForWithdrawal(userId, initialDeposit, "fund this savings");

            goal.setCurrentBalance(initialDeposit);
            goal.setStreakCount(1); // the first money in is the first save
            goal.setStreakPeriod(0L);
            goal.setCheeredUpTo(SavingsNudgeRules.reachedUpTo(0, initialDeposit, targetAmount));

            // Log the Transaction
            TransactionLog log = new TransactionLog();
            firstDepositLog = log;
            log.setUserId(userId);
            log.setAmount(initialDeposit);
            // NOTE: Add SAVINGS_DEPOSIT to your TransactionType Enum!
            log.setTransactionType(TransactionType.SAVINGS_DEPOSIT); 
            log.setDescription("Funded savings: " + name);
            log.setStatus(TransactionStatus.COMPLETED);
            log.setReference("SAVE-" + UUID.randomUUID().toString());
            log.setCreatedAt(LocalDateTime.now());
            transactionLogRepository.save(log);
        } else {
            goal.setCurrentBalance(BigDecimal.ZERO);
        }

        SavingsGoal saved = savingsGoalRepository.save(goal);
        if (firstDepositLog != null) {
            firstDepositLog.setSavingsGoalId(saved.getId());
            transactionLogRepository.save(firstDepositLog);
        }
        savingsCacheService.evictUserSavingsCachesAfterCommit(userId);
        logger.info("Created Savings Goal '{}' for User {} with initial balance ₦{}", name, userId, saved.getCurrentBalance());

        boolean funded = initialDeposit != null && initialDeposit.compareTo(BigDecimal.ZERO) > 0;
        String dateLabel = maturityDate.format(java.time.format.DateTimeFormatter.ofPattern("d MMM yyyy"));
        notifyEvent(userId, saved.getId(), name,
                funded
                        ? String.format("You created '%s' for %s and locked ₦%,.2f from your wallet.", name, dateLabel, initialDeposit)
                        : String.format("'%s' is set for %s. The money stays locked until that day.", name, dateLabel),
                NotificationType.SAVINGS_GOAL_CREATED);

        return saved;
    }

    /**
     * Change a live event. The unlock day can only move later. Cancelling is not offered.
     */
    @Transactional(rollbackFor = Exception.class)
    public SavingsGoal updateEvent(Long userId, Long goalId, UpdateSavingsGoalRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("Nothing to change.");
        }
        SavingsGoal goal = savingsGoalRepository.findByIdForUpdate(goalId)
                .orElseThrow(() -> new IllegalArgumentException("Savings not found."));
        if (goal.getUser() == null || goal.getUser().getId() == null || !goal.getUser().getId().equals(userId)) {
            throw new IllegalArgumentException("Savings not found.");
        }

        LocalDate today = LocalDate.now(ZoneId.of("Africa/Lagos"));
        if (goal.getStatus() != SavingsStatus.ACTIVE
                || goal.getMaturityDate() == null
                || !today.isBefore(goal.getMaturityDate())) {
            throw new IllegalStateException("This savings can no longer be changed.");
        }

        boolean changed = false;

        if (request.getName() != null) {
            String name = request.getName().trim();
            if (name.isEmpty() || name.length() > 100) {
                throw new IllegalArgumentException("Enter a savings name.");
            }
            if (!name.equalsIgnoreCase(goal.getName())
                    && savingsGoalRepository.existsByUserIdAndNameIgnoreCaseAndStatusInAndIdNot(
                            userId, name, OPEN_EVENT_STATUSES, goal.getId())) {
                throw new IllegalArgumentException("You already have a savings named '" + name + "'");
            }
            goal.setName(name);
            changed = true;
        }

        if (request.getTargetAmount() != null) {
            if (request.getTargetAmount().compareTo(new BigDecimal("1000")) < 0) {
                throw new IllegalArgumentException("Amount needed must be at least ₦1,000");
            }
            goal.setTargetAmount(request.getTargetAmount());
            changed = true;
        }

        if (request.getCategory() != null) {
            EventCategory category = EventCategory.parse(request.getCategory());
            if (category == null) {
                throw new IllegalArgumentException("Choose what this savings is.");
            }
            goal.setCategory(category);
            changed = true;
        }

        if (request.getRemindWeek() != null) {
            goal.setRemindWeek(request.getRemindWeek());
            changed = true;
        }
        if (request.getRemindDayBefore() != null) {
            goal.setRemindDayBefore(request.getRemindDayBefore());
            changed = true;
        }
        if (request.getRemindMorning() != null) {
            goal.setRemindMorning(request.getRemindMorning());
            changed = true;
        }

        if (request.getRemindEvery() != null || request.getRemindDay() != null
                || request.getRemindAmount() != null || request.getCheerMarks() != null) {
            String every = request.getRemindEvery() != null ? request.getRemindEvery() : goal.getRemindEvery();
            Integer day = request.getRemindDay() != null ? request.getRemindDay() : goal.getRemindDay();
            BigDecimal amount = request.getRemindAmount() != null ? request.getRemindAmount() : goal.getRemindAmount();
            if (request.getRemindEvery() != null && !request.getRemindEvery().equalsIgnoreCase(
                    String.valueOf(goal.getRemindEvery())) && request.getRemindDay() == null) {
                day = null; // a new gap needs its own day
            }
            applyNudgeChoices(goal, every, day, amount, request.getCheerMarks());
            changed = true;
        }

        if (request.getMaturityDate() != null) {
            LocalDate next = request.getMaturityDate();
            if (!next.isAfter(goal.getMaturityDate())) {
                throw new IllegalArgumentException("The savings day can only move to a later date.");
            }
            long days = ChronoUnit.DAYS.between(today, next);
            if (days > 7) {
                goal.setMaturityReminderSent(false);
            }
            if (days > 1) {
                goal.setMaturityEveReminderSent(false);
            }
            goal.setMorningReminderSent(false);
            goal.setMaturityDate(next);
            changed = true;
        }

        if (!changed) {
            throw new IllegalArgumentException("Nothing to change.");
        }

        SavingsGoal saved = savingsGoalRepository.save(goal);
        savingsCacheService.evictUserSavingsCachesAfterCommit(userId);
        return saved;
    }

    /**
     * Moves envelope money into an open event. Callers already hold a transaction.
     * This method has no transaction of its own. Scheduled callers check the savings
     * first (savingsSweepSkipReason), so it does not fail inside their transaction.
     */
    public void sweepEnvelopeToSavings(Long userId, Long savingsGoalId, BigDecimal amount,
                                       String envelopeName, Long budgetId, Long envelopeId) {
        if (amount == null || amount.compareTo(BigDecimal.ZERO) <= 0) return;

        SavingsGoal goal = savingsGoalRepository.findByIdForUpdate(savingsGoalId)
                .orElseThrow(() -> new RuntimeException("Savings Goal not found"));

        if (!goal.getUser().getId().equals(userId)) {
            throw new SecurityException("Savings goal does not belong to this user.");
        }

        if (goal.getStatus() != SavingsStatus.ACTIVE) {
            throw new IllegalStateException("This savings is no longer open for new money.");
        }

        goal.setCurrentBalance(goal.getCurrentBalance().add(amount));
        savingsGoalRepository.save(goal);
        savingsCacheService.evictUserSavingsCachesAfterCommit(userId);

        TransactionLog log = new TransactionLog();
        log.setUserId(userId);
        log.setBudgetId(budgetId);
        log.setSourceEnvelopeId(envelopeId);
        log.setAmount(amount);
        log.setTransactionType(TransactionType.SAVINGS_DEPOSIT);
        log.setDescription("Swept from Budget Envelope: " + envelopeName);
        log.setSavingsGoalId(goal.getId());
        log.setStatus(TransactionStatus.COMPLETED);
        log.setReference("SWEEP-" + UUID.randomUUID().toString());
        log.setCreatedAt(LocalDateTime.now());
        transactionLogRepository.save(log);

        logger.info("Swept ₦{} from envelope '{}' (budget={}) into Savings Goal {}", amount, envelopeName, budgetId, savingsGoalId);

        notifyEvent(userId, goal.getId(), goal.getName(),
                String.format("₦%,.2f moved from your '%s' envelope into '%s'.",
                        amount, envelopeName, goal.getName()),
                NotificationType.SAVINGS_DEPOSIT);
        cheerNewMarks(userId, goal);
        savingsGoalRepository.save(goal);
    }

    @Transactional
    public List<SavingsGoal> getActiveSavingsForUser(Long userId) {
        var cached = savingsCacheService.getActiveSavings(userId);
        if (cached.isPresent()) {
            return cached.get();
        }

        reconcileMaturedGoals(userId);
        List<SavingsGoal> goals = savingsGoalRepository.findByUserIdAndStatusOrderByCreatedAtDesc(userId, SavingsStatus.ACTIVE);
        savingsCacheService.putActiveSavings(userId, goals);
        return goals;
    }

    @Transactional(rollbackFor = Exception.class)
    public SavingsGoal triggerEnvelopeSweep(String userEmail, Long envelopeId) {
        Envelope envelope = envelopeRepository.findByIdAndBudgetUserEmailForUpdate(envelopeId, userEmail)
                .orElseThrow(() -> new IllegalArgumentException("Envelope not found or does not belong to you."));

        Map<String, Object> conditions = envelope.getConditions();
        if (!"savings_sweep".equals(conditions.get("type"))) {
            throw new IllegalStateException("This envelope is not linked to a savings goal.");
        }

        Object goalIdObj = conditions.get("targetSavingsGoalId");
        if (goalIdObj == null) {
            throw new IllegalStateException("This envelope has no linked savings goal.");
        }
        Long savingsGoalId = ((Number) goalIdObj).longValue();

        BigDecimal amount = envelope.getTotalRemainingAmount();
        if (amount == null || amount.compareTo(BigDecimal.ZERO) <= 0) {
            throw new IllegalStateException("No funds available to sweep.");
        }

        User user = userRepository.findByEmail(userEmail)
                .orElseThrow(() -> new RuntimeException("User not found"));
        Long budgetId = envelope.getBudget().getId();

        sweepEnvelopeToSavings(user.getId(), savingsGoalId, amount, envelope.getName(), budgetId, envelopeId);

        envelope.setTotalRemainingAmount(BigDecimal.ZERO);
        envelope.setRemainingAmount(BigDecimal.ZERO);
        envelopeRepository.save(envelope);

        return savingsGoalRepository.findById(savingsGoalId)
                .orElseThrow(() -> new RuntimeException("Savings goal not found after sweep."));
    }

    @Transactional
    public List<SavingsGoal> getAllSavingsForUser(Long userId) {
        var cached = savingsCacheService.getAllSavings(userId);
        if (cached.isPresent()) {
            return cached.get();
        }

        reconcileMaturedGoals(userId);
        List<SavingsGoal> goals = savingsGoalRepository.findByUserIdOrderByCreatedAtDesc(userId);
        savingsCacheService.putAllSavings(userId, goals);
        return goals;
    }

    /** Full withdrawal — kept for existing callers; delegates to the amount-aware version. */
    @Transactional(rollbackFor = Exception.class)
    public SavingsGoal withdrawSavings(Long userId, Long savingsGoalId) {
        return withdrawSavings(userId, savingsGoalId, null);
    }

    /**
     * Withdraws from a MATURED pot to the wallet. {@code requestedAmount} null =
     * the full payout (original behavior). A partial amount leaves the pot
     * MATURED with the remainder still withdrawable; interest folds into the
     * balance on the first withdrawal (same math as the P2P path). The pot flips
     * to WITHDRAWN only when emptied.
     */
    @Transactional(rollbackFor = Exception.class)
    public SavingsGoal withdrawSavings(Long userId, Long savingsGoalId, BigDecimal requestedAmount) {
        transferOnce.claimMove(userId, new TransferOnceService.Intent(
                "SAVINGS_TO_WALLET", savingsGoalId, requestedAmount, null));

        SavingsGoal goal = savingsGoalRepository.findByIdForUpdate(savingsGoalId)
                .orElseThrow(() -> new IllegalArgumentException("Savings goal not found"));

        if (!goal.getUser().getId().equals(userId)) {
            throw new SecurityException("You do not have permission to withdraw this savings goal.");
        }

        if (goal.getStatus() != SavingsStatus.MATURED) {
            throw new IllegalStateException("Only matured savings goals can be withdrawn. Current status: " + goal.getStatus());
        }

        BigDecimal principal = goal.getCurrentBalance() != null ? goal.getCurrentBalance() : BigDecimal.ZERO;
        BigDecimal interest  = goal.getAccruedInterest() != null ? goal.getAccruedInterest() : BigDecimal.ZERO;
        BigDecimal available = principal.add(interest);

        BigDecimal amount = requestedAmount != null ? requestedAmount : available;
        boolean isFull = amount.compareTo(available) == 0;

        // Explicit partial requests must be positive; a FULL withdrawal of an
        // empty pot stays allowed — it simply closes the pot (original behavior).
        if (requestedAmount != null && requestedAmount.compareTo(BigDecimal.ZERO) <= 0) {
            throw new IllegalArgumentException("Withdrawal amount must be greater than zero.");
        }
        if (amount.compareTo(available) > 0) {
            throw new IllegalStateException(
                    String.format("Insufficient funds in this savings pot. Available: ₦%,.2f", available));
        }

        if (amount.compareTo(BigDecimal.ZERO) > 0) {
            String msg = isFull
                    ? String.format("Savings withdrawal: %s (₦%,.2f principal + ₦%,.2f interest)",
                            goal.getName(), principal, interest)
                    : String.format("Partial savings withdrawal: %s (₦%,.2f of ₦%,.2f)",
                            goal.getName(), amount, available);
            // Suppress the wallet-side deposit log: the SAVINGS_WITHDRAWAL entry
            // below is now the single user-visible record for this move, so we
            // don't want a duplicate WALLET_DEPOSIT for the same ₦ making it look
            // like the money doubled.
            walletService.fundWallet(userId, amount, msg, true);
        }

        TransactionLog log = new TransactionLog();
        log.setUserId(userId);
        log.setAmount(amount);
        log.setTransactionType(TransactionType.SAVINGS_WITHDRAWAL);
        log.setSavingsGoalId(goal.getId());
        log.setDescription((isFull ? "Withdrawal from matured savings: " : "Partial withdrawal from matured savings: ")
                + goal.getName());
        log.setStatus(TransactionStatus.COMPLETED);
        log.setReference("SAVE-OUT-" + UUID.randomUUID().toString());
        log.setCreatedAt(LocalDateTime.now());
        transactionLogRepository.save(log);

        // Interest folds into the balance on the first withdrawal; the pot stays
        // MATURED (still withdrawable) until it is actually empty.
        BigDecimal remaining = available.subtract(amount);
        goal.setAccruedInterest(BigDecimal.ZERO);
        goal.setCurrentBalance(remaining);
        if (remaining.compareTo(BigDecimal.ZERO) == 0) {
            goal.setStatus(SavingsStatus.WITHDRAWN);
        }
        SavingsGoal saved = savingsGoalRepository.save(goal);
        savingsCacheService.evictUserSavingsCachesAfterCommit(userId);

        logger.info("User {} withdrew ₦{} ({}) from savings goal {} ({})",
                userId, amount, isFull ? "full" : "partial", savingsGoalId, goal.getName());
        return saved;
    }

    /**
     * Early-breaks an ACTIVE savings pot during account closure: returns the
     * principal to the wallet and forfeits any accrued (unvested) bonus, then
     * marks the pot CANCELLED. This is the deliberate "I'm leaving" exception to
     * the maturity lock, used only by the account-deletion flow so a departing
     * user can always recover their principal — never the bonus. ACTIVE only:
     * MATURED pots go through withdrawSavings; anything else is a no-op.
     */
    @Transactional(rollbackFor = Exception.class)
    public SavingsGoal breakActiveSavingsToWallet(Long userId, Long savingsGoalId) {
        SavingsGoal goal = savingsGoalRepository.findByIdForUpdate(savingsGoalId)
                .orElseThrow(() -> new IllegalArgumentException("Savings goal not found"));

        if (!goal.getUser().getId().equals(userId)) {
            throw new SecurityException("You do not have permission to break this savings goal.");
        }
        if (goal.getStatus() != SavingsStatus.ACTIVE) {
            return goal; // only ACTIVE pots break early; others are handled elsewhere / no-op
        }

        BigDecimal principal = goal.getCurrentBalance() != null ? goal.getCurrentBalance() : BigDecimal.ZERO;
        BigDecimal forfeitedBonus = goal.getAccruedInterest() != null ? goal.getAccruedInterest() : BigDecimal.ZERO;

        if (principal.compareTo(BigDecimal.ZERO) > 0) {
            // Suppress the wallet-side deposit log (pass true) — the SAVINGS_WITHDRAWAL
            // entry below is the single user-visible record for this move.
            walletService.fundWallet(userId, principal,
                    "Early savings break on account closure: " + goal.getName(), true);

            TransactionLog log = new TransactionLog();
            log.setUserId(userId);
            log.setAmount(principal);
            log.setTransactionType(TransactionType.SAVINGS_WITHDRAWAL);
            log.setSavingsGoalId(goal.getId());
            log.setDescription("Early savings break on account closure: " + goal.getName()
                    + (forfeitedBonus.compareTo(BigDecimal.ZERO) > 0
                            ? String.format(" (₦%,.2f bonus forfeited)", forfeitedBonus) : ""));
            log.setStatus(TransactionStatus.COMPLETED);
            log.setReference("SAVE-BREAK-" + UUID.randomUUID());
            log.setCreatedAt(LocalDateTime.now());
            transactionLogRepository.save(log);
        }

        // Bonus is forfeited on an early break; principal has moved to the wallet.
        goal.setAccruedInterest(BigDecimal.ZERO);
        goal.setCurrentBalance(BigDecimal.ZERO);
        goal.setStatus(SavingsStatus.CANCELLED);
        SavingsGoal saved = savingsGoalRepository.save(goal);
        savingsCacheService.evictUserSavingsCachesAfterCommit(userId);

        logger.info("User {} early-broke ACTIVE savings goal {} ({}) on account closure — ₦{} principal to wallet, ₦{} bonus forfeited",
                userId, savingsGoalId, goal.getName(), principal, forfeitedBonus);
        return saved;
    }

    /**
     * P2P from a MATURED savings pot straight to another Wisemonie user.
     * Faithful adaptation of EnvelopeService.transferToMonieWiseUser with the
     * savings pot as the source instead of an envelope:
     * <ul>
     *   <li>Same PIN verification, recipient resolution and self-transfer guard.</li>
     *   <li>Same two money paths: Rubies-to-Rubies internal book transfer
     *       (recipient credited by the CR webhook — never here, to avoid the
     *       double-credit) or the internal DB-only ledger path.</li>
     *   <li>Partial sends allowed. Accrued interest is folded into the balance on
     *       the first send; when the pot empties it flips to WITHDRAWN.</li>
     * </ul>
     */
    /**
     * Savings pot to another Wisemonie user. Bank-backed transfers run in three steps so
     * no database connection is held while the bank answers:
     *   1. short transaction: checks, take the amount out of the pot, PENDING log;
     *   2. bank call, outside any transaction;
     *   3. short transaction: settle (COMPLETED) or put the money back (FAILED).
     * Internal-only transfers need no bank and finish in step 1. When the bank's answer is lost the
     * money stays taken until {@link ProcessingTransferRecoveryScheduler} knows what happened.
     */
    public SentFromSavings transferSavingsToUser(Long userId, Long savingsGoalId,
                                                 SavingsP2PTransferRequest request) {
        Object started = savingsTx().execute(status -> startSavingsP2P(userId, savingsGoalId, request));
        if (started instanceof SavingsGoal done) {
            return new SentFromSavings(done, false); // internal transfer, already complete
        }
        PendingSavingsP2P pending = (PendingSavingsP2P) started;

        logger.info("[P2P-SAVINGS-RUBIES] Initiating internal transfer ref={} from={} to={} amount={}",
                pending.reference(), pending.senderWalletRef(), pending.recipientWalletRef(), pending.amount());

        String providerReference;
        try {
            PaymentGateway gateway = paymentGatewayResolver.resolveByProviderName(RubiesGateway.PROVIDER_NAME);
            providerReference = gateway.initiateTransferWithContext(
                    pending.senderWalletRef(),
                    pending.senderName(),
                    RUBIES_BANK_CODE,
                    RUBIES_BANK_NAME,
                    pending.recipientWalletRef(),
                    pending.recipientName(),
                    pending.amount(),
                    pending.reference(),
                    "Wisemonie P2P (savings): " + pending.senderName() + " to " + pending.recipientName()
            );
        } catch (TransferOutcomeUnknownException unknown) {
            logger.error("[P2P-SAVINGS-RUBIES] The bank's answer was lost, the money stays held: ref={} cause={}",
                    pending.reference(), unknown.getMessage());
            transferFollowUps.scheduleImmediateRecovery(pending.pendingLogRef(), null);
            return new SentFromSavings(pending.pot(), true);
        } catch (RuntimeException ex) {
            savingsTx().executeWithoutResult(status -> failSavingsP2P(pending, ex.getMessage()));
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

        logger.info("[P2P-SAVINGS-RUBIES] Transfer accepted: ref={} sessionId={}", pending.reference(), providerReference);
        SavingsGoal saved;
        try {
            saved = savingsTx().execute(status -> completeSavingsP2P(pending, providerReference));
        } catch (RuntimeException ours) {
            // The bank has paid, so this is our problem and never a refund. The follow-up finishes it.
            logger.error("[P2P-SAVINGS-RUBIES] Sent, but the result was not saved: ref={} sessionId={}",
                    pending.reference(), providerReference, ours);
            transferFollowUps.scheduleImmediateRecovery(pending.pendingLogRef(), null);
            return new SentFromSavings(pending.pot(), true);
        }
        try {
            beneficiaryService.addBeneficiary(pending.senderId(), pending.recipientEmail(), pending.recipientName());
        } catch (Exception e) {
            // Beneficiary bookkeeping must never fail the transfer.
        }
        return new SentFromSavings(saved, false);
    }

    /** @param processing true when we do not know yet whether the bank paid; the money is held until we do */
    public record SentFromSavings(SavingsGoal pot, boolean processing) {
    }

    /**
     * What steps 2 and 3 need from step 1. Plain values only, no database objects. The one exception is
     * {@code pot}: how it looked after step 1, to show to the sender and never to save.
     */
    record PendingSavingsP2P(Long logId, Long senderId, Long recipientId, String recipientEmail, Long goalId,
                             String goalName, BigDecimal amount, BigDecimal remaining,
                             SavingsStatus statusBefore, String reference,
                             String senderWalletRef, String recipientWalletRef,
                             String senderName, String recipientName, String description,
                             LocalDateTime createdAt, SavingsGoal pot) {
        static final String LOG_PREFIX = "P2P-RB-SV-DB-";

        String pendingLogRef() { return LOG_PREFIX + reference; }
    }

    /**
     * The bank's answer came late: finish a transfer to a friend that was left open. The sender is told,
     * because they last saw "processing". Does nothing when it was finished in the meantime.
     */
    @Transactional
    public void settleLateSavingsP2P(Long logId, boolean paid, String providerReference, String reason) {
        TransactionLog debit = transactionLogRepository.findByIdForUpdate(logId).orElseThrow();
        if (debit.getStatus() != TransactionStatus.PENDING) {
            return;
        }
        if (debit.getSavingsGoalId() == null) {
            // Written by a version that did not note the pot. An admin was told by the watch for these.
            logger.error("[P2P-SAVINGS-RUBIES] {} is {} but does not say which pot it came from; close it by hand",
                    debit.getReference(), paid ? "paid" : "not paid");
            return;
        }
        SavingsGoal goal = savingsGoalRepository.findById(debit.getSavingsGoalId())
                .orElseThrow(() -> new EntityNotFoundException("Savings goal not found"));
        PendingSavingsP2P p = new PendingSavingsP2P(
                debit.getId(), debit.getUserId(), debit.getCounterpartyUserId(), null, goal.getId(), goal.getName(),
                debit.getAmount().abs(), goal.getCurrentBalance() != null ? goal.getCurrentBalance() : BigDecimal.ZERO,
                SavingsStatus.MATURED, // only a matured pot can send
                debit.getReference().substring(PendingSavingsP2P.LOG_PREFIX.length()), null, null,
                walletService.resolveDisplayNameByUserId(debit.getUserId()),
                walletService.resolveDisplayNameByUserId(debit.getCounterpartyUserId()),
                debit.getDescription(), debit.getCreatedAt(), null);
        if (paid) {
            completeSavingsP2P(p, providerReference); // tells the sender itself
            return;
        }
        failSavingsP2P(p, reason);
        notificationService.sendNotification(
                p.senderId().toString(),
                String.format("Your transfer of ₦%,.2f to %s didn't go through. The money is back in your savings '%s'.",
                        p.amount(), p.recipientName(), p.goalName()),
                NotificationType.EXTERNAL_TRANSFER,
                null, null, "VIEW_SAVINGS", "/savings/" + p.goalId());
    }

    /** Step 1. Returns the saved goal when no bank call is needed, else the pending transfer. */
    Object startSavingsP2P(Long userId, Long savingsGoalId, SavingsP2PTransferRequest request) {
        BigDecimal amount = request.getAmount();
        if (amount == null || amount.compareTo(BigDecimal.ZERO) <= 0) {
            throw new IllegalArgumentException("Amount must be positive");
        }

        TransferOnceService.Claim claim = transferOnce.claim(userId, new TransferOnceService.Intent(
                "SAVINGS_TO_FRIEND", savingsGoalId, amount, request.getRecipientIdentity()));

        User sender = userRepository.findById(userId)
                .orElseThrow(() -> new EntityNotFoundException("User not found"));

        if (request.getTransactionPin() == null || request.getTransactionPin().isBlank()) {
            throw new IllegalArgumentException("Transaction PIN is required");
        }
        if (!userService.verifyTransactionPin(sender, request.getTransactionPin())) {
            throw new IllegalArgumentException("Invalid transaction PIN");
        }
        checkOutflow(sender.getId(), amount, com.moniewise.moniewise_backend.aml.OutflowGuard.Channel.SAVINGS_TO_USER);

        User recipient = userService.findByEmailOrPhone(request.getRecipientIdentity())
                .orElseThrow(() -> new EntityNotFoundException("Recipient not found"));

        if (sender.getId().equals(recipient.getId())) {
            throw new IllegalArgumentException("You cannot transfer to yourself.");
        }

        SavingsGoal goal = savingsGoalRepository.findByIdForUpdate(savingsGoalId)
                .orElseThrow(() -> new EntityNotFoundException("Savings goal not found"));

        if (!goal.getUser().getId().equals(userId)) {
            throw new SecurityException("You do not have permission to withdraw this savings goal.");
        }
        if (goal.getStatus() != SavingsStatus.MATURED) {
            throw new IllegalStateException(
                    "Only matured savings can be sent to a friend. Current status: " + goal.getStatus());
        }

        BigDecimal principal = goal.getCurrentBalance() != null ? goal.getCurrentBalance() : BigDecimal.ZERO;
        BigDecimal interest  = goal.getAccruedInterest() != null ? goal.getAccruedInterest() : BigDecimal.ZERO;
        BigDecimal available = principal.add(interest);

        if (amount.compareTo(available) > 0) {
            throw new IllegalStateException(
                    String.format("Insufficient funds in this savings pot. Available: ₦%,.2f", available));
        }

        String senderName    = walletService.resolveDisplayName(sender);
        String recipientName = walletService.resolveDisplayName(recipient);
        boolean providerBackedP2p = shouldUseProviderBackedP2p(sender, recipient);

        if (!providerBackedP2p) {
            walletService.fundWallet(recipient.getId(), amount, null, true);
        }

        // Debit the pot: interest folds into the balance on the first send;
        // an emptied pot flips to WITHDRAWN (same terminal state as withdraw).
        // On the bank path this happens before the bank call so the money cannot be
        // sent twice; a refused transfer puts it back (failSavingsP2P).
        SavingsStatus statusBefore = goal.getStatus();
        BigDecimal remaining = available.subtract(amount);
        goal.setAccruedInterest(BigDecimal.ZERO);
        goal.setCurrentBalance(remaining);
        if (remaining.compareTo(BigDecimal.ZERO) == 0) {
            goal.setStatus(SavingsStatus.WITHDRAWN);
        }
        SavingsGoal saved = savingsGoalRepository.save(goal);
        savingsCacheService.evictUserSavingsCachesAfterCommit(userId);

        String description = request.getNote() != null && !request.getNote().isBlank()
                ? request.getNote()
                : "Sent to " + recipientName + " from savings: " + goal.getName();
        LocalDateTime now = LocalDateTime.now();

        if (providerBackedP2p) {
            Wallet senderWallet    = walletService.getWalletByUserId(sender.getId());
            Wallet recipientWallet = walletService.getWalletByUserId(recipient.getId());
            String reference = "P2P-RB-SV-" + sender.getId() + "-" + System.currentTimeMillis();
            TransactionLog debit = transactionLogRepository.save(TransactionLog.builder()
                    .userId(sender.getId())
                    .counterpartyUserId(recipient.getId())
                    .savingsGoalId(goal.getId())
                    .amount(amount.negate())
                    .fee(BigDecimal.ZERO)
                    .transactionType(TransactionType.SAVINGS_WITHDRAWAL)
                    .status(TransactionStatus.PENDING)
                    .reference(PendingSavingsP2P.LOG_PREFIX + reference)
                    .providerName(RubiesGateway.PROVIDER_NAME)
                    .description(description)
                    .createdAt(now)
                    .build());
            transferOnce.link(claim, debit.getId());
            return new PendingSavingsP2P(
                    debit.getId(), sender.getId(), recipient.getId(), recipient.getEmail(), goal.getId(), goal.getName(),
                    amount, remaining, statusBefore, reference,
                    senderWallet.getProviderWalletRef(), recipientWallet.getProviderWalletRef(),
                    senderName, recipientName, description, now, saved);
        }

        String baseRef = recipient.getId() + "-" + System.currentTimeMillis();
        TransactionLog sent = writeSavingsP2PLogs(sender.getId(), recipient.getId(), amount,
                "P2P-SV-DB-" + baseRef, "P2P-SV-CR-" + baseRef, null, null, description, senderName, now, true);
        transferOnce.link(claim, sent.getId());
        notifySavingsP2P(sender.getId(), recipient.getId(), goal.getId(), goal.getName(), amount, remaining,
                senderName, recipientName, false);
        try {
            beneficiaryService.addBeneficiary(sender.getId(), recipient.getEmail(), recipientName);
        } catch (Exception e) {
            // Beneficiary bookkeeping must never fail the transfer.
        }
        logger.info("User {} sent ₦{} from savings goal {} ({}) to user {}",
                userId, amount, savingsGoalId, goal.getName(), recipient.getId());
        return saved;
    }

    /** Step 3, bank accepted: settle the logs and tell the sender. */
    SavingsGoal completeSavingsP2P(PendingSavingsP2P p, String providerReference) {
        TransactionLog debit = transactionLogRepository.findByIdForUpdate(p.logId())
                .orElseThrow(() -> new IllegalStateException("Pending transfer log missing: " + p.pendingLogRef()));
        SavingsGoal goal = savingsGoalRepository.findById(p.goalId())
                .orElseThrow(() -> new EntityNotFoundException("Savings goal not found"));
        if (debit.getStatus() != TransactionStatus.PENDING) {
            return goal; // already settled
        }
        // Same references as before the split, now that the bank's session id is known.
        String baseRef = providerReference != null && !providerReference.isBlank()
                ? providerReference : p.reference();
        debit.setStatus(TransactionStatus.COMPLETED);
        debit.setReference("P2P-RB-SV-DB-" + baseRef);
        debit.setProviderReference(providerReference);
        transactionLogRepository.save(debit);

        // DO NOT credit the recipient here — the Rubies CR webhook does it.
        writeSavingsP2PLogs(p.senderId(), p.recipientId(), p.amount(), null, "P2P-RB-SV-CR-" + baseRef,
                RubiesGateway.PROVIDER_NAME, providerReference, p.description(), p.senderName(), p.createdAt(), false);
        notifySavingsP2P(p.senderId(), p.recipientId(), p.goalId(), p.goalName(), p.amount(), p.remaining(),
                p.senderName(), p.recipientName(), true);
        savingsCacheService.evictUserSavingsCachesAfterCommit(p.senderId());
        logger.info("User {} sent ₦{} from savings goal {} ({}) to user {}",
                p.senderId(), p.amount(), p.goalId(), p.goalName(), p.recipientId());
        return goal;
    }

    /** Step 3, bank refused: put the money back in the pot and mark the log FAILED. */
    void failSavingsP2P(PendingSavingsP2P p, String reason) {
        TransactionLog debit = transactionLogRepository.findByIdForUpdate(p.logId())
                .orElseThrow(() -> new IllegalStateException("Pending transfer log missing: " + p.pendingLogRef()));
        if (debit.getStatus() != TransactionStatus.PENDING) {
            return; // already settled; never refund twice
        }
        SavingsGoal goal = savingsGoalRepository.findByIdForUpdate(p.goalId())
                .orElseThrow(() -> new EntityNotFoundException("Savings goal not found"));
        BigDecimal balance = goal.getCurrentBalance() != null ? goal.getCurrentBalance() : BigDecimal.ZERO;
        goal.setCurrentBalance(balance.add(p.amount()));
        if (goal.getStatus() == SavingsStatus.WITHDRAWN && p.statusBefore() != SavingsStatus.WITHDRAWN) {
            goal.setStatus(p.statusBefore()); // the pot closed only because of this transfer
        }
        savingsGoalRepository.save(goal);
        debit.setStatus(TransactionStatus.FAILED);
        debit.setDescription(p.description() + " | Failed, returned to savings");
        transactionLogRepository.save(debit);
        savingsCacheService.evictUserSavingsCachesAfterCommit(p.senderId());
        logger.warn("[P2P-SAVINGS-RUBIES] Not paid, ₦{} returned to goal {}. reason={}",
                p.amount(), p.goalId(), reason);
    }

    /** Returns the sender's row, or null when it was not asked for. */
    private TransactionLog writeSavingsP2PLogs(Long senderId, Long recipientId, BigDecimal amount,
                                               String debitRef, String creditRef,
                                               String providerName, String providerReference,
                                               String description, String senderName, LocalDateTime now,
                                               boolean includeDebit) {
        TransactionLog debit = null;
        if (includeDebit) {
            debit = transactionLogRepository.save(TransactionLog.builder()
                    .userId(senderId)
                    .counterpartyUserId(recipientId)
                    .amount(amount.negate())
                    .fee(BigDecimal.ZERO)
                    .transactionType(TransactionType.SAVINGS_WITHDRAWAL)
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
                .transactionType(TransactionType.USER_TO_USER)
                .status(TransactionStatus.COMPLETED)
                .reference(creditRef)
                .providerName(providerName)
                .providerReference(providerReference)
                .description("Received from " + senderName)
                .createdAt(now)
                .build());
        return debit;
    }

    private void notifySavingsP2P(Long senderId, Long recipientId, Long goalId, String goalName,
                                  BigDecimal amount, BigDecimal remaining,
                                  String senderName, String recipientName, boolean providerBacked) {
        // Sender notification (outbox — commits atomically with this step).
        notificationService.sendNotification(
                senderId.toString(),
                String.format("You sent ₦%,.2f to %s from your savings '%s'.%s",
                        amount, recipientName, goalName,
                        remaining.compareTo(BigDecimal.ZERO) > 0
                                ? String.format(" ₦%,.2f left in the pot.", remaining)
                                : " The pot is now closed."),
                NotificationType.EXTERNAL_TRANSFER,
                null,
                null,
                "VIEW_SAVINGS",
                "/savings/" + goalId
        );
        // Recipient notification — only on the internal path; Rubies P2P recipient
        // alerts are sent by the CR webhook after the balance is actually credited.
        if (!providerBacked) {
            notificationService.sendNotification(
                    recipientId.toString(),
                    String.format("%s sent you ₦%,.2f.", senderName, amount),
                    NotificationType.WALLET_DEPOSIT,
                    null,
                    null,
                    "VIEW_WALLET",
                    "/dashboard"
            );
        }
    }

    private org.springframework.transaction.support.TransactionTemplate savingsTransactionTemplate;

    @org.springframework.beans.factory.annotation.Autowired
    void setTransactionManager(org.springframework.transaction.PlatformTransactionManager transactionManager) {
        this.savingsTransactionTemplate = new org.springframework.transaction.support.TransactionTemplate(transactionManager);
    }

    private org.springframework.transaction.support.TransactionTemplate savingsTx() {
        if (savingsTransactionTemplate == null) {
            throw new IllegalStateException("Transaction manager not set");
        }
        return savingsTransactionTemplate;
    }

    /** Rubies-to-Rubies pairs use the provider-backed book transfer; anything else falls back to the internal ledger path. */
    private boolean shouldUseProviderBackedP2p(User sender, User recipient) {
        try {
            Wallet senderWallet    = walletService.getWalletByUserId(sender.getId());
            Wallet recipientWallet = walletService.getWalletByUserId(recipient.getId());
            return senderWallet    != null
                && recipientWallet != null
                && RubiesGateway.PROVIDER_NAME.equalsIgnoreCase(senderWallet.getProviderName())
                && RubiesGateway.PROVIDER_NAME.equalsIgnoreCase(recipientWallet.getProviderName());
        } catch (Exception e) {
            logger.warn("[P2P-SAVINGS] Could not determine provider-backed eligibility — falling back to internal path: {}",
                    e.getMessage());
            return false;
        }
    }

    /**
     * Send money from a MATURED savings pot straight to an external bank account.
     *
     * <p>This deliberately does NOT touch the envelope external-transfer rail.
     * The money goes through the wallet (the pot's funds physically live there) and
     * {@link WalletService#processWithdrawal} does the rest: it verifies the PIN,
     * re-verifies the destination account name with the bank, quotes fees, and
     * runs the proven settlement/reversal lifecycle.
     *
     * <p>Safety: the pot and the wallet change in the same short transaction that writes
     * the withdrawal down, and the bank is asked after it. If the bank refuses at once the
     * money goes back into the pot. If it fails later, the existing withdrawal reversal
     * returns the funds to the wallet — never lost. Do not wrap this in a transaction:
     * one that fails at the end would put the money back after the bank had paid.
     *
     * <p>Matured-only; partial allowed; the pot flips to WITHDRAWN when emptied.
     * {@code request} is the same WithdrawalRequest the wallet endpoint uses
     * (amount + inline destination bank + PIN).
     */
    public SentFromSavings transferSavingsToBank(Long userId, Long savingsGoalId, WithdrawalRequest request) {
        BigDecimal amount = request.getAmount();
        if (amount == null || amount.compareTo(BigDecimal.ZERO) <= 0) {
            throw new IllegalArgumentException("Amount must be positive");
        }

        BigDecimal flatFee = savingsBankTransferFee(amount);
        BigDecimal nipFee  = markupCalculatorService.calculateNipFee(amount);
        BigDecimal revenue = flatFee.subtract(nipFee).max(BigDecimal.ZERO);

        // revenue goes to Moniewise; nipFee is auto-deducted by Rubies.
        PotMoney money = new PotMoney(userId, savingsGoalId, amount, flatFee);
        Withdrawal sent = walletService.processWithdrawal(userId, request, revenue, nipFee, money);

        logger.info("User {} sent ₦{} (fee ₦{}) from savings goal {} ({}) to external bank {} / {}",
                userId, amount, flatFee, savingsGoalId, money.pot.getName(),
                request.getBankCode(), request.getAccountNumber());
        return new SentFromSavings(money.pot, WalletService.isUnanswered(sent));
    }

    /** A matured pot that pays for a bank transfer: the amount and the flat fee. */
    private final class PotMoney implements WalletService.MoneySource {
        private final Long userId;
        private final Long goalId;
        private final BigDecimal flatFee;
        private final BigDecimal total;
        /** How the pot looked after the money left it, to show to the customer. */
        private SavingsGoal pot;

        PotMoney(Long userId, Long goalId, BigDecimal amount, BigDecimal flatFee) {
            this.userId = userId;
            this.goalId = goalId;
            this.flatFee = flatFee;
            this.total = amount.add(flatFee);
        }

        @Override
        public Long id() {
            return goalId;
        }

        @Override
        public BigDecimal feesPaid() {
            return flatFee;
        }

        @Override
        public void check() {
            savingsTx().executeWithoutResult(status -> whatIsLeftOf(savingsGoalRepository.findById(goalId)));
        }

        @Override
        public void moveToWallet() {
            Optional<SavingsGoal> locked = savingsGoalRepository.findByIdForUpdate(goalId);
            BigDecimal remaining = whatIsLeftOf(locked);
            SavingsGoal goal = locked.orElseThrow();
            // Interest folds into the balance on the first exit; emptying the pot closes it.
            goal.setAccruedInterest(BigDecimal.ZERO);
            goal.setCurrentBalance(remaining);
            if (remaining.compareTo(BigDecimal.ZERO) == 0) {
                goal.setStatus(SavingsStatus.WITHDRAWN);
            }
            pot = savingsGoalRepository.save(goal);
            savingsCacheService.evictUserSavingsCachesAfterCommit(userId);
            walletService.fundWallet(userId, total, "Savings withdrawal to bank: " + goal.getName(), true);
        }

        @Override
        public void lock() {
            savingsGoalRepository.findByIdForUpdate(goalId);
        }

        @Override
        public void takeBack() {
            walletService.debitWalletForWithdrawal(userId, total, "return this money to your savings");
            SavingsGoal goal = savingsGoalRepository.findByIdForUpdate(goalId).orElseThrow();
            goal.setCurrentBalance(goal.getCurrentBalance().add(total));
            if (goal.getStatus() == SavingsStatus.WITHDRAWN) {
                goal.setStatus(SavingsStatus.MATURED); // the pot closed only because of this transfer
            }
            savingsGoalRepository.save(goal);
            savingsCacheService.evictUserSavingsCachesAfterCommit(userId);
        }

        /** Throws when the pot cannot pay, else what stays in it. */
        private BigDecimal whatIsLeftOf(Optional<SavingsGoal> found) {
            SavingsGoal goal = found.orElseThrow(() -> new EntityNotFoundException("Savings goal not found"));
            if (!goal.getUser().getId().equals(userId)) {
                throw new SecurityException("You do not have permission to withdraw this savings goal.");
            }
            if (goal.getStatus() != SavingsStatus.MATURED) {
                throw new IllegalStateException(
                        "Only matured savings can be sent to a bank. Current status: " + goal.getStatus());
            }
            BigDecimal principal = goal.getCurrentBalance() != null ? goal.getCurrentBalance() : BigDecimal.ZERO;
            BigDecimal interest  = goal.getAccruedInterest() != null ? goal.getAccruedInterest() : BigDecimal.ZERO;
            BigDecimal available = principal.add(interest);
            if (total.compareTo(available) > 0) {
                BigDecimal maxSendable = available.subtract(flatFee).max(BigDecimal.ZERO);
                throw new IllegalStateException(
                        String.format("Insufficient funds. Transfer fee ₦%,.2f · Max sendable ₦%,.2f",
                                flatFee, maxSendable));
            }
            return available.subtract(total);
        }
    }

    public static BigDecimal savingsBankTransferFee(BigDecimal amount) {
        return amount.compareTo(SAVINGS_BANK_FEE_THRESHOLD) < 0
                ? SAVINGS_BANK_FEE_UNDER_50K
                : SAVINGS_BANK_FEE_50K_AND_ABOVE;
    }

    /**
     * Phase 4: Manual "Ad-Hoc" Top-Up directly from Wallet
     */
    @Transactional(rollbackFor = Exception.class)
    public SavingsGoal manualTopUp(Long userId, Long savingsGoalId, BigDecimal amount) {
        if (amount == null || amount.compareTo(BigDecimal.ZERO) <= 0) {
            throw new IllegalArgumentException("Top-up amount must be greater than zero.");
        }
        transferOnce.claimMove(userId, new TransferOnceService.Intent(
                "WALLET_TO_SAVINGS", savingsGoalId, amount, null));

        SavingsGoal preview = savingsGoalRepository.findById(savingsGoalId)
                .orElseThrow(() -> new IllegalArgumentException("Savings Goal not found"));
        if (preview.getUser() == null || preview.getUser().getId() == null
                || !preview.getUser().getId().equals(userId)) {
            throw new SecurityException("You do not have permission to fund this savings goal.");
        }
        if (preview.getStatus() != SavingsStatus.ACTIVE) {
            throw new IllegalStateException("This savings is no longer open for new money.");
        }

        // Debit the wallet before locking the event. The wallet is locked first
        // everywhere else money leaves it, and this whole method rolls back together.
        walletService.debitWalletForWithdrawal(userId, amount, "top up this savings");

        SavingsGoal goal = savingsGoalRepository.findByIdForUpdate(savingsGoalId)
                .orElseThrow(() -> new IllegalArgumentException("Savings Goal not found"));
        if (goal.getUser() == null || goal.getUser().getId() == null
                || !goal.getUser().getId().equals(userId)) {
            throw new SecurityException("You do not have permission to fund this savings goal.");
        }
        if (goal.getStatus() != SavingsStatus.ACTIVE) {
            throw new IllegalStateException("This savings is no longer open for new money.");
        }

        goal.setCurrentBalance(goal.getCurrentBalance().add(amount));
        countTowardStreak(goal);
        SavingsGoal updatedGoal = savingsGoalRepository.save(goal);
        savingsCacheService.evictUserSavingsCachesAfterCommit(userId);
        savingsProjectionWebSocketService.sendTopUpProjectionAfterCommit(
                goal.getUser().getEmail(),
                userId,
                updatedGoal,
                amount
        );

        // 3. Log the transaction
        TransactionLog log = new TransactionLog();
        log.setUserId(userId);
        log.setAmount(amount);
        log.setTransactionType(TransactionType.SAVINGS_DEPOSIT);
        log.setDescription("Manual top-up to Savings: " + goal.getName());
        log.setSavingsGoalId(goal.getId());
        log.setStatus(TransactionStatus.COMPLETED);
        log.setReference("SAVE-TOPUP-" + UUID.randomUUID().toString());
        log.setCreatedAt(LocalDateTime.now());
        transactionLogRepository.save(log);

        logger.info("User {} manually topped up ₦{} into Savings Goal {}", userId, amount, savingsGoalId);

        // 4. Push: money added to the pot from the wallet.
        notifyEvent(userId, goal.getId(), goal.getName(),
                String.format("₦%,.2f added to '%s'. It stays locked until the day.",
                        amount, goal.getName()),
                NotificationType.SAVINGS_DEPOSIT);

        cheerNewMarks(userId, updatedGoal);
        updatedGoal = savingsGoalRepository.save(updatedGoal);

        // 5. Celebrate hitting the target.
        if (updatedGoal.getCurrentBalance().compareTo(updatedGoal.getTargetAmount()) >= 0) {
            logger.info("🎉 User {} just hit their savings target for {}!", userId, goal.getName());
            notifyEvent(userId, goal.getId(), goal.getName(),
                    String.format("You reached the ₦%,.2f amount for '%s'. The money stays locked until the day.",
                            updatedGoal.getTargetAmount(), goal.getName()),
                    NotificationType.GOAL_ACHIEVED);
        }

        return updatedGoal;
    }

    // ------------------------------------------------------------------
    // Reminders, streak, cheers, history
    // ------------------------------------------------------------------

    private void applyNudgeChoices(SavingsGoal goal, String every, Integer day, BigDecimal amount,
                                   List<Integer> cheerMarks) {
        String e = SavingsNudgeRules.normalEvery(every);
        String problem = SavingsNudgeRules.rejection(e, day, amount);
        if (problem != null) {
            throw new IllegalArgumentException(problem);
        }
        if (e != null) {
            goal.setRemindEvery(e);
            boolean none = SavingsNudgeRules.NONE.equals(e);
            goal.setRemindDay(none ? null : day);
            goal.setRemindAmount(none ? null : amount);
            if (!none) {
                // The day reminders are chosen counts as reminded: no "saving day" push minutes later.
                goal.setLastSaveReminderDate(LocalDate.now(ZoneId.of("Africa/Lagos")));
            }
        }
        if (cheerMarks != null) {
            String marks = cheerMarks.stream()
                    .filter(SavingsNudgeRules.CHEER_MARKS::contains)
                    .distinct().sorted()
                    .map(String::valueOf)
                    .collect(java.util.stream.Collectors.joining(","));
            goal.setCheerMarks(marks);
        }
    }

    private void countTowardStreak(SavingsGoal goal) {
        LocalDate today = LocalDate.now(ZoneId.of("Africa/Lagos"));
        LocalDate start = goal.getStartDate() != null ? goal.getStartDate() : today;
        long period = SavingsNudgeRules.period(goal.getRemindEvery(), start, today);
        goal.setStreakCount(SavingsNudgeRules.streakAfterSave(goal.getStreakCount(), goal.getStreakPeriod(), period));
        goal.setStreakPeriod(period);
    }

    private void cheerNewMarks(Long userId, SavingsGoal goal) {
        java.util.Set<Integer> chosen = new java.util.HashSet<>();
        if (goal.getCheerMarks() != null) {
            for (String part : goal.getCheerMarks().split(",")) {
                if (!part.isBlank()) {
                    chosen.add(Integer.parseInt(part.trim()));
                }
            }
        }
        for (int mark : SavingsNudgeRules.newMarks(chosen, goal.getCheeredUpTo(),
                goal.getCurrentBalance(), goal.getTargetAmount())) {
            notificationService.sendTitledNotification(
                    userId.toString(),
                    SavingsNudgeRules.cheerTitle(mark, goal.getName()),
                    "You have " + ReleaseCopy.naira(goal.getCurrentBalance()) + " of "
                            + ReleaseCopy.naira(goal.getTargetAmount()) + ". Keep going.",
                    NotificationType.SAVINGS_DEPOSIT,
                    "VIEW_SAVINGS", "/savings/" + goal.getId());
        }
        goal.setCheeredUpTo(SavingsNudgeRules.reachedUpTo(goal.getCheeredUpTo(),
                goal.getCurrentBalance(), goal.getTargetAmount()));
    }

    /** Money in and out of one savings, newest first. Older rows without a savings link are found by their words. */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> history(Long userId, Long savingsGoalId) {
        SavingsGoal goal = savingsGoalRepository.findById(savingsGoalId)
                .orElseThrow(() -> new IllegalArgumentException("Savings not found."));
        if (goal.getUser() == null || !userId.equals(goal.getUser().getId())) {
            throw new IllegalArgumentException("Savings not found.");
        }
        String n = goal.getName();
        List<String> oldWords = List.of("Funded savings: " + n, "Manual top-up to Savings: " + n,
                "Withdrawal from matured savings: " + n, "Partial withdrawal from matured savings: " + n);
        List<Map<String, Object>> out = new java.util.ArrayList<>();
        for (TransactionLog log : transactionLogRepository.findSavingsHistory(userId, savingsGoalId, oldWords)) {
            Map<String, Object> row = new java.util.LinkedHashMap<>();
            String d = log.getDescription() == null ? "" : log.getDescription();
            boolean in = log.getTransactionType() == TransactionType.SAVINGS_DEPOSIT;
            row.put("id", log.getId());
            row.put("at", log.getCreatedAt());
            row.put("amount", log.getAmount() == null ? BigDecimal.ZERO : log.getAmount().abs());
            row.put("direction", in ? "IN" : "OUT");
            row.put("label", d.startsWith("Swept from Budget Envelope: ")
                    ? "From your budget: " + d.substring("Swept from Budget Envelope: ".length())
                    : d.startsWith("Funded savings") ? "Started with"
                    : d.startsWith("Manual top-up") ? "Top up"
                    : in ? "Money in" : "Money out");
            out.add(row);
        }
        return out;
    }
}
