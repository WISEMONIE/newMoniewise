package com.moniewise.moniewise_backend.aml;

import com.moniewise.moniewise_backend.entity.Budget;
import com.moniewise.moniewise_backend.entity.Envelope;
import com.moniewise.moniewise_backend.entity.User;
import com.moniewise.moniewise_backend.enums.BudgetStatus;
import com.moniewise.moniewise_backend.enums.Role;
import com.moniewise.moniewise_backend.repository.BudgetRepository;
import com.moniewise.moniewise_backend.repository.EnvelopeRepository;
import com.moniewise.moniewise_backend.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.startsWith;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The Withdraw screen's one call, against real PostgreSQL: open envelopes
 * with what can leave now, locked ones with when they open, and the next
 * budget for someone with none running.
 * Skipped unless AML_IT=true; see scripts/run-aml-integration-tests.sh.
 */
@SpringBootTest(properties = "moniewise.outbox.worker.fixed-delay-ms=3600000")
@AutoConfigureMockMvc
@EnabledIfEnvironmentVariable(named = "AML_IT", matches = "true")
class WithdrawableEnvelopesIntegrationTest {

    @Autowired private MockMvc mvc;
    @Autowired private UserRepository users;
    @Autowired private BudgetRepository budgets;
    @Autowired private EnvelopeRepository envelopes;
    @Autowired private JdbcTemplate jdbc;

    private final LocalDateTime now = LocalDateTime.now(ZoneId.of("Africa/Lagos"));
    private final LocalDate today = now.toLocalDate();

    @BeforeEach
    void productionConstraints() {
        for (String sql : AmlIntegrationTest.productionIndexes()) {
            jdbc.execute(sql);
        }
    }

    private User customer() {
        User u = new User();
        u.setEmail("wd-it-" + UUID.randomUUID().toString().substring(0, 8) + "@example.test");
        u.setPhone("0806" + ThreadLocalRandom.current().nextInt(1_000_000, 9_999_999));
        u.setPassword("not-used");
        u.setRole(Role.USER);
        u.setVerified(true);
        u.setCreatedAt(now.minusDays(30));
        return users.saveAndFlush(u);
    }

    private Budget budget(User u, String name, BudgetStatus status, LocalDate start) {
        Budget b = new Budget();
        b.setUser(u);
        b.setName(name);
        b.setOriginalAmount(new BigDecimal("30000"));
        b.setFeeAmount(BigDecimal.ZERO);
        b.setTotalAmount(new BigDecimal("30000"));
        b.setAllocatedAmount(new BigDecimal("30000"));
        b.setRemainingAmount(new BigDecimal("30000"));
        b.setDurationDays(21);
        b.setStartDate(start);
        b.setEndDate(start.plusDays(20));
        b.setStatus(status);
        return budgets.saveAndFlush(b);
    }

    private Envelope dynamic(Budget b, String name, LocalDate releaseDay, LocalDateTime lastRelease,
                             BigDecimal remaining, BigDecimal total, boolean automated) {
        Map<String, Object> conditions = new HashMap<>();
        conditions.put("type", "dynamic");
        conditions.put("days", List.of(releaseDay.getDayOfWeek().name()));
        conditions.put("disbursementTime", "23:00");
        conditions.put("limit", 6000);
        Envelope e = new Envelope();
        e.setBudget(b);
        e.setName(name);
        e.setAmount(total);
        e.setInitialAmount(total);
        e.setTotalRemainingAmount(total);
        e.setRemainingAmount(remaining);
        e.setConditions(conditions);
        e.setCreatedAt(now.minusDays(2));
        e.setLastDisbursedAt(lastRelease);
        e.setNextDisbursementAt(releaseDay.atTime(23, 0).isAfter(now)
                ? releaseDay.atTime(23, 0)
                : releaseDay.plusDays(7).atTime(23, 0));
        e.setIsAutomated(automated);
        return envelopes.saveAndFlush(e);
    }

    @Test
    void openFirstThenLockedWithWhenTheyOpen() throws Exception {
        User u = customer();
        LocalDate yesterday = today.minusDays(1);
        Budget running = budget(u, "December", BudgetStatus.ACTIVE, yesterday);
        Envelope open = dynamic(running, "Transport", yesterday, yesterday.atTime(23, 0),
                new BigDecimal("6000"), new BigDecimal("18000"), false);
        Envelope auto = dynamic(running, "Rent", yesterday, yesterday.atTime(23, 0),
                new BigDecimal("6000"), new BigDecimal("18000"), true);
        // Released on a day still to come, and the budget began yesterday: nothing out yet.
        LocalDate later = today.plusDays(2);
        Envelope waiting = dynamic(running, "Food", later, null,
                BigDecimal.ZERO, new BigDecimal("12000"), false);

        mvc.perform(get("/envelopes/withdrawable").with(user(u.getEmail()).roles("USER")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.envelopes", hasSize(3)))
                .andExpect(jsonPath("$.envelopes[0].id").value(open.getId()))
                .andExpect(jsonPath("$.envelopes[0].available").value(6000))
                .andExpect(jsonPath("$.envelopes[0].budgetName").value("December"))
                .andExpect(jsonPath("$.envelopes[0].budgetStart").value(yesterday.toString()))
                .andExpect(jsonPath("$.envelopes[0].autoTransfer").value(false))
                .andExpect(jsonPath("$.envelopes[0].opensAt").value(nullValue()))
                .andExpect(jsonPath("$.envelopes[1].id").value(auto.getId()))
                .andExpect(jsonPath("$.envelopes[1].autoTransfer").value(true))
                .andExpect(jsonPath("$.envelopes[2].id").value(waiting.getId()))
                .andExpect(jsonPath("$.envelopes[2].available").value(0))
                .andExpect(jsonPath("$.envelopes[2].opensAt").value(startsWith(later + "T23:00")))
                .andExpect(jsonPath("$.upcomingBudget").value(nullValue()));
    }

    @Test
    void noBudgetAtAll() throws Exception {
        User u = customer();
        mvc.perform(get("/envelopes/withdrawable").with(user(u.getEmail()).roles("USER")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.envelopes", hasSize(0)))
                .andExpect(jsonPath("$.upcomingBudget").value(nullValue()));
    }

    @Test
    void aBudgetThatStartsLaterIsNamedNotListed() throws Exception {
        User u = customer();
        Budget next = budget(u, "January", BudgetStatus.SCHEDULED, today.plusDays(3));
        dynamic(next, "Transport", today.plusDays(3), null, BigDecimal.ZERO, new BigDecimal("18000"), false);

        mvc.perform(get("/envelopes/withdrawable").with(user(u.getEmail()).roles("USER")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.envelopes", hasSize(0)))
                .andExpect(jsonPath("$.upcomingBudget.name").value("January"))
                .andExpect(jsonPath("$.upcomingBudget.startDate").value(today.plusDays(3).toString()));
    }

    @Test
    void finishedBudgetsAreLeftOut() throws Exception {
        User u = customer();
        Budget done = budget(u, "November", BudgetStatus.COMPLETED, today.minusDays(30));
        dynamic(done, "Transport", today.minusDays(1), today.minusDays(1).atTime(23, 0),
                new BigDecimal("6000"), new BigDecimal("6000"), false);

        mvc.perform(get("/envelopes/withdrawable").with(user(u.getEmail()).roles("USER")))
                .andExpect(jsonPath("$.envelopes", hasSize(0)));
    }
}
