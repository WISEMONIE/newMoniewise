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
