package com.moniewise.moniewise_backend.aml;

import com.moniewise.moniewise_backend.config.BudgetLifeCycleManager;
import com.moniewise.moniewise_backend.dto.request.BudgetRequest;
import com.moniewise.moniewise_backend.dto.request.EnvelopeRequest;
import com.moniewise.moniewise_backend.entity.Envelope;
import com.moniewise.moniewise_backend.entity.User;
import com.moniewise.moniewise_backend.entity.Wallet;
import com.moniewise.moniewise_backend.enums.Role;
import com.moniewise.moniewise_backend.enums.WalletStatus;
import com.moniewise.moniewise_backend.repository.EnvelopeRepository;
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
 * "Monthly or longer" (type months) end to end against real PostgreSQL:
 * create through BudgetService, then let the scheduler open the money.
 * Skipped unless AML_IT=true.
 */
@SpringBootTest(properties = "moniewise.outbox.worker.fixed-delay-ms=3600000")
@EnabledIfEnvironmentVariable(named = "AML_IT", matches = "true")
class MonthsEnvelopeIntegrationTest {

    private static final ZoneId LAGOS = ZoneId.of("Africa/Lagos");

    @Autowired private UserRepository users;
    @Autowired private WalletRepository wallets;
    @Autowired private EnvelopeRepository envelopes;
    @Autowired private BudgetService budgetService;
    @Autowired private BudgetLifeCycleManager lifecycle;
    @Autowired private SystemConfigService config;
    @Autowired private JdbcTemplate jdbc;

    private String feeBefore;
    private User user;

    @BeforeEach
    void freeAndFunded() {
        feeBefore = config.getString(SystemConfigService.BUDGET_CREATION_FEE, null);
        config.set(SystemConfigService.BUDGET_CREATION_FEE, "0", "months it");
        String tag = UUID.randomUUID().toString().substring(0, 8);
        User u = new User();
        u.setEmail("months-it-" + tag + "@example.test");
        u.setPhone("0806" + ThreadLocalRandom.current().nextInt(1_000_000, 9_999_999));
        u.setPassword("not-used");
        u.setRole(Role.USER);
        u.setVerified(true);
        u.setCreatedAt(LocalDateTime.now(LAGOS).minusDays(40));
        u.setProfileData(new HashMap<>(Map.of("name", "ADA MONTHS")));
        user = users.saveAndFlush(u);
        Wallet w = new Wallet();
        w.setUser(user);
        w.setBalance(new BigDecimal("200000"));
        w.setStatus(WalletStatus.ACTIVE);
        w.setAccountNumber("9" + ThreadLocalRandom.current().nextLong(100_000_000L, 999_999_999L));
        w.setProviderName("RUBIES");
        w.setProviderWalletRef(w.getAccountNumber());
        w.setUpdatedAt(LocalDateTime.now(LAGOS));
        wallets.saveAndFlush(w);
    }

    @AfterEach
    void putFeeBack() {
        config.set(SystemConfigService.BUDGET_CREATION_FEE, feeBefore == null ? "0" : feeBefore, "months it");
    }

    private Long create(LocalDate start, LocalDate end, int everyMonths, String time) {
        EnvelopeRequest rent = new EnvelopeRequest();
        rent.setName("Rent");
        rent.setPercentage(new BigDecimal("100"));
        rent.setExactAmount(new BigDecimal("40000"));
        rent.setConditions(new HashMap<>(Map.of("category", "Rent", "type", "months",
                "everyMonths", everyMonths, "disbursementTime", time, "limit", 1)));
        BudgetRequest r = new BudgetRequest();
        r.setName("Months " + everyMonths);
        r.setTotalAmount(new BigDecimal("40000"));
        r.setStartDate(start);
        r.setEndDate(end);
        r.setEnvelopes(List.of(rent));
        r.setTermsAccepted(true);
        budgetService.createBudget(r, user.getEmail());
        Long budgetId = jdbc.queryForObject("SELECT max(id) FROM budgets WHERE user_id = ?", Long.class, user.getId());
        return jdbc.queryForObject("SELECT min(id) FROM envelopes WHERE budget_id = ?", Long.class, budgetId);
    }

    @Test
    void aFutureStartOpensOnTheStartDayAndSplitsByTheOpenings() {
        LocalDate start = LocalDate.now(LAGOS).plusDays(1);
        Envelope e = envelopes.findById(create(start, start.plusMonths(4).minusDays(1), 2, "08:00")).orElseThrow();

        assertEquals(0, BigDecimal.ZERO.compareTo(e.getRemainingAmount()), "nothing opens before the start");
        assertEquals(0, new BigDecimal("20000").compareTo(new BigDecimal(e.getConditions().get("limit").toString())),
                "two openings, half each");
        assertNull(e.getNextDisbursementAt(), "like every type, no date until the plan starts");
    }

    @Test
    void whenTheStartDayComesTheFirstOpeningIsThatDayAtTheChosenTime() {
        LocalDate today = LocalDate.now(LAGOS);
        Long id = create(today.plusDays(1), today.plusDays(1).plusMonths(4).minusDays(1), 2, "23:59");
        Long budgetId = jdbc.queryForObject("SELECT budget_id FROM envelopes WHERE id = ?", Long.class, id);
        jdbc.update("UPDATE budgets SET start_date = ?, end_date = ? WHERE id = ?",
                today, today.plusMonths(4).minusDays(1), budgetId);

        lifecycle.activateScheduledBudget(budgetId);

        Envelope e = envelopes.findById(id).orElseThrow();
        assertEquals(today.atTime(23, 59), e.getNextDisbursementAt());
        assertEquals(0, BigDecimal.ZERO.compareTo(e.getRemainingAmount()), "opens at 11:59 PM, not before");
        assertEquals(1, jdbc.queryForObject(
                "SELECT count(*) FROM scheduled_tasks WHERE envelope_id = ? AND task_type = 'DISBURSEMENT'",
                Integer.class, id));
    }

    @Test
    void startingTodayAfterTheTimeOpensTheFirstShareNow() {
        LocalDate start = LocalDate.now(LAGOS);
        Envelope e = envelopes.findById(create(start, start.plusMonths(6).minusDays(1), 3, "00:00")).orElseThrow();

        assertEquals(0, new BigDecimal("20000").compareTo(e.getRemainingAmount()));
        assertEquals(start.plusMonths(3).atTime(0, 0), e.getNextDisbursementAt());
    }

    @Test
    void aPlanTooShortToOpenTwiceIsRefusedAndNothingIsTaken() {
        LocalDate start = LocalDate.now(LAGOS).plusDays(1);
        BigDecimal before = wallets.findByUserId(user.getId()).orElseThrow().getBalance();
        Exception ex = assertThrows(Exception.class, () -> create(start, start.plusDays(44), 2, "08:00"));
        assertTrue(String.valueOf(ex.getMessage()).contains("has to open at least twice"), ex.getMessage());
        assertEquals(0, before.compareTo(wallets.findByUserId(user.getId()).orElseThrow().getBalance()));
    }

    @Test
    void onTheLastOpeningDayEverythingLeftOpensAndNothingMoreIsPlanned() {
        LocalDate today = LocalDate.now(LAGOS);
        LocalDate start = today.plusDays(1);
        Long id = create(start, start.plusMonths(4).minusDays(1), 2, "08:00");
        Long budgetId = jdbc.queryForObject("SELECT budget_id FROM envelopes WHERE id = ?", Long.class, id);

        // Move the plan back so its second opening day is today, as if the first opened two months ago.
        LocalDate movedStart = today.minusMonths(2);
        jdbc.update("UPDATE budgets SET start_date = ?, end_date = ?, status = 'ACTIVE' WHERE id = ?",
                movedStart, movedStart.plusMonths(4).minusDays(1), budgetId);
        LocalDateTime due = LocalDateTime.now(LAGOS).minusMinutes(1);
        jdbc.update("UPDATE envelopes SET last_disbursed_at = ?, next_disbursement_at = ?, remaining_amount = 0 WHERE id = ?",
                movedStart.atTime(0, 0), due, id);
        jdbc.update("DELETE FROM scheduled_tasks WHERE envelope_id = ?", id);
        jdbc.update("INSERT INTO scheduled_tasks (envelope_id, task_type, trigger_time, status, retry_count) "
                + "VALUES (?, 'DISBURSEMENT', ?, 'PENDING', 0)", id, due);

        lifecycle.processScheduledTasks();

        Envelope e = envelopes.findById(id).orElseThrow();
        assertEquals(0, new BigDecimal("40000").compareTo(e.getRemainingAmount()), "the last opening gets all that is left");
        assertNull(e.getNextDisbursementAt(), "no opening after the end");
        String message = jdbc.queryForObject(
                "SELECT count(*) FROM outbox_events WHERE envelope_id = ? AND event_type = 'DISBURSEMENT_SUCCESS'",
                Long.class, id) > 0 ? "sent" : "missing";
        assertEquals("sent", message);
    }
}
