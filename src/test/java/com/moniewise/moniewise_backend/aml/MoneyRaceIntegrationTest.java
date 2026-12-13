package com.moniewise.moniewise_backend.aml;

import com.google.firebase.messaging.FirebaseMessaging;
import com.moniewise.moniewise_backend.config.BudgetLifeCycleManager;
import com.moniewise.moniewise_backend.dto.request.BudgetRequest;
import com.moniewise.moniewise_backend.dto.request.EnvelopeRequest;
import com.moniewise.moniewise_backend.dto.request.P2PTransferRequest;
import com.moniewise.moniewise_backend.dto.request.WalletP2PTransferRequest;
import com.moniewise.moniewise_backend.entity.FeeReserve;
import com.moniewise.moniewise_backend.entity.User;
import com.moniewise.moniewise_backend.entity.Wallet;
import com.moniewise.moniewise_backend.enums.Role;
import com.moniewise.moniewise_backend.enums.WalletStatus;
import com.moniewise.moniewise_backend.repository.EnvelopeRepository;
import com.moniewise.moniewise_backend.repository.FeeReserveRepository;
import com.moniewise.moniewise_backend.repository.UserRepository;
import com.moniewise.moniewise_backend.repository.WalletRepository;
import com.moniewise.moniewise_backend.service.BudgetService;
import com.moniewise.moniewise_backend.service.EnvelopeService;
import com.moniewise.moniewise_backend.service.FeeReserveService;
import com.moniewise.moniewise_backend.service.SystemConfigService;
import com.moniewise.moniewise_backend.service.WalletService;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.function.IntConsumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Money moved by several requests at the same moment. Nothing may be spent twice, lost or made up.
 * Skipped unless AML_IT=true; see scripts/run-aml-integration-tests.sh.
 */
@SpringBootTest
@EnabledIfEnvironmentVariable(named = "AML_IT", matches = "true")
class MoneyRaceIntegrationTest {

    private static final String PIN_HASH = new BCryptPasswordEncoder(4).encode("1234");

    @Autowired private WalletService walletService;
    @Autowired private FeeReserveService feeReserves;
    @Autowired private BudgetService budgets;
    @Autowired private EnvelopeService envelopes;
    @Autowired private SystemConfigService config;
    @Autowired private BudgetLifeCycleManager lifecycle;
    @Autowired private EnvelopeRepository envelopeRecords;
    @Autowired private FeeReserveRepository reserves;
    @Autowired private UserRepository users;
    @Autowired private WalletRepository wallets;
    @Autowired private TransactionTemplate tx;
    @Autowired private JdbcTemplate jdbc;
    @MockBean private FirebaseMessaging firebase;

    @RepeatedTest(3)
    void aBalanceCannotBeSpentTwice() throws Exception {
        User sender = person("1000");
        User a = person("0");
        User b = person("0");
        int accepted = atOnce(12, i -> send(sender, i % 2 == 0 ? a : b, "300"));
        assertEquals(3, accepted, "only three sends of 300 fit in 1,000");
        assertMoney("100", balance(sender));
        assertMoney("900", balance(a).add(balance(b)));
    }

    @Test
    void twoPeoplePayingEachOtherBothSucceed() throws Exception {
        User a = person("10000");
        User b = person("10000");
        int accepted = atOnce(20, i -> send(i % 2 == 0 ? a : b, i % 2 == 0 ? b : a, "50"));
        assertEquals(20, accepted, "nobody is refused because the two payments waited on each other");
        assertMoney("10000", balance(a));
        assertMoney("10000", balance(b));
    }

    @Test
    void everyDepositRefundAndSavingsDebitIsCounted() throws Exception {
        User u = person("10000");
        int accepted = atOnce(18, i -> {
            switch (i % 3) {
                case 0 -> walletService.fundWallet(u.getId(), new BigDecimal("100"), null, true);
                case 1 -> walletService.refundTransferFee(u.getId(), new BigDecimal("10"));
                default -> walletService.debitWalletForWithdrawal(u.getId(), new BigDecimal("30"));
            }
        });
        assertEquals(18, accepted);
        assertMoney("10480", balance(u));
    }

    @Test
    void anEnvelopeCannotBeSpentTwice() throws Exception {
        User u = person("20000");
        config.set(SystemConfigService.BUDGET_CREATION_FEE, "0", "race test");
        EnvelopeRequest food = new EnvelopeRequest();
        food.setName("Food");
        food.setPercentage(new BigDecimal("100"));
        food.setConditions(new HashMap<>(Map.of("category", "Food", "type", "monthly", "limit", 10000)));
        BudgetRequest r = new BudgetRequest();
        r.setName("December");
        r.setTotalAmount(new BigDecimal("10000"));
        r.setStartDate(LocalDate.now());
        r.setEndDate(LocalDate.now().plusDays(29));
        r.setEnvelopes(List.of(food));
        r.setTermsAccepted(true);
        budgets.createBudget(r, u.getEmail());
        Long id = jdbc.queryForObject("select e.id from envelopes e join budgets b on b.id=e.budget_id where b.user_id=?", Long.class, u.getId());
        User friend = person("0");

        int accepted = atOnce(12, i -> {
            if (i % 2 == 0) {
                envelopes.holdEnvelopeForVas(id, u.getEmail(), new BigDecimal("3000"));
            } else {
                P2PTransferRequest p = new P2PTransferRequest();
                p.setSourceEnvelopeId(id);
                p.setRecipientIdentity(friend.getEmail());
                p.setAmount(new BigDecimal("3000"));
                p.setTransactionPin("1234");
                envelopes.transferToMonieWiseUser(p, u.getEmail());
            }
        });
        assertEquals(3, accepted, "only three spends of 3,000 fit in 10,000");
        BigDecimal sent = balance(friend);
        Map<String, Object> e = jdbc.queryForMap("select remaining_amount, held_amount, total_remaining_amount from envelopes where id=?", id);
        assertMoney("1000", (BigDecimal) e.get("remaining_amount"));
        assertMoney("9000", sent.add((BigDecimal) e.get("held_amount")));
        assertMoney("10000", sent.add((BigDecimal) e.get("total_remaining_amount")));
    }

    @Test
    void theSameDepositArrivingTwiceIsAddedOnce() throws Exception {
        User u = person("0");
        String ref = "DEP-" + UUID.randomUUID();
        String body = "{\"drCr\":\"CR\",\"responseCode\":\"00\",\"creditAccount\":\""
                + jdbc.queryForObject("select account_number from wallets where user_id=?", String.class, u.getId())
                + "\",\"paymentReference\":\"" + ref + "\",\"amount\":\"500\",\"narration\":\"Test\",\"sessionId\":\"" + ref + "\"}";
        atOnce(8, i -> walletService.processRubiesDepositWebhook(body));
        assertMoney("500", balance(u));
    }

    @Test
    void feeMoneyMovesBetweenReserveAndWalletWithoutLoss() throws Exception {
        User u = person("1000");
        FeeReserve r = new FeeReserve();
        r.setUser(u);
        r.setBalance(new BigDecimal("500"));
        reserves.saveAndFlush(r);
        int accepted = atOnce(16, i -> {
            if (i % 2 == 0) feeReserves.coverFeesFromReserve(u.getId(), new BigDecimal("20"));
            else walletService.deductBalance(u.getId(), new BigDecimal("20"));
        });
        assertEquals(16, accepted);
        assertMoney("1000", balance(u));
        assertMoney("340", jdbc.queryForObject("select balance from fee_reserves where user_id=?", BigDecimal.class, u.getId()));
    }

    /** The money on its way out must not also go back to the wallet. */
    @ParameterizedTest(name = "to a friend: {0}")
    @ValueSource(booleans = {true, false})
    void deletingABudgetDuringASendPaysBackOnlyWhatIsLeft(boolean toAFriend) throws Exception {
        User u = person("20000");
        User friend = person("0");
        Long id = envelope(u, "monthly", 30);
        whileItIsBeingSaved(() -> spend(toAFriend, id, u, friend, "3000"),
                () -> budgets.deleteBudget(budgetOf(id), u.getEmail()));
        assertMoney("17000", balance(u));
        assertMoney(toAFriend ? "3000" : "0", balance(friend));
        assertMoney("0", money(id, "total_remaining_amount"));
    }

    @ParameterizedTest(name = "to a friend: {0}")
    @ValueSource(booleans = {true, false})
    void aBudgetEndingDuringASendPaysBackOnlyWhatIsLeft(boolean toAFriend) throws Exception {
        User u = person("20000");
        User friend = person("0");
        Long id = envelope(u, "monthly", 30);
        whileItIsBeingSaved(() -> spend(toAFriend, id, u, friend, "3000"), () -> {
            jdbc.update("update budgets set end_date = ? where id = ?", LocalDate.now().minusDays(1), budgetOf(id));
            lifecycle.processBudgets();
        });
        assertEquals("COMPLETED", statusOf(id));
        assertMoney("17000", balance(u));
        assertMoney(toAFriend ? "3000" : "0", balance(friend));
    }

    /** The send arrives second: the budget is gone, so nothing leaves. */
    @ParameterizedTest(name = "to a friend: {0}")
    @ValueSource(booleans = {true, false})
    void aSendDuringADeletionIsRefused(boolean toAFriend) throws Exception {
        User u = person("20000");
        User friend = person("0");
        Long id = envelope(u, "monthly", 30);
        whileItIsBeingSaved(() -> budgets.deleteBudget(budgetOf(id), u.getEmail()), () -> {
            try {
                spend(toAFriend, id, u, friend, "3000");
            } catch (RuntimeException expected) {
                // checked below through the balances
            }
        });
        assertMoney("20000", balance(u));
        assertMoney("0", balance(friend));
        assertMoney("0", money(id, "held_amount"));
    }

    /** The morning release opens a new pocket. It must not put back money that just left. */
    @ParameterizedTest(name = "to a friend: {0}")
    @ValueSource(booleans = {true, false})
    void aReleaseDuringASendDoesNotUndoIt(boolean toAFriend) throws Exception {
        User u = person("20000");
        User friend = person("0");
        Long id = envelope(u, "daily", 10);
        jdbc.update("update budgets set start_date = ? where id = ?", LocalDate.now().minusDays(2), budgetOf(id));
        jdbc.update("update envelopes set created_at = ?, last_disbursed_at = ? where id = ?",
                LocalDateTime.now().minusDays(2), LocalDateTime.now().minusDays(1), id);
        whileItIsBeingSaved(() -> spend(toAFriend, id, u, friend, "500"), () -> {
            jdbc.update("delete from scheduled_tasks where envelope_id = ?", id);
            jdbc.update("insert into scheduled_tasks (envelope_id, task_type, trigger_time, created_at, status, retry_count)"
                    + " values (?, 'DISBURSEMENT', ?, ?, 'PENDING', 0)", id, LocalDateTime.now().minusMinutes(1), LocalDateTime.now());
            long until = System.currentTimeMillis() + 20_000;
            do {
                lifecycle.processScheduledTasks();
            } while (releases(id) == 0 && System.currentTimeMillis() < until);
        });
        assertEquals(1, releases(id), "the pocket opened");
        assertMoney(toAFriend ? "9500" : "10000", money(id, "total_remaining_amount"));
        assertMoney(toAFriend ? "0" : "500", money(id, "held_amount"));
        assertMoney(toAFriend ? "500" : "0", balance(friend));
    }

    /** The app asks what is left right after a send. Answering must not write old amounts back. */
    @ParameterizedTest(name = "to a friend: {0}")
    @ValueSource(booleans = {true, false})
    void lookingAtAnEnvelopeDuringASendDoesNotUndoIt(boolean toAFriend) {
        User u = person("20000");
        User friend = person("0");
        Long id = envelope(u, "monthly", 30);
        tx.executeWithoutResult(s -> {
            envelopeRecords.findById(id).orElseThrow();
            change(() -> spend(toAFriend, id, u, friend, "3000"));
            envelopes.getRemainingLimit(id, u.getEmail());
        });
        assertMoney(toAFriend ? "7000" : "10000", money(id, "total_remaining_amount"));
        assertMoney(toAFriend ? "0" : "3000", money(id, "held_amount"));
        assertMoney(toAFriend ? "3000" : "0", balance(friend));
    }

    /** A clash with another request must not lock the customer's money away in a failed budget. */
    @Test
    void aBudgetThatCouldNotEndNowEndsNextTime() throws Exception {
        User u = person("20000");
        Long id = envelope(u, "monthly", 30);
        Long budget = budgetOf(id);
        jdbc.update("update budgets set end_date = ? where id = ?", LocalDate.now().minusDays(1), budget);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            // Takes what the ending budget needs, in the opposite order, and is the last to give up.
            Future<?> other = pool.submit(() -> tx.executeWithoutResult(s -> {
                jdbc.execute("set local deadlock_timeout = '20s'");
                jdbc.queryForList("select id from wallets where user_id = ? for update", u.getId());
                Future<?> ending = pool.submit(lifecycle::processBudgets);
                waitUntilBlocked(ending);
                jdbc.queryForList("select id from budgets where id = ? for update", budget);
                assertEquals("ACTIVE", statusOf(id), "left as it was");
            }));
            other.get(60, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
        long until = System.currentTimeMillis() + 20_000;
        while (!"COMPLETED".equals(statusOf(id)) && System.currentTimeMillis() < until) {
            lifecycle.processBudgets();
        }
        assertEquals("COMPLETED", statusOf(id));
        assertMoney("20000", balance(u));
    }

    /** A wallet read earlier in the same request must not hide a change made by another one. */
    @Test
    void aLockedReadShowsTheCommittedBalance() {
        User u = person("5000");
        BigDecimal seen = tx.execute(s -> {
            users.findById(u.getId()).orElseThrow();
            change(() -> jdbc.update("update wallets set balance=1000 where user_id=?", u.getId()));
            return wallets.findByUserIdForUpdate(u.getId()).orElseThrow().getBalance();
        });
        assertMoney("1000", seen);
    }

    /** ...and the request's own unsaved changes must survive the locked read. */
    @Test
    void aLockedReadKeepsThisRequestsOwnChanges() {
        User u = person("5000");
        tx.executeWithoutResult(s -> {
            Wallet w = wallets.findByUserIdForUpdate(u.getId()).orElseThrow();
            w.setBalance(new BigDecimal("4000"));
            assertMoney("4000", wallets.findByUserIdForUpdate(u.getId()).orElseThrow().getBalance());
        });
        assertMoney("4000", balance(u));
    }

    /** Saving some other wallet field must not write an old balance back. */
    @Test
    void savingAnotherWalletFieldLeavesTheBalanceAlone() {
        User u = person("5000");
        tx.executeWithoutResult(s -> {
            Wallet w = wallets.findByUserId(u.getId()).orElseThrow();
            change(() -> jdbc.update("update wallets set balance=1000 where user_id=?", u.getId()));
            w.setStatus(WalletStatus.ACTIVE);
            w.setProviderStatus("CHECKED");
        });
        assertMoney("1000", balance(u));
    }

    /** Runs on another thread, so it commits in its own transaction. */
    private static void change(Runnable r) {
        Thread t = new Thread(r);
        t.start();
        try {
            t.join(10_000);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    private int atOnce(int n, IntConsumer job) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(Math.min(n, 8));
        CountDownLatch go = new CountDownLatch(1);
        List<Future<Boolean>> results = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            int x = i;
            results.add(pool.submit(() -> {
                go.await();
                try {
                    job.accept(x);
                    return true;
                } catch (RuntimeException e) {
                    return false;
                }
            }));
        }
        go.countDown();
        int ok = 0;
        for (Future<Boolean> f : results) {
            if (f.get(60, TimeUnit.SECONDS)) ok++;
        }
        pool.shutdown();
        return ok;
    }

    /** {@code second} starts when {@code first} has done its work but not saved it yet. */
    private void whileItIsBeingSaved(Runnable first, Runnable second) throws Exception {
        CountDownLatch done = new CountDownLatch(1);
        CountDownLatch save = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<?> a = pool.submit(() -> tx.executeWithoutResult(s -> {
                try {
                    first.run();
                } finally {
                    done.countDown();
                }
                waitFor(save);
            }));
            waitFor(done);
            Future<?> b = pool.submit(second);
            waitUntilBlocked(b);
            save.countDown();
            a.get(60, TimeUnit.SECONDS);
            b.get(60, TimeUnit.SECONDS);
        } finally {
            save.countDown();
            pool.shutdownNow();
        }
    }

    private static void waitFor(CountDownLatch latch) {
        try {
            assertTrue(latch.await(60, TimeUnit.SECONDS));
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Until the database shows somebody waiting for a record another request holds. */
    private void waitUntilBlocked(Future<?> job) {
        long until = System.currentTimeMillis() + 20_000;
        while (!job.isDone() && System.currentTimeMillis() < until) {
            Integer waiting = jdbc.queryForObject(
                    "select count(*) from pg_stat_activity where datname = current_database() and wait_event_type = 'Lock'",
                    Integer.class);
            if (waiting != null && waiting > 0) {
                return;
            }
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        }
    }

    /** To a friend the money leaves at once. For a bank transfer, airtime or data it is held first. */
    private void spend(boolean toAFriend, Long envelopeId, User from, User friend, String amount) {
        if (!toAFriend) {
            envelopes.holdEnvelopeForVas(envelopeId, from.getEmail(), new BigDecimal(amount));
            return;
        }
        P2PTransferRequest p = new P2PTransferRequest();
        p.setSourceEnvelopeId(envelopeId);
        p.setRecipientIdentity(friend.getEmail());
        p.setAmount(new BigDecimal(amount));
        p.setTransactionPin("1234");
        envelopes.transferToMonieWiseUser(p, from.getEmail());
    }

    /** A running budget of 10,000 with one envelope. */
    private Long envelope(User u, String type, int days) {
        config.set(SystemConfigService.BUDGET_CREATION_FEE, "0", "race test");
        EnvelopeRequest food = new EnvelopeRequest();
        food.setName("Food");
        food.setPercentage(new BigDecimal("100"));
        Map<String, Object> plan = new HashMap<>(Map.of("category", "Food", "type", type, "limit", 10000 / ("daily".equals(type) ? days : 1)));
        if ("daily".equals(type)) {
            plan.put("disbursementTime", "00:00");
        }
        food.setConditions(plan);
        BudgetRequest r = new BudgetRequest();
        r.setName("December");
        r.setTotalAmount(new BigDecimal("10000"));
        r.setStartDate(LocalDate.now());
        r.setEndDate(LocalDate.now().plusDays(days - 1));
        r.setEnvelopes(List.of(food));
        r.setTermsAccepted(true);
        budgets.createBudget(r, u.getEmail());
        return jdbc.queryForObject("select e.id from envelopes e join budgets b on b.id=e.budget_id where b.user_id=?", Long.class, u.getId());
    }

    private Long budgetOf(Long envelopeId) {
        return jdbc.queryForObject("select budget_id from envelopes where id=?", Long.class, envelopeId);
    }

    private String statusOf(Long envelopeId) {
        return jdbc.queryForObject("select b.status from budgets b join envelopes e on e.budget_id=b.id where e.id=?", String.class, envelopeId);
    }

    private BigDecimal money(Long envelopeId, String column) {
        return jdbc.queryForObject("select coalesce(" + column + ", 0) from envelopes where id=?", BigDecimal.class, envelopeId);
    }

    private int releases(Long envelopeId) {
        return jdbc.queryForObject("select count(*) from transaction_logs where source_envelope_id=? and reference like 'AUTO-%'",
                Integer.class, envelopeId);
    }

    private void send(User from, User to, String amount) {
        WalletP2PTransferRequest r = new WalletP2PTransferRequest();
        r.setRecipientIdentity(to.getEmail());
        r.setAmount(new BigDecimal(amount));
        r.setTransactionPin("1234");
        walletService.transferFromWalletToUser(r, from.getEmail());
    }

    private User person(String balance) {
        User u = new User();
        u.setEmail("race-" + UUID.randomUUID().toString().substring(0, 12) + "@example.test");
        u.setPhone("0806" + ThreadLocalRandom.current().nextInt(1_000_000, 9_999_999));
        u.setPassword("not-used");
        u.setTransactionPin(PIN_HASH);
        u.setRole(Role.USER);
        u.setVerified(true);
        u.setCreatedAt(LocalDateTime.now().minusDays(40));
        u.setProfileData(new HashMap<>(Map.of("name", "ADA OBI")));
        users.saveAndFlush(u);
        Wallet w = new Wallet();
        w.setUser(u);
        w.setBalance(new BigDecimal(balance));
        w.setStatus(WalletStatus.ACTIVE);
        w.setAccountNumber("7" + ThreadLocalRandom.current().nextLong(100_000_000L, 999_999_999L));
        w.setProviderName("INTERNAL");
        wallets.saveAndFlush(w);
        return u;
    }

    private BigDecimal balance(User u) {
        return jdbc.queryForObject("select balance from wallets where user_id=?", BigDecimal.class, u.getId());
    }

    private static void assertMoney(String expected, BigDecimal actual) {
        assertEquals(0, new BigDecimal(expected).compareTo(actual), "expected " + expected + " but was " + actual);
    }
}
