package com.moniewise.moniewise_backend.aml;

import com.moniewise.moniewise_backend.config.BudgetLifeCycleManager;
import com.moniewise.moniewise_backend.dto.request.BudgetRequest;
import com.moniewise.moniewise_backend.dto.request.EnvelopeRequest;
import com.moniewise.moniewise_backend.entity.Envelope;
import com.moniewise.moniewise_backend.entity.SavingsGoal;
import com.moniewise.moniewise_backend.entity.User;
import com.moniewise.moniewise_backend.entity.Wallet;
import com.moniewise.moniewise_backend.enums.Role;
import com.moniewise.moniewise_backend.enums.SavingsStatus;
import com.moniewise.moniewise_backend.enums.WalletStatus;
import com.moniewise.moniewise_backend.repository.EnvelopeRepository;
import com.moniewise.moniewise_backend.repository.SavingsGoalRepository;
import com.moniewise.moniewise_backend.repository.UserRepository;
import com.moniewise.moniewise_backend.repository.WalletRepository;
import com.moniewise.moniewise_backend.service.BudgetService;
import com.moniewise.moniewise_backend.service.SystemConfigService;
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
 * "Send to my savings, bit by bit" end to end against real PostgreSQL:
 * created through BudgetService, moved by the scheduler. Skipped unless AML_IT=true.
 */
@SpringBootTest(properties = "moniewise.outbox.worker.fixed-delay-ms=3600000")
@EnabledIfEnvironmentVariable(named = "AML_IT", matches = "true")
class SavingsDripIntegrationTest {

    private static final ZoneId LAGOS = ZoneId.of("Africa/Lagos");

    @Autowired private UserRepository users;
    @Autowired private WalletRepository wallets;
    @Autowired private EnvelopeRepository envelopes;
    @Autowired private SavingsGoalRepository goals;
    @Autowired private BudgetService budgetService;
    @Autowired private BudgetLifeCycleManager lifecycle;
    @Autowired private SystemConfigService config;
    @Autowired private JdbcTemplate jdbc;

    private String feeBefore;
    private User user;

    @BeforeEach
    void freeAndFunded() {
        feeBefore = config.getString(SystemConfigService.BUDGET_CREATION_FEE, null);
        config.set(SystemConfigService.BUDGET_CREATION_FEE, "0", "drip it");
        String tag = UUID.randomUUID().toString().substring(0, 8);
        User u = new User();
        u.setEmail("drip-it-" + tag + "@example.test");
        u.setPhone("0805" + ThreadLocalRandom.current().nextInt(1_000_000, 9_999_999));
        u.setPassword("not-used");
        u.setRole(Role.USER);
        u.setVerified(true);
        u.setCreatedAt(LocalDateTime.now(LAGOS).minusDays(40));
        u.setProfileData(new HashMap<>(Map.of("name", "ADA DRIP")));
        user = users.saveAndFlush(u);
        Wallet w = new Wallet();
        w.setUser(user);
        w.setBalance(new BigDecimal("100000"));
        w.setStatus(WalletStatus.ACTIVE);
        w.setAccountNumber("9" + ThreadLocalRandom.current().nextLong(100_000_000L, 999_999_999L));
        w.setProviderName("RUBIES");
        w.setProviderWalletRef(w.getAccountNumber());
        w.setUpdatedAt(LocalDateTime.now(LAGOS));
        wallets.saveAndFlush(w);
    }

    @AfterEach
    void putFeeBack() {
        config.set(SystemConfigService.BUDGET_CREATION_FEE, feeBefore == null ? "0" : feeBefore, "drip it");
    }

    private SavingsGoal savings(LocalDate unlocks) {
        SavingsGoal g = new SavingsGoal();
        g.setUser(user);
        g.setName("Rent 2027");
        g.setTargetAmount(new BigDecimal("500000"));
        g.setStartDate(LocalDate.now(LAGOS).minusDays(30));
        g.setMaturityDate(unlocks);
        g.setStatus(SavingsStatus.ACTIVE);
        g.setCreatedAt(LocalDateTime.now(LAGOS));
        return goals.saveAndFlush(g);
    }

    private Long create(LocalDate start, LocalDate end, String every, Long goalId) {
        EnvelopeRequest rent = new EnvelopeRequest();
        rent.setName("Rent");
        rent.setPercentage(new BigDecimal("100"));
        rent.setExactAmount(new BigDecimal("30000"));
        Map<String, Object> conditions = new HashMap<>(Map.of("category", "Rent", "type", "savings_sweep",
                "targetSavingsGoalId", goalId, "limit", 30000));
        if (every != null) {
            conditions.put("sweepMode", "drip");
            conditions.put("dripEvery", every);
        }
        rent.setConditions(conditions);
        BudgetRequest r = new BudgetRequest();
        r.setName("Drip " + every);
        r.setTotalAmount(new BigDecimal("30000"));
        r.setStartDate(start);
        r.setEndDate(end);
        r.setEnvelopes(List.of(rent));
        r.setTermsAccepted(true);
        budgetService.createBudget(r, user.getEmail());
        Long budgetId = jdbc.queryForObject("SELECT max(id) FROM budgets WHERE user_id = ?", Long.class, user.getId());
        return jdbc.queryForObject("SELECT min(id) FROM envelopes WHERE budget_id = ?", Long.class, budgetId);
    }

    private BigDecimal saved(Long goalId) {
        return goals.findById(goalId).orElseThrow().getCurrentBalance();
    }

    private BigDecimal wallet() {
        return wallets.findByUserId(user.getId()).orElseThrow().getBalance();
    }

    private int pendingMoves(Long envelopeId) {
        return jdbc.queryForObject("SELECT count(*) FROM scheduled_tasks WHERE envelope_id = ? "
                + "AND task_type = 'SAVINGS_DRIP' AND status = 'PENDING'", Integer.class, envelopeId);
    }

    /** Pretend the plan began {@code daysAgo} days ago and the booked move is due now. */
    private void moveDueNow(Long envelopeId, int daysAgo) {
        LocalDate today = LocalDate.now(LAGOS);
        Long budgetId = jdbc.queryForObject("SELECT budget_id FROM envelopes WHERE id = ?", Long.class, envelopeId);
        jdbc.update("UPDATE budgets SET start_date = ?, end_date = ? WHERE id = ?",
                today.minusDays(daysAgo), today.minusDays(daysAgo).plusDays(20), budgetId);
        jdbc.update("UPDATE scheduled_tasks SET trigger_time = ? WHERE envelope_id = ? AND status = 'PENDING'",
                LocalDateTime.now(LAGOS).minusMinutes(1), envelopeId);
        lifecycle.processScheduledTasks();
    }

    @Test
    void weeklyMovesAThirdThenAHalfThenEverythingLeft() {
        LocalDate today = LocalDate.now(LAGOS);
        SavingsGoal g = savings(today.plusMonths(3));
        Long id = create(today, today.plusDays(20), "week", g.getId());

        Envelope e = envelopes.findById(id).orElseThrow();
        assertEquals(0, new BigDecimal("70000").compareTo(wallet()), "the plan's money left the wallet once");
        assertEquals(0, BigDecimal.ZERO.compareTo(saved(g.getId())), "nothing moved at once");
        assertEquals(0, new BigDecimal("30000").compareTo(e.getTotalRemainingAmount()));
        assertEquals(0, BigDecimal.ZERO.compareTo(e.getRemainingAmount()), "promised to savings, not spendable");
        assertEquals("DRIPPING", e.getConditions().get("savingsSweepStatus"));
        assertEquals(1, pendingMoves(id));
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM scheduled_tasks WHERE envelope_id = ? "
                + "AND task_type = 'DISBURSEMENT'", Integer.class, id), "no normal release for this envelope");

        moveDueNow(id, 0);
        assertEquals(0, new BigDecimal("10000").compareTo(saved(g.getId())), "a third on day 1");
        e = envelopes.findById(id).orElseThrow();
        assertEquals(0, new BigDecimal("20000").compareTo(e.getTotalRemainingAmount()));
        assertEquals(1, pendingMoves(id));

        moveDueNow(id, 7);
        assertEquals(0, new BigDecimal("20000").compareTo(saved(g.getId())), "half of what is left on day 8");

        moveDueNow(id, 14);
        assertEquals(0, new BigDecimal("30000").compareTo(saved(g.getId())), "everything left on day 15");
        e = envelopes.findById(id).orElseThrow();
        assertEquals(0, BigDecimal.ZERO.compareTo(e.getTotalRemainingAmount()));
        assertEquals("COMPLETED", e.getConditions().get("savingsSweepStatus"));
        assertNull(e.getNextDisbursementAt());
        assertEquals(0, pendingMoves(id));
        assertEquals(0, new BigDecimal("70000").compareTo(wallet()), "the wallet never changed after the start");
        assertEquals(3, jdbc.queryForObject("SELECT count(*) FROM transaction_logs WHERE source_envelope_id = ? "
                + "AND transaction_type = 'savings_deposit'", Integer.class, id), "three moves in the history");
    }

    @Test
    void theSameDueMoveRunTwiceMovesOnce() {
        LocalDate today = LocalDate.now(LAGOS);
        SavingsGoal g = savings(today.plusMonths(3));
        Long id = create(today, today.plusDays(20), "week", g.getId());
        moveDueNow(id, 0);
        lifecycle.processScheduledTasks();
        assertEquals(0, new BigDecimal("10000").compareTo(saved(g.getId())));
    }

    @Test
    void aSavingsThatUnlocksBeforeTheLastMoveIsRefusedAndNothingIsTaken() {
        LocalDate today = LocalDate.now(LAGOS);
        SavingsGoal g = savings(today.plusDays(14)); // last move would be today + 14
        Exception ex = assertThrows(Exception.class, () -> create(today, today.plusDays(20), "week", g.getId()));
        assertTrue(String.valueOf(ex.getMessage()).contains("unlocks on"), ex.getMessage());
        assertEquals(0, new BigDecimal("100000").compareTo(wallet()));
    }

    @Test
    void aPlanTooShortForMonthlyIsRefused() {
        LocalDate today = LocalDate.now(LAGOS);
        SavingsGoal g = savings(today.plusMonths(6));
        Exception ex = assertThrows(Exception.class, () -> create(today, today.plusDays(20), "month", g.getId()));
        assertTrue(String.valueOf(ex.getMessage()).contains("too short"), ex.getMessage());
        assertEquals(0, new BigDecimal("100000").compareTo(wallet()));
    }

    @Test
    void ifTheSavingsEndsMidwayWhatIsLeftBecomesSpendableAndTheUserIsTold() {
        LocalDate today = LocalDate.now(LAGOS);
        SavingsGoal g = savings(today.plusMonths(3));
        Long id = create(today, today.plusDays(20), "week", g.getId());
        moveDueNow(id, 0);
        jdbc.update("UPDATE savings_goals SET status = 'WITHDRAWN' WHERE id = ?", g.getId());

        moveDueNow(id, 7);

        Envelope e = envelopes.findById(id).orElseThrow();
        assertEquals(0, new BigDecimal("10000").compareTo(saved(g.getId())), "no more went in");
        assertEquals(0, new BigDecimal("20000").compareTo(e.getTotalRemainingAmount()), "no kobo lost");
        assertEquals(0, new BigDecimal("20000").compareTo(e.getRemainingAmount()), "now spendable");
        assertEquals("SKIPPED", e.getConditions().get("savingsSweepStatus"));
        assertEquals(0, pendingMoves(id));
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM outbox_events WHERE envelope_id = ? "
                + "AND payload->>'__title' = 'Money kept in Rent'", Integer.class, id));
    }

    // ------------------------------------------------------------------
    // Plans that start on a later date
    // ------------------------------------------------------------------

    private Long startTheScheduledPlanToday(Long envelopeId) {
        LocalDate today = LocalDate.now(LAGOS);
        Long budgetId = jdbc.queryForObject("SELECT budget_id FROM envelopes WHERE id = ?", Long.class, envelopeId);
        jdbc.update("UPDATE budgets SET start_date = ?, end_date = ? WHERE id = ?", today, today.plusDays(20), budgetId);
        lifecycle.activateScheduledBudget(budgetId);
        return budgetId;
    }

    @Test
    void allAtOnceOnALaterStartMovesEverythingWhenThePlanStarts() {
        LocalDate today = LocalDate.now(LAGOS);
        SavingsGoal g = savings(today.plusMonths(3));
        Long id = create(today.plusDays(1), today.plusDays(21), null, g.getId());
        assertEquals(0, BigDecimal.ZERO.compareTo(saved(g.getId())), "nothing before the start");

        startTheScheduledPlanToday(id);

        Envelope e = envelopes.findById(id).orElseThrow();
        assertEquals(0, new BigDecimal("30000").compareTo(saved(g.getId())), "all of it on the start day");
        assertEquals("COMPLETED", e.getConditions().get("savingsSweepStatus"));
        assertEquals(0, BigDecimal.ZERO.compareTo(e.getTotalRemainingAmount()));
    }

    @Test
    void bitByBitOnALaterStartBooksTheFirstMoveForTheStartDay() {
        LocalDate today = LocalDate.now(LAGOS);
        SavingsGoal g = savings(today.plusMonths(3));
        Long id = create(today.plusDays(1), today.plusDays(21), "week", g.getId());
        assertEquals(0, pendingMoves(id), "nothing booked before the start");

        startTheScheduledPlanToday(id);

        Envelope e = envelopes.findById(id).orElseThrow();
        assertEquals("DRIPPING", e.getConditions().get("savingsSweepStatus"));
        assertEquals(0, BigDecimal.ZERO.compareTo(e.getRemainingAmount()));
        assertEquals(1, pendingMoves(id));
        moveDueNow(id, 0);
        assertEquals(0, new BigDecimal("10000").compareTo(saved(g.getId())));
    }
}
