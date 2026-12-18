package com.moniewise.moniewise_backend.aml;

import com.moniewise.moniewise_backend.config.SavingsLifeCycleManager;
import com.moniewise.moniewise_backend.dto.request.CreateSavingsGoalRequest;
import com.moniewise.moniewise_backend.dto.request.UpdateSavingsGoalRequest;
import com.moniewise.moniewise_backend.entity.SavingsGoal;
import com.moniewise.moniewise_backend.entity.User;
import com.moniewise.moniewise_backend.entity.Wallet;
import com.moniewise.moniewise_backend.enums.Role;
import com.moniewise.moniewise_backend.enums.WalletStatus;
import com.moniewise.moniewise_backend.repository.SavingsGoalRepository;
import com.moniewise.moniewise_backend.repository.UserRepository;
import com.moniewise.moniewise_backend.repository.WalletRepository;
import com.moniewise.moniewise_backend.service.SavingsService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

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
 * "Remind me to save", the streak, "Cheer me on" and one savings' history,
 * against real PostgreSQL. Skipped unless AML_IT=true.
 */
@SpringBootTest(properties = "moniewise.outbox.worker.fixed-delay-ms=3600000")
@EnabledIfEnvironmentVariable(named = "AML_IT", matches = "true")
class SavingsNudgeIntegrationTest {

    private static final ZoneId LAGOS = ZoneId.of("Africa/Lagos");

    @Autowired private UserRepository users;
    @Autowired private WalletRepository wallets;
    @Autowired private SavingsGoalRepository goals;
    @Autowired private SavingsService savings;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager tx;

    private User user;

    @BeforeEach
    void someoneWithMoney() {
        String tag = UUID.randomUUID().toString().substring(0, 8);
        User u = new User();
        u.setEmail("nudge-it-" + tag + "@example.test");
        u.setPhone("0803" + ThreadLocalRandom.current().nextInt(1_000_000, 9_999_999));
        u.setPassword("not-used");
        u.setRole(Role.USER);
        u.setVerified(true);
        u.setCreatedAt(LocalDateTime.now(LAGOS).minusDays(40));
        u.setProfileData(new HashMap<>(Map.of("name", "ADA NUDGE")));
        user = users.saveAndFlush(u);
        Wallet w = new Wallet();
        w.setUser(user);
        w.setBalance(new BigDecimal("500000"));
        w.setStatus(WalletStatus.ACTIVE);
        w.setAccountNumber("9" + ThreadLocalRandom.current().nextLong(100_000_000L, 999_999_999L));
        w.setProviderName("RUBIES");
        w.setProviderWalletRef(w.getAccountNumber());
        w.setUpdatedAt(LocalDateTime.now(LAGOS));
        wallets.saveAndFlush(w);
    }

    private SavingsGoal create(String every, Integer day) {
        CreateSavingsGoalRequest r = new CreateSavingsGoalRequest();
        r.setName("Rent");
        r.setCategory("RENT");
        r.setTargetAmount(new BigDecimal("100000"));
        r.setInitialDeposit(new BigDecimal("10000"));
        r.setMaturityDate(LocalDate.now(LAGOS).plusMonths(6));
        r.setTermsAccepted(true);
        r.setRemindEvery(every);
        r.setRemindDay(day);
        r.setRemindAmount(new BigDecimal("5000"));
        r.setCheerMarks(List.of(25, 50));
        return savings.createSavingsGoal(user.getId(), r);
    }

    private SavingsGoal fresh(Long id) {
        return goals.findById(id).orElseThrow();
    }

    private List<String> titles() {
        return jdbc.queryForList("SELECT payload->>'__title' FROM outbox_events WHERE user_id = ? ORDER BY id",
                String.class, user.getId());
    }

    private int todayWeekday() {
        return LocalDate.now(LAGOS).getDayOfWeek().getValue();
    }

    @Test
    void streakCheersAndHistoryAcrossTwoWeeks() {
        SavingsGoal g = create("WEEK", todayWeekday());
        assertEquals("WEEK", g.getRemindEvery());
        assertEquals("25,50", g.getCheerMarks());
        assertEquals(1, g.getStreakCount(), "the first money in counts");

        SavingsGoal after = savings.manualTopUp(user.getId(), g.getId(), new BigDecimal("20000")); // 30%
        assertEquals(1, after.getStreakCount(), "twice in the same week is still one");
        assertTrue(titles().contains("A quarter of the way to Rent!"));

        // Next week: move the start back a week so today is in period 1.
        jdbc.update("UPDATE savings_goals SET start_date = start_date - 7 WHERE id = ?", g.getId());
        after = savings.manualTopUp(user.getId(), g.getId(), new BigDecimal("20000")); // 50%
        assertEquals(2, after.getStreakCount(), "two weeks in a row");
        assertTrue(titles().contains("Halfway to Rent!"));
        assertEquals(1, titles().stream().filter("A quarter of the way to Rent!"::equals).count(), "each cheer once");

        new TransactionTemplate(tx).executeWithoutResult(s -> savings.sweepEnvelopeToSavings(
                user.getId(), g.getId(), new BigDecimal("1500"), "Food", null, null));

        List<Map<String, Object>> h = savings.history(user.getId(), g.getId());
        assertEquals(List.of("From your budget: Food", "Top up", "Top up", "Started with"),
                h.stream().map(r -> r.get("label")).toList());
        assertEquals(0, new BigDecimal("51500").compareTo(fresh(g.getId()).getCurrentBalance()));
    }

    @Test
    void aGapStartsTheStreakAgain() {
        SavingsGoal g = create("WEEK", todayWeekday());
        jdbc.update("UPDATE savings_goals SET start_date = start_date - 21 WHERE id = ?", g.getId());
        assertEquals(1, savings.manualTopUp(user.getId(), g.getId(), new BigDecimal("1000")).getStreakCount());
    }

    @Test
    void theSavingDayPushIsDueOnTheChosenDayOnlyAndOnce() {
        LocalDate today = LocalDate.now(LAGOS);
        SavingsGoal g = create("WEEK", todayWeekday());
        assertEquals(today, fresh(g.getId()).getLastSaveReminderDate(), "the day it is made counts as reminded");
        assertFalse(SavingsLifeCycleManager.savingDayReminderDue(g, today, 9), "no push minutes after making it");
        LocalDate nextWeek = today.plusWeeks(1);
        assertTrue(SavingsLifeCycleManager.savingDayReminderDue(g, nextWeek, 9));
        assertFalse(SavingsLifeCycleManager.savingDayReminderDue(g, nextWeek, 7), "not before 8 AM");
        assertFalse(SavingsLifeCycleManager.savingDayReminderDue(g, nextWeek.plusDays(1), 9), "not another day");
        g.setLastSaveReminderDate(nextWeek);
        assertFalse(SavingsLifeCycleManager.savingDayReminderDue(g, nextWeek, 12), "once a day");

        jdbc.update("UPDATE savings_goals SET name = 'Rent old' WHERE id = ?", g.getId());
        SavingsGoal none = create("NONE", null);
        assertFalse(SavingsLifeCycleManager.savingDayReminderDue(none, today, 9));
        assertNull(none.getRemindDay());
    }

    @Test
    void changingTheReminderIsCheckedAndSaved() {
        SavingsGoal g = create("WEEK", 5);
        UpdateSavingsGoalRequest bad = new UpdateSavingsGoalRequest();
        bad.setRemindEvery("MONTH"); // a new gap with no day
        assertThrows(IllegalArgumentException.class, () -> savings.updateEvent(user.getId(), g.getId(), bad));

        UpdateSavingsGoalRequest ok = new UpdateSavingsGoalRequest();
        ok.setRemindEvery("MONTH");
        ok.setRemindDay(15);
        ok.setRemindAmount(new BigDecimal("20000"));
        savings.updateEvent(user.getId(), g.getId(), ok);
        SavingsGoal f = fresh(g.getId());
        assertEquals("MONTH", f.getRemindEvery());
        assertEquals(15, f.getRemindDay());
        assertEquals(0, new BigDecimal("20000").compareTo(f.getRemindAmount()));
    }

    @Test
    void someoneElsesSavingsHistoryIsNotShown() {
        SavingsGoal g = create("WEEK", 5);
        assertThrows(IllegalArgumentException.class, () -> savings.history(user.getId() + 100000, g.getId()));
    }
}
