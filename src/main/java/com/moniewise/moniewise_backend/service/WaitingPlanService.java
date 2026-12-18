package com.moniewise.moniewise_backend.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.moniewise.moniewise_backend.dto.request.BudgetRequest;
import com.moniewise.moniewise_backend.dto.response.BudgetResponse;
import com.moniewise.moniewise_backend.entity.OutboxEvent;
import com.moniewise.moniewise_backend.entity.User;
import com.moniewise.moniewise_backend.entity.WaitingPlan;
import com.moniewise.moniewise_backend.enums.NotificationType;
import com.moniewise.moniewise_backend.exception.InsufficientFundsException;
import com.moniewise.moniewise_backend.repository.OutboxEventRepository;
import com.moniewise.moniewise_backend.repository.UserRepository;
import com.moniewise.moniewise_backend.repository.WaitingPlanRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Plans that wait for money. The plan is saved with nothing taken from the
 * wallet. When the wallet covers it, the budget is made the normal way
 * (BudgetService.createBudget), even when the app is closed, and the user is
 * told "Your plan has started". Until then nothing starts: a short transfer
 * only lowers the "₦X more to start your plan" figure.
 *
 * Methods here hold no transaction of their own, so createBudget runs in its
 * own and a failure there never half-saves a plan.
 */
@Service
public class WaitingPlanService {

    private static final Logger logger = LoggerFactory.getLogger(WaitingPlanService.class);
    private static final ZoneId LAGOS = ZoneId.of("Africa/Lagos");
    /** One reminder, this long after the plan is saved, if it has not started. */
    static final long REMIND_AFTER_MINUTES = 60;
    /** A start that has not finished in this time is looked at again. */
    static final long STUCK_AFTER_MINUTES = 10;

    private final WaitingPlanRepository plans;
    private final UserRepository users;
    private final BudgetService budgetService;
    private final OutboxEventRepository outbox;
    private final ObjectMapper objectMapper;
    private final org.springframework.jdbc.core.JdbcTemplate jdbc;
    private final AtomicBoolean running = new AtomicBoolean(false);

    public WaitingPlanService(WaitingPlanRepository plans, UserRepository users, BudgetService budgetService,
                              OutboxEventRepository outbox, ObjectMapper objectMapper,
                              org.springframework.jdbc.core.JdbcTemplate jdbc) {
        this.plans = plans;
        this.users = users;
        this.budgetService = budgetService;
        this.outbox = outbox;
        this.objectMapper = objectMapper;
        this.jdbc = jdbc;
    }

    // ------------------------------------------------------------------
    // What the app calls
    // ------------------------------------------------------------------

    /**
     * Starts the plan now when the wallet covers it; otherwise saves it to wait.
     * A new waiting plan replaces the old one: one plan waits at a time.
     */
    public Map<String, Object> save(BudgetRequest request, String email) {
        User user = user(email);
        Map<String, Object> funding = budgetService.previewBudgetFunding(request, email); // checks the plan
        if (Boolean.TRUE.equals(funding.get("canCreateBudget"))) {
            BudgetResponse budget = budgetService.createBudget(request, email);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("status", WaitingPlan.STARTED);
            out.put("budgetId", budget.getId());
            out.put("budget", budget);
            return out;
        }
        LocalDateTime now = now();
        for (WaitingPlan old : plans.findByUserIdAndStatus(user.getId(), WaitingPlan.WAITING)) {
            old.setStatus(WaitingPlan.CANCELLED);
            old.setUpdatedAt(now);
            plans.save(old);
        }
        WaitingPlan plan = new WaitingPlan();
        plan.setUserId(user.getId());
        plan.setRequest(toMap(request));
        plan.setTotalNeeded(amount(funding.get("totalNeeded")));
        plan.setStatus(WaitingPlan.WAITING);
        plan.setCreatedAt(now);
        plan.setUpdatedAt(now);
        plans.save(plan);
        return view(plan, funding);
    }

    /**
     * The newest plan that was not cancelled: WAITING (with how much more is
     * needed), STARTED (with budgetId) or FAILED (with error). Starts a waiting
     * plan if the money is there. NONE when there is no such plan.
     */
    public Map<String, Object> current(String email) {
        User user = user(email);
        WaitingPlan plan = plans.findFirstByUserIdAndStatusNotOrderByCreatedAtDesc(user.getId(), WaitingPlan.CANCELLED)
                .orElse(null);
        if (plan == null) {
            return Map.of("status", "NONE");
        }
        if (!WaitingPlan.WAITING.equals(plan.getStatus())) {
            return view(plan, null);
        }
        tryStart(plan, user);
        WaitingPlan fresh = plans.findById(plan.getId()).orElse(plan);
        if (!WaitingPlan.WAITING.equals(fresh.getStatus())) {
            return view(fresh, null);
        }
        return view(fresh, fundingOrNull(fresh, email));
    }

    public void cancel(String email) {
        User user = user(email);
        LocalDateTime now = now();
        for (WaitingPlan plan : plans.findByUserIdAndStatus(user.getId(), WaitingPlan.WAITING)) {
            plan.setStatus(WaitingPlan.CANCELLED);
            plan.setUpdatedAt(now);
            plans.save(plan);
        }
    }

    // ------------------------------------------------------------------
    // The checker
    // ------------------------------------------------------------------

    @Scheduled(fixedDelayString = "${moniewise.waiting-plans.fixed-delay-ms:60000}",
            initialDelayString = "${moniewise.waiting-plans.initial-delay-ms:60000}")
    public void checkWaitingPlans() {
        if (!running.compareAndSet(false, true)) {
            return;
        }
        try {
            recoverStuckStarts();
            for (WaitingPlan plan : plans.findTop200ByStatusOrderByCreatedAtAsc(WaitingPlan.WAITING)) {
                try {
                    User user = users.findById(plan.getUserId()).orElse(null);
                    if (user == null) {
                        continue;
                    }
                    if (!tryStart(plan, user)) {
                        remindOnce(plan, user);
                    }
                } catch (Exception e) {
                    logger.error("[WaitingPlan] check failed for plan {}", plan.getId(), e);
                }
            }
        } finally {
            running.set(false);
        }
    }

    /**
     * Starts the plan when the wallet covers it. Returns true when the plan no
     * longer waits (started, or could not be started).
     */
    boolean tryStart(WaitingPlan plan, User user) {
        BudgetRequest request = moveStartToTodayIfPassed(plan);
        Map<String, Object> funding;
        try {
            funding = budgetService.previewBudgetFunding(request, user.getEmail());
        } catch (IllegalArgumentException | IllegalStateException | SecurityException e) {
            fail(plan, user, e.getMessage());
            return true;
        }
        if (!Boolean.TRUE.equals(funding.get("canCreateBudget"))) {
            return false;
        }
        if (plans.claim(plan.getId(), now()) != 1) {
            return true; // another checker has it
        }
        try {
            BudgetResponse budget = budgetService.createBudget(request, user.getEmail());
            markStarted(plan.getId(), budget.getId());
            tell(user, NotificationType.BUDGET_ACTIVATED, budget.getId(), "Your plan has started",
                    "'" + request.getName() + "' is set up. Your envelopes are ready.");
            logger.info("[WaitingPlan] plan {} started as budget {}", plan.getId(), budget.getId());
            return true;
        } catch (InsufficientFundsException e) {
            backToWaiting(plan.getId(), null); // money moved out between the check and the start
            return false;
        } catch (IllegalArgumentException | IllegalStateException | SecurityException e) {
            fail(plan, user, e.getMessage());
            return true;
        } catch (Exception e) {
            logger.error("[WaitingPlan] start failed for plan {}; will try again", plan.getId(), e);
            backToWaiting(plan.getId(), e.getMessage());
            return false;
        }
    }

    private void remindOnce(WaitingPlan plan, User user) {
        LocalDateTime now = now();
        if (plan.getRemindedAt() != null || plan.getCreatedAt().plusMinutes(REMIND_AFTER_MINUTES).isAfter(now)) {
            return;
        }
        Map<String, Object> funding = fundingOrNull(plan, user.getEmail());
        if (funding == null) {
            return;
        }
        WaitingPlan fresh = plans.findById(plan.getId()).orElse(null);
        if (fresh == null || fresh.getRemindedAt() != null) {
            return;
        }
        fresh.setRemindedAt(now);
        fresh.setUpdatedAt(now);
        plans.save(fresh);
        tell(user, NotificationType.SPECIAL_ANNOUNCEMENT, null, ReleaseCopy.naira(amount(funding.get("shortfall"))) + " more to start your plan",
                "Send it to your Wisemonie account number. Your plan starts by itself when it lands.");
    }

    /** A start that never finished: if the budget was made, say so; if not, wait again. */
    private void recoverStuckStarts() {
        LocalDateTime before = now().minusMinutes(STUCK_AFTER_MINUTES);
        for (WaitingPlan plan : plans.findByStatusAndClaimedAtBefore(WaitingPlan.STARTING, before)) {
            String name = String.valueOf(plan.getRequest().get("name"));
            List<Long> made = jdbc.queryForList(
                    "SELECT id FROM budgets WHERE user_id = ? AND name = ? AND created_at >= ? ORDER BY id DESC LIMIT 1",
                    Long.class, plan.getUserId(), name, plan.getClaimedAt().minusMinutes(1));
            if (!made.isEmpty()) {
                markStarted(plan.getId(), made.get(0));
            } else {
                backToWaiting(plan.getId(), "start did not finish");
            }
        }
    }

    // ------------------------------------------------------------------

    private BudgetRequest moveStartToTodayIfPassed(WaitingPlan plan) {
        BudgetRequest request = objectMapper.convertValue(plan.getRequest(), BudgetRequest.class);
        LocalDate today = LocalDate.now(LAGOS);
        if (request.getStartDate() != null && request.getStartDate().isBefore(today)) {
            long days = request.getEndDate() == null ? 0
                    : ChronoUnit.DAYS.between(request.getStartDate(), request.getEndDate());
            request.setStartDate(today);
            if (request.getEndDate() != null) {
                request.setEndDate(today.plusDays(days)); // same length as the user chose
            }
            plan.setRequest(toMap(request));
            plan.setUpdatedAt(now());
            plans.save(plan);
        }
        return request;
    }

    private Map<String, Object> fundingOrNull(WaitingPlan plan, String email) {
        try {
            return budgetService.previewBudgetFunding(
                    objectMapper.convertValue(plan.getRequest(), BudgetRequest.class), email);
        } catch (Exception e) {
            return null;
        }
    }

    private void markStarted(Long planId, Long budgetId) {
        plans.findById(planId).ifPresent(p -> {
            p.setStatus(WaitingPlan.STARTED);
            p.setStartedBudgetId(budgetId);
            p.setLastError(null);
            p.setUpdatedAt(now());
            plans.save(p);
        });
    }

    private void backToWaiting(Long planId, String error) {
        plans.findById(planId).ifPresent(p -> {
            p.setStatus(WaitingPlan.WAITING);
            p.setClaimedAt(null);
            p.setLastError(error);
            p.setUpdatedAt(now());
            plans.save(p);
        });
    }

    private void fail(WaitingPlan plan, User user, String reason) {
        plans.findById(plan.getId()).ifPresent(p -> {
            p.setStatus(WaitingPlan.FAILED);
            p.setLastError(reason);
            p.setUpdatedAt(now());
            plans.save(p);
        });
        tell(user, NotificationType.SPECIAL_ANNOUNCEMENT, null, "We could not start your plan",
                (reason == null || reason.isBlank() ? "Something in the plan needs a change." : reason)
                        + " Your money is still in your wallet. Open the app to fix the plan.");
    }

    /** The type decides whether it reaches the phone: SYSTEM would only sit in the in-app list. */
    private void tell(User user, NotificationType type, Long budgetId, String title, String message) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("__title", title);
        payload.put("__message", message);
        payload.put("kind", "WAITING_PLAN");
        OutboxEvent event = new OutboxEvent();
        event.setEventType(type.name());
        event.setUserId(user.getId());
        event.setBudgetId(budgetId);
        event.setPayload(payload);
        event.setStatus("PENDING");
        event.setRetryCount(0);
        event.setCreatedAt(LocalDateTime.now());
        outbox.save(event);
    }

    private Map<String, Object> view(WaitingPlan plan, Map<String, Object> funding) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", plan.getStatus());
        out.put("id", plan.getId());
        out.put("name", plan.getRequest().get("name"));
        out.put("startDate", plan.getRequest().get("startDate"));
        out.put("endDate", plan.getRequest().get("endDate"));
        out.put("totalNeeded", plan.getTotalNeeded());
        out.put("createdAt", plan.getCreatedAt());
        if (plan.getStartedBudgetId() != null) {
            out.put("budgetId", plan.getStartedBudgetId());
        }
        if (plan.getLastError() != null && WaitingPlan.FAILED.equals(plan.getStatus())) {
            out.put("error", plan.getLastError());
        }
        if (funding != null) {
            out.put("totalNeeded", amount(funding.get("totalNeeded")));
            out.put("walletBalance", amount(funding.get("walletBalance")));
            out.put("shortfall", amount(funding.get("shortfall")));
        }
        out.put("plan", plan.getRequest());
        return out;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> toMap(BudgetRequest request) {
        return objectMapper.convertValue(request, LinkedHashMap.class);
    }

    private static BigDecimal amount(Object value) {
        if (value instanceof BigDecimal d) {
            return d;
        }
        return value == null ? BigDecimal.ZERO : new BigDecimal(value.toString());
    }

    private User user(String email) {
        return users.findByEmail(email).orElseThrow(() -> new IllegalArgumentException("User not found"));
    }

    private static LocalDateTime now() {
        return LocalDateTime.now(LAGOS);
    }
}
