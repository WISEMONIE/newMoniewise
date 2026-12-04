package com.moniewise.moniewise_backend.aml;

import com.moniewise.moniewise_backend.entity.Budget;
import com.moniewise.moniewise_backend.entity.Envelope;
import com.moniewise.moniewise_backend.entity.User;
import com.moniewise.moniewise_backend.entity.Wallet;
import com.moniewise.moniewise_backend.enums.BudgetStatus;
import com.moniewise.moniewise_backend.enums.Role;
import com.moniewise.moniewise_backend.enums.WalletStatus;
import com.moniewise.moniewise_backend.repository.BudgetRepository;
import com.moniewise.moniewise_backend.repository.EnvelopeRepository;
import com.moniewise.moniewise_backend.repository.UserRepository;
import com.moniewise.moniewise_backend.repository.WalletRepository;
import com.moniewise.moniewise_backend.service.EnvelopeService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The spend check for a "dynamic" envelope (released on chosen weekdays),
 * against real PostgreSQL: money released yesterday is still spendable today.
 * Skipped unless AML_IT=true.
 */
@SpringBootTest(properties = "moniewise.outbox.worker.fixed-delay-ms=3600000")
@EnabledIfEnvironmentVariable(named = "AML_IT", matches = "true")
class DynamicEnvelopeIntegrationTest {

    @Autowired private UserRepository users;
    @Autowired private WalletRepository wallets;
    @Autowired private BudgetRepository budgets;
    @Autowired private EnvelopeRepository envelopes;
    @Autowired private EnvelopeService envelopeService;
    @Autowired private org.springframework.transaction.PlatformTransactionManager txManager;

    private String email;
    private Long userId;
    @Autowired private com.moniewise.moniewise_backend.service.WalletService walletService;
    @Autowired private org.springframework.jdbc.core.JdbcTemplate jdbc;

    private Envelope dynamicEnvelopeReleasedYesterday() {
        LocalDateTime now = LocalDateTime.now(ZoneId.of("Africa/Lagos"));
        LocalDate yesterday = now.toLocalDate().minusDays(1);
        String tag = UUID.randomUUID().toString().substring(0, 8);

        User u = new User();
        u.setEmail("dyn-it-" + tag + "@example.test");
        u.setPhone("0809" + ThreadLocalRandom.current().nextInt(1_000_000, 9_999_999));
        u.setPassword("not-used");
        u.setRole(Role.USER);
        u.setVerified(true);
        u.setCreatedAt(now.minusDays(30));
        u = users.saveAndFlush(u);
        email = u.getEmail();
        userId = u.getId();

        Wallet w = new Wallet();
        w.setUser(u);
        w.setBalance(new BigDecimal("200"));
        w.setStatus(WalletStatus.ACTIVE);
        w.setAccountNumber("9" + ThreadLocalRandom.current().nextLong(100_000_000L, 999_999_999L));
        w.setProviderName("RUBIES");
        w.setProviderWalletRef(w.getAccountNumber());
        w.setUpdatedAt(now);
        wallets.saveAndFlush(w);

        Budget b = new Budget();
        b.setUser(u);
        b.setName("Weekly " + tag);
        b.setOriginalAmount(new BigDecimal("18000"));
        b.setFeeAmount(BigDecimal.ZERO);
        b.setTotalAmount(new BigDecimal("18000"));
        b.setAllocatedAmount(new BigDecimal("18000"));
        b.setRemainingAmount(new BigDecimal("18000"));
        b.setDurationDays(21);
        b.setStartDate(yesterday);
        b.setEndDate(yesterday.plusDays(20));
        b.setStatus(BudgetStatus.ACTIVE);
        b = budgets.saveAndFlush(b);

        Map<String, Object> conditions = new HashMap<>();
        conditions.put("type", "dynamic");
        conditions.put("days", List.of(yesterday.getDayOfWeek().name())); // today is not a release day
        conditions.put("disbursementTime", "23:00");
        conditions.put("limit", 6000);
        conditions.put("category", "Transport");

        Envelope e = new Envelope();
        e.setBudget(b);
        e.setName("Transport");
        e.setAmount(new BigDecimal("18000"));
        e.setInitialAmount(new BigDecimal("18000"));
        e.setTotalRemainingAmount(new BigDecimal("18000"));
        e.setRemainingAmount(new BigDecimal("6000"));
        e.setConditions(conditions);
        e.setCreatedAt(now.minusDays(1).minusHours(2));
        e.setLastDisbursedAt(yesterday.atTime(23, 0));
        e.setNextDisbursementAt(yesterday.plusDays(7).atTime(23, 0));
        return envelopes.saveAndFlush(e);
    }

    @Test
    void moneyReleasedYesterdayIsSpendableToday() {
        Envelope e = dynamicEnvelopeReleasedYesterday();
        // A web request keeps the session open (open-in-view); do the same here.
        BigDecimal spendable = new org.springframework.transaction.support.TransactionTemplate(txManager)
                .execute(s -> envelopeService.getRemainingLimit(e.getId(), email));

        assertEquals(0, new BigDecimal("6000").compareTo(spendable),
                "before the fix this was 0 on every day that was not a release day");
        assertEquals(0, new BigDecimal("6000").compareTo(
                envelopes.findById(e.getId()).orElseThrow().getRemainingAmount()));
    }

    @Test
    void theEnvelopeShowsItAndTheTransferRulesLetItGo() {
        Envelope e = dynamicEnvelopeReleasedYesterday();
        new org.springframework.transaction.support.TransactionTemplate(txManager).executeWithoutResult(s -> {
            Envelope fresh = envelopes.findById(e.getId()).orElseThrow();
            BigDecimal shown = org.springframework.test.util.ReflectionTestUtils.invokeMethod(envelopeService,
                    "getSpendableBalance", fresh);
            assertEquals(0, new BigDecimal("6000").compareTo(shown),
                    "the app showed Remaining 0.00 on days that were not a release day");
            // used to throw "Dynamic transfers are only allowed on: [SUNDAY]"
            org.springframework.test.util.ReflectionTestUtils.invokeMethod(envelopeService, "validateTransferRules",
                    fresh, fresh.getBudget(), LocalDateTime.now(ZoneId.of("Africa/Lagos")));
        });
    }

    @Autowired private com.moniewise.moniewise_backend.config.BudgetLifeCycleManager lifecycle;

    @Test
    void oneLeftoverReminderThreeHoursBeforeTheNextRelease() {
        Envelope e = dynamicEnvelopeReleasedYesterday(); // 6,000 left
        LocalDateTime next = LocalDateTime.now(ZoneId.of("Africa/Lagos")).plusMinutes(90).withSecond(0).withNano(0);
        jdbc.update("UPDATE envelopes SET next_disbursement_at = ? WHERE id = ?", next, e.getId());

        lifecycle.remindLeftoverBeforeRelease();
        lifecycle.remindLeftoverBeforeRelease(); // the next run must not send it again

        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT payload->>'__title' AS title, payload->>'__message' AS message FROM outbox_events "
                        + "WHERE envelope_id = ? AND event_type = 'DISBURSEMENT_REMINDER'", e.getId());
        assertEquals(1, rows.size(), "one reminder per release");
        assertEquals("₦6,000 left in Transport", rows.get(0).get("title"));
        assertEquals("Spend it by " + com.moniewise.moniewise_backend.service.ReleaseCopy.time(next)
                + ", or it moves to later releases.", rows.get(0).get("message"));
    }

    // ------------------------------------------------------------------
    // The whole flow for an envelope released on two days in a row
    // ("Mon, Tue"): ₦3,000 per release, ₦400 spent from yesterday's.
    // ------------------------------------------------------------------

    @Autowired private com.moniewise.moniewise_backend.repository.TransactionLogRepository logs;
    @Autowired private com.moniewise.moniewise_backend.repository.ScheduledTaskRepository tasks;
    @Autowired private com.moniewise.moniewise_backend.service.AiInsightService insights;

    private static final ZoneId LAGOS = ZoneId.of("Africa/Lagos");

    /** Yesterday's release at {@code release.minusDays(1)}; today's at {@code release}. */
    private Envelope twoDayEnvelope(LocalDateTime release, boolean autoTransfer, BudgetStatus status) {
        LocalDateTime previous = release.minusDays(1);
        LocalDateTime now = LocalDateTime.now(LAGOS);
        String tag = UUID.randomUUID().toString().substring(0, 8);

        User u = new User();
        u.setEmail("dyn2-it-" + tag + "@example.test");
        u.setPhone("0807" + ThreadLocalRandom.current().nextInt(1_000_000, 9_999_999));
        u.setPassword("not-used");
        u.setRole(Role.USER);
        u.setVerified(true);
        u.setCreatedAt(now.minusDays(30));
        u = users.saveAndFlush(u);
        email = u.getEmail();
        userId = u.getId();

        Budget b = new Budget();
        b.setUser(u);
        b.setName("Two days " + tag);
        b.setOriginalAmount(new BigDecimal("18000"));
        b.setFeeAmount(BigDecimal.ZERO);
        b.setTotalAmount(new BigDecimal("18000"));
        b.setAllocatedAmount(new BigDecimal("18000"));
        b.setRemainingAmount(new BigDecimal("17600"));
        b.setDurationDays(21);
        b.setStartDate(previous.toLocalDate());
        b.setEndDate(previous.toLocalDate().plusDays(20));
        b.setStatus(status);
        b = budgets.saveAndFlush(b);

        Map<String, Object> conditions = new HashMap<>();
        conditions.put("type", "dynamic");
        conditions.put("days", List.of(previous.getDayOfWeek().name(), release.getDayOfWeek().name()));
        conditions.put("disbursementTime", String.format("%02d:%02d", release.getHour(), release.getMinute()));
        conditions.put("limit", 3000);
        conditions.put("category", "Transport");

        Envelope e = new Envelope();
        e.setBudget(b);
        e.setName("Transport");
        e.setAmount(new BigDecimal("18000"));
        e.setInitialAmount(new BigDecimal("18000"));
        e.setTotalRemainingAmount(new BigDecimal("17600")); // 400 spent
        e.setRemainingAmount(new BigDecimal("2600"));       // left from yesterday's 3,000
        e.setConditions(conditions);
        e.setIsAutomated(autoTransfer);
        e.setCreatedAt(previous.minusDays(1));
        e.setLastDisbursedAt(previous);
        e.setNextDisbursementAt(release);
        e = envelopes.saveAndFlush(e);

        com.moniewise.moniewise_backend.entity.TransactionLog spend = new com.moniewise.moniewise_backend.entity.TransactionLog();
        spend.setUserId(u.getId());
        spend.setBudgetId(b.getId());
        spend.setSourceEnvelopeId(e.getId());
        spend.setAmount(new BigDecimal("400"));
        spend.setTransactionType(com.moniewise.moniewise_backend.enums.TransactionType.ENVELOPE_TO_EXTERNAL);
        spend.setStatus(com.moniewise.moniewise_backend.enums.TransactionStatus.COMPLETED);
        spend.setReference("IT-SPEND-" + tag);
        spend.setDescription("bus fare");
        spend.setCreatedAt(previous.plusMinutes(30));
        logs.saveAndFlush(spend);
        return e;
    }

    private LocalDateTime dbNow() {
        return budgets.getCurrentLagosTime().withSecond(0).withNano(0);
    }

    private List<Map<String, Object>> outbox(Long envelopeId, String type) {
        return jdbc.queryForList("SELECT payload->>'__title' AS title, payload->>'__message' AS message "
                + "FROM outbox_events WHERE envelope_id = ? AND event_type = ? ORDER BY id", envelopeId, type);
    }

    @Test
    void flow1_beforeTodaysRelease_yesterdaysLeftoverIsSpendableAndRemindedOnce() {
        LocalDateTime release = dbNow().plusMinutes(90);
        Envelope e = twoDayEnvelope(release, false, BudgetStatus.ACTIVE);

        new org.springframework.transaction.support.TransactionTemplate(txManager).executeWithoutResult(s -> {
            Envelope fresh = envelopes.findById(e.getId()).orElseThrow();
            assertEquals(0, new BigDecimal("2600").compareTo(envelopeService.getRemainingLimit(e.getId(), email)),
                    "3,000 released yesterday minus 400 spent");
            BigDecimal shown = org.springframework.test.util.ReflectionTestUtils.invokeMethod(envelopeService,
                    "getSpendableBalance", fresh);
            assertEquals(0, new BigDecimal("2600").compareTo(shown), "the app shows 2,600");
            org.springframework.test.util.ReflectionTestUtils.invokeMethod(envelopeService, "validateTransferRules",
                    fresh, fresh.getBudget(), dbNow());
        });

        lifecycle.remindLeftoverBeforeRelease();
        lifecycle.remindLeftoverBeforeRelease();
        List<Map<String, Object>> reminders = outbox(e.getId(), "DISBURSEMENT_REMINDER");
        assertEquals(1, reminders.size());
        assertEquals("₦2,600 left in Transport", reminders.get(0).get("title"));
        assertEquals("Spend it by " + com.moniewise.moniewise_backend.service.ReleaseCopy.time(release)
                + ", or it moves to later releases.", reminders.get(0).get("message"));
    }

    @Test
    void flow2_atTodaysRelease_leftoverGoesBackAndIsSpreadOverTheReleasesLeft() {
        LocalDateTime release = dbNow().minusMinutes(1);
        Envelope e = twoDayEnvelope(release, false, BudgetStatus.ACTIVE);
        com.moniewise.moniewise_backend.entity.ScheduledTask task = new com.moniewise.moniewise_backend.entity.ScheduledTask();
        task.setEnvelopeId(e.getId());
        task.setTaskType("DISBURSEMENT");
        task.setTriggerTime(release);
        task.setStatus("PENDING");
        tasks.saveAndFlush(task);

        lifecycle.processScheduledTasks();

        // 1. Yesterday's 2,600 went back into the envelope.
        BigDecimal sweptBack = jdbc.queryForObject("SELECT COALESCE(SUM(amount), 0) FROM transaction_logs "
                + "WHERE source_envelope_id = ? AND lower(transaction_type) = 'rollover_refund'", BigDecimal.class, e.getId());
        assertEquals(0, new BigDecimal("2600").compareTo(sweptBack));

        // 2. Today's amount is the envelope's 17,600 spread over the releases left (today included).
        LocalDate from = LocalDate.now();
        LocalDate end = release.toLocalDate().minusDays(1).plusDays(20);
        List<String> days = List.of(release.minusDays(1).getDayOfWeek().name(), release.getDayOfWeek().name());
        long left = from.datesUntil(end.plusDays(1)).filter(d -> days.contains(d.getDayOfWeek().name())).count();
        BigDecimal expected = new BigDecimal("17600").divide(BigDecimal.valueOf(left), 2, java.math.RoundingMode.HALF_UP);
        Envelope after = envelopes.findById(e.getId()).orElseThrow();
        assertEquals(0, expected.compareTo(after.getRemainingAmount()),
                "a fresh amount, not 2,600 + 3,000: " + after.getRemainingAmount());
        assertEquals(1, expected.compareTo(new BigDecimal("3000")), "the leftover makes later releases bigger");

        // 3. Yesterday's spending no longer counts against today's amount.
        BigDecimal spendable = new org.springframework.transaction.support.TransactionTemplate(txManager)
                .execute(s -> envelopeService.getRemainingLimit(e.getId(), email));
        assertEquals(0, expected.compareTo(spendable));

        // 4. The next release is the same weekday as yesterday's, six days on.
        LocalDateTime next = release.minusDays(1).plusDays(7);
        assertEquals(next, after.getNextDisbursementAt());

        // 5. The release message is the short one.
        List<Map<String, Object>> released = outbox(e.getId(), "DISBURSEMENT_SUCCESS");
        assertEquals(1, released.size());
        assertEquals("Transport: " + com.moniewise.moniewise_backend.service.ReleaseCopy.naira(expected) + " is ready",
                released.get(0).get("title"));
        assertEquals("Spend it by " + com.moniewise.moniewise_backend.service.ReleaseCopy.dayAndTime(next) + ".",
                released.get(0).get("message"));
    }

    @Test
    void flow3_noReminderWithAutoTransferOrWhenTheBudgetIsNotActive() {
        LocalDateTime release = dbNow().plusMinutes(90);
        Envelope automated = twoDayEnvelope(release, true, BudgetStatus.ACTIVE);
        Envelope ended = twoDayEnvelope(release, false, BudgetStatus.COMPLETED);

        lifecycle.remindLeftoverBeforeRelease();

        assertEquals(0, outbox(automated.getId(), "DISBURSEMENT_REMINDER").size(), "auto-transfer sends it anyway");
        assertEquals(0, outbox(ended.getId(), "DISBURSEMENT_REMINDER").size(), "budget no longer active");
    }

    @Test
    void flow4_noReminderBelowFiveHundredOrMoreThanThreeHoursOut() {
        Envelope small = twoDayEnvelope(dbNow().plusMinutes(90), false, BudgetStatus.ACTIVE);
        jdbc.update("UPDATE envelopes SET remaining_amount = 499.99 WHERE id = ?", small.getId());
        Envelope early = twoDayEnvelope(dbNow().plusHours(4), false, BudgetStatus.ACTIVE);

        lifecycle.remindLeftoverBeforeRelease();

        assertEquals(0, outbox(small.getId(), "DISBURSEMENT_REMINDER").size());
        assertEquals(0, outbox(early.getId(), "DISBURSEMENT_REMINDER").size());
    }

    @Test
    void flow5_theHomeCardUsesTheShortWords() {
        LocalDateTime next = LocalDateTime.now(LAGOS).plusDays(2).withHour(23).withMinute(0).withSecond(0).withNano(0);
        Budget b = new Budget();
        b.setName("Nov 29 - Dec 19 Budget");
        b.setEndDate(LocalDate.now(LAGOS).plusDays(10));
        Envelope e = new Envelope();
        e.setId(991L);
        e.setName("Transport");
        e.setRemainingAmount(new BigDecimal("6000"));
        e.setTotalRemainingAmount(new BigDecimal("18000"));
        e.setConditions(new HashMap<>(Map.of("type", "dynamic", "limit", 6000)));
        e.setLastDisbursedAt(LocalDateTime.now(LAGOS).minusHours(1));
        e.setNextDisbursementAt(next);
        e.setBudget(b);
        b.getEnvelopes().add(e);

        List<?> cards = org.springframework.test.util.ReflectionTestUtils.invokeMethod(insights,
                "buildSpendableEnvelopeCandidates", List.of(b));
        assertEquals(1, cards.size());
        Object card = cards.get(0);
        assertEquals("Transport: ₦6,000 is ready", org.springframework.test.util.ReflectionTestUtils.getField(card, "title"));
        assertEquals("Spend it by " + com.moniewise.moniewise_backend.service.ReleaseCopy.dayAndTime(next) + ".",
                org.springframework.test.util.ReflectionTestUtils.getField(card, "message"));
    }

    @Test
    void theDashboardTotalIncludesTheFeeReserve() {
        dynamicEnvelopeReleasedYesterday(); // wallet 200, budgeted 18,000
        jdbc.update("INSERT INTO fee_reserves (user_id, balance, initial_amount, estimated_total_fees, shortfall, "
                + "created_at, updated_at) VALUES (?, 86.61, 86.61, 546, 459.39, now(), now())", userId);

        BigDecimal total = walletService.getTotalHoldings(userId);

        assertEquals(0, new BigDecimal("18286.61").compareTo(total),
                "wallet 200 + budgets 18,000 + fee cover 86.61; it used to leave the fee cover out: " + total);
    }
}
