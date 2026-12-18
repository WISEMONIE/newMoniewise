package com.moniewise.moniewise_backend.aml;

import com.moniewise.moniewise_backend.dto.request.BudgetRequest;
import com.moniewise.moniewise_backend.dto.request.EnvelopeRequest;
import com.moniewise.moniewise_backend.entity.User;
import com.moniewise.moniewise_backend.entity.WaitingPlan;
import com.moniewise.moniewise_backend.entity.Wallet;
import com.moniewise.moniewise_backend.enums.Role;
import com.moniewise.moniewise_backend.enums.WalletStatus;
import com.moniewise.moniewise_backend.repository.UserRepository;
import com.moniewise.moniewise_backend.repository.WaitingPlanRepository;
import com.moniewise.moniewise_backend.repository.WalletRepository;
import com.moniewise.moniewise_backend.service.SystemConfigService;
import com.moniewise.moniewise_backend.service.WaitingPlanService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Plans that wait for money, against real PostgreSQL. Nothing leaves the
 * wallet until the wallet covers the plan; then the checker starts it once.
 * Skipped unless AML_IT=true.
 */
@SpringBootTest(properties = {
        "moniewise.outbox.worker.fixed-delay-ms=3600000",
        "moniewise.waiting-plans.initial-delay-ms=3600000"})
@EnabledIfEnvironmentVariable(named = "AML_IT", matches = "true")
class WaitingPlanIntegrationTest {

    private static final ZoneId LAGOS = ZoneId.of("Africa/Lagos");

    @Autowired private UserRepository users;
    @Autowired private WalletRepository wallets;
    @Autowired private WaitingPlanRepository plans;
    @Autowired private WaitingPlanService service;
    @Autowired private SystemConfigService config;
    @Autowired private JdbcTemplate jdbc;

    private String feeBefore;
    private User user;

    @BeforeEach
    void someoneWithLittleMoney() {
        feeBefore = config.getString(SystemConfigService.BUDGET_CREATION_FEE, null);
        config.set(SystemConfigService.BUDGET_CREATION_FEE, "0", "waiting it");
        String tag = UUID.randomUUID().toString().substring(0, 8);
        User u = new User();
        u.setEmail("wait-it-" + tag + "@example.test");
        u.setPhone("0804" + ThreadLocalRandom.current().nextInt(1_000_000, 9_999_999));
        u.setPassword("not-used");
        u.setRole(Role.USER);
        u.setVerified(true);
        u.setTncAccepted(true);
        u.setCreatedAt(LocalDateTime.now(LAGOS).minusDays(40));
        u.setProfileData(new HashMap<>(Map.of("name", "ADA WAIT")));
        user = users.saveAndFlush(u);
        Wallet w = new Wallet();
        w.setUser(user);
        w.setBalance(new BigDecimal("2000"));
        w.setStatus(WalletStatus.ACTIVE);
        w.setAccountNumber("9" + ThreadLocalRandom.current().nextLong(100_000_000L, 999_999_999L));
        w.setProviderName("RUBIES");
        w.setProviderWalletRef(w.getAccountNumber());
        w.setUpdatedAt(LocalDateTime.now(LAGOS));
        wallets.saveAndFlush(w);
    }

    @AfterEach
    void putFeeBack() {
        config.set(SystemConfigService.BUDGET_CREATION_FEE, feeBefore == null ? "0" : feeBefore, "waiting it");
    }

    private BudgetRequest plan(LocalDate start, String name) {
        EnvelopeRequest food = new EnvelopeRequest();
        food.setName("Food");
        food.setPercentage(new BigDecimal("100"));
        food.setConditions(new HashMap<>(Map.of("category", "Food", "type", "daily",
                "disbursementTime", "06:00", "limit", 1500)));
        BudgetRequest r = new BudgetRequest();
        r.setName(name);
        r.setTotalAmount(new BigDecimal("30000"));
        r.setStartDate(start);
        r.setEndDate(start.plusDays(19));
        r.setEnvelopes(List.of(food));
        r.setTermsAccepted(true);
        return r;
    }

    private void walletIs(String amount) {
        jdbc.update("UPDATE wallets SET balance = ? WHERE user_id = ?", new BigDecimal(amount), user.getId());
    }

    private BigDecimal wallet() {
        return wallets.findByUserId(user.getId()).orElseThrow().getBalance();
    }

    private int budgets() {
        return jdbc.queryForObject("SELECT count(*) FROM budgets WHERE user_id = ?", Integer.class, user.getId());
    }

    private List<String> pushTitles() {
        return jdbc.queryForList("SELECT payload->>'__title' FROM outbox_events WHERE user_id = ? "
                + "AND payload->>'kind' = 'WAITING_PLAN' ORDER BY id", String.class, user.getId());
    }

    @Test
    void savedWithNothingTakenThenAShortTransferThenTheRestStartsIt() {
        LocalDate today = LocalDate.now(LAGOS);
        Map<String, Object> saved = service.save(plan(today, "Food plan"), user.getEmail());

        assertEquals("WAITING", saved.get("status"));
        assertEquals(0, new BigDecimal("28000").compareTo((BigDecimal) saved.get("shortfall")));
        assertEquals(0, new BigDecimal("2000").compareTo(wallet()), "nothing taken");
        assertEquals(0, budgets());

        walletIs("20000"); // a short transfer
        service.checkWaitingPlans();
        assertEquals(0, budgets(), "nothing starts until the full amount is there");
        Map<String, Object> now = service.current(user.getEmail());
        assertEquals("WAITING", now.get("status"));
        assertEquals(0, new BigDecimal("10000").compareTo((BigDecimal) now.get("shortfall")), "₦10,000 more");

        walletIs("31000"); // the rest lands
        service.checkWaitingPlans();
        service.checkWaitingPlans(); // a second run must not make a second budget

        assertEquals(1, budgets());
        assertEquals(List.of(new BigDecimal("30000.00")), jdbc.queryForList("SELECT amount FROM transaction_logs "
                + "WHERE user_id = ? AND transaction_type = 'wallet_deduction'", BigDecimal.class, user.getId()),
                "the plan's money left the wallet once");
        assertTrue(wallet().compareTo(new BigDecimal("1000")) <= 0 && wallet().signum() >= 0,
                "what is left after the plan (some may go to the fee reserve)");
        WaitingPlan p = plans.findFirstByUserIdAndStatusOrderByCreatedAtDesc(user.getId(), "STARTED").orElseThrow();
        assertNotNull(p.getStartedBudgetId());
        assertEquals(List.of("Your plan has started"), pushTitles());
        assertEquals("BUDGET_ACTIVATED", jdbc.queryForObject("SELECT event_type FROM outbox_events WHERE user_id = ? "
                + "AND payload->>'kind' = 'WAITING_PLAN'", String.class, user.getId()), "a type that reaches the phone");
        Map<String, Object> after = service.current(user.getEmail());
        assertEquals("STARTED", after.get("status"), "the app sees that it started");
        assertEquals(p.getStartedBudgetId(), after.get("budgetId"));
    }

    @Test
    void whenTheWalletAlreadyCoversItItStartsAtOnce() {
        walletIs("40000");
        Map<String, Object> out = service.save(plan(LocalDate.now(LAGOS), "Paid plan"), user.getEmail());
        assertEquals("STARTED", out.get("status"));
        assertNotNull(out.get("budgetId"));
        assertEquals(1, budgets());
        assertEquals(0, plans.findByUserIdAndStatus(user.getId(), "WAITING").size());
    }

    @Test
    void aNewPlanReplacesTheOldWaitingOne() {
        LocalDate today = LocalDate.now(LAGOS);
        service.save(plan(today, "First"), user.getEmail());
        service.save(plan(today, "Second"), user.getEmail());
        List<WaitingPlan> waiting = plans.findByUserIdAndStatus(user.getId(), "WAITING");
        assertEquals(1, waiting.size());
        assertEquals("Second", waiting.get(0).getRequest().get("name"));
    }

    @Test
    void oneReminderAfterAnHourWithTheAmountStillNeeded() {
        service.save(plan(LocalDate.now(LAGOS), "Food plan"), user.getEmail());
        service.checkWaitingPlans();
        assertEquals(List.of(), pushTitles(), "not before an hour");

        jdbc.update("UPDATE waiting_plans SET created_at = created_at - interval '61 minutes' WHERE user_id = ?",
                user.getId());
        service.checkWaitingPlans();
        service.checkWaitingPlans();
        assertEquals(List.of("₦28,000 more to start your plan"), pushTitles());
    }

    @Test
    void aStartDateThatHasPassedMovesToTodayKeepingTheLength() {
        LocalDate today = LocalDate.now(LAGOS);
        service.save(plan(today, "Late plan"), user.getEmail());
        jdbc.update("UPDATE waiting_plans SET request = jsonb_set(jsonb_set(request, '{startDate}', to_jsonb(?::text)), "
                        + "'{endDate}', to_jsonb(?::text)) WHERE user_id = ?",
                today.minusDays(3).toString(), today.minusDays(3).plusDays(19).toString(), user.getId());

        walletIs("30000");
        service.checkWaitingPlans();

        assertEquals(1, budgets());
        Map<String, Object> b = jdbc.queryForMap("SELECT start_date, end_date FROM budgets WHERE user_id = ?", user.getId());
        assertEquals(today, ((java.sql.Date) b.get("start_date")).toLocalDate());
        assertEquals(today.plusDays(19), ((java.sql.Date) b.get("end_date")).toLocalDate());
    }

    @Test
    void cancelledPlansNeverStart() {
        service.save(plan(LocalDate.now(LAGOS), "Food plan"), user.getEmail());
        service.cancel(user.getEmail());
        walletIs("50000");
        service.checkWaitingPlans();
        assertEquals(0, budgets());
        assertEquals(0, new BigDecimal("50000").compareTo(wallet()));
        assertEquals("NONE", service.current(user.getEmail()).get("status"));
    }

    @Test
    void aPlanBelowTheMinimumIsRefusedAndFiveHundredIsAllowed() {
        BudgetRequest tiny = plan(LocalDate.now(LAGOS), "Tiny");
        tiny.setTotalAmount(new BigDecimal("499"));
        assertThrows(IllegalArgumentException.class, () -> service.save(tiny, user.getEmail()));
        BudgetRequest small = plan(LocalDate.now(LAGOS), "Small");
        small.setTotalAmount(new BigDecimal("500"));
        small.getEnvelopes().get(0).getConditions().put("limit", 25);
        assertEquals("STARTED", service.save(small, user.getEmail()).get("status"));
    }

    @Test
    void sendingExactlyTheAmountShownStartsThePlan() {
        Map<String, Object> saved = service.save(plan(LocalDate.now(LAGOS), "Exact plan"), user.getEmail());
        BigDecimal more = (BigDecimal) saved.get("shortfall");
        walletIs(new BigDecimal("2000").add(more).toPlainString());
        service.checkWaitingPlans();
        assertEquals(1, budgets(), "the figure the app shows is enough");
    }
}
