package com.moniewise.moniewise_backend.aml;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.firebase.messaging.FirebaseMessaging;
import com.moniewise.moniewise_backend.config.BudgetLifeCycleManager;
import com.moniewise.moniewise_backend.dto.request.BudgetRequest;
import com.moniewise.moniewise_backend.dto.request.EnvelopeRequest;
import com.moniewise.moniewise_backend.entity.SavingsGoal;
import com.moniewise.moniewise_backend.entity.User;
import com.moniewise.moniewise_backend.entity.Wallet;
import com.moniewise.moniewise_backend.enums.Role;
import com.moniewise.moniewise_backend.enums.SavingsStatus;
import com.moniewise.moniewise_backend.enums.WalletStatus;
import com.moniewise.moniewise_backend.psp.payeelord.PayeelordGateway;
import com.moniewise.moniewise_backend.repository.SavingsGoalRepository;
import com.moniewise.moniewise_backend.repository.TransactionLogRepository;
import com.moniewise.moniewise_backend.repository.UserRepository;
import com.moniewise.moniewise_backend.repository.WalletRepository;
import com.moniewise.moniewise_backend.service.BudgetService;
import com.moniewise.moniewise_backend.service.NotificationService;
import com.moniewise.moniewise_backend.service.ProcessingTransferRecoveryScheduler;
import com.moniewise.moniewise_backend.service.SystemConfigService;
import com.moniewise.moniewise_backend.testsupport.FakeBank;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * Sends real transfers through the app's own addresses to a pretend bank that keeps its own books, so
 * a test can compare what we think with what truly left.
 */
@SpringBootTest(properties = {
        "spring.jpa.open-in-view=false",
        // The tests decide when the bank is asked, so nothing happens behind their back.
        "moniewise.transfers.check-after-seconds=",
        "rubies.webhook.header.key=X-Bank-Key",
        "rubies.webhook.header.value=test-only"
})
@AutoConfigureMockMvc
abstract class TransferTestBase {

    static final ObjectMapper JSON = new ObjectMapper();
    static final FakeBank bank = new FakeBank();
    private static final String PIN_HASH = new BCryptPasswordEncoder(4).encode("1234");
    private static final String OUR_FEE_ACCOUNT = "7000000000";

    @DynamicPropertySource
    static void useTheFakeBank(DynamicPropertyRegistry registry) {
        registry.add("rubies.base.url", bank::url);
    }

    @Autowired MockMvc mvc;
    @Autowired WalletRepository wallets;
    @Autowired UserRepository users;
    @Autowired TransactionLogRepository logs;
    @Autowired SavingsGoalRepository goals;
    @Autowired BudgetService budgetService;
    @Autowired SystemConfigService config;
    @Autowired JdbcTemplate jdbc;
    @Autowired BudgetLifeCycleManager lifecycle;
    @Autowired ProcessingTransferRecoveryScheduler followUps;

    @MockBean OutflowGuard outflowGuard;
    @MockBean NotificationService notifications;
    @MockBean FirebaseMessaging firebase;
    @MockBean PayeelordGateway airtimeSeller;

    User sender;
    User recipient;
    String friendAccount;
    String bankAccount;

    @BeforeEach
    void setUp() {
        bank.reset();
        // The pretend bank forgets everything between tests, so our own records of it become old history.
        jdbc.update("UPDATE transaction_logs SET created_at = created_at - interval '30 days',"
                + " status = CASE WHEN status IN ('PENDING', 'PROCESSING') THEN 'FAILED' ELSE status END");
        config.set(SystemConfigService.RUBIES_REVENUE_ACCOUNT_NUMBER, OUR_FEE_ACCOUNT, "transfer test");
        config.set(SystemConfigService.BUDGET_CREATION_FEE, "0", "transfer test");
        sender = customer("Ada", new BigDecimal("100000"));
        recipient = customer("Bola", BigDecimal.ZERO);
        friendAccount = wallets.findByUserId(recipient.getId()).orElseThrow().getAccountNumber();
        bankAccount = "01" + ThreadLocalRandom.current().nextLong(10_000_000L, 99_999_999L);
    }

    // ── Every place money can be sent from ──────────────────────────────────

    enum From {
        WALLET_TO_BANK, ENVELOPE_TO_BANK, SAVINGS_TO_BANK, WALLET_TO_FRIEND, ENVELOPE_TO_FRIEND, SAVINGS_TO_FRIEND;

        boolean toFriend() {
            return name().endsWith("FRIEND");
        }
    }

    /** One way of sending, with money in it. {@code source} is the envelope or the pot, null for the wallet. */
    record Way(From from, Long source) {
    }

    Way ready(From from) {
        return new Way(from, switch (from) {
            case ENVELOPE_TO_BANK, ENVELOPE_TO_FRIEND -> envelopeWithMoney("10000");
            case SAVINGS_TO_BANK, SAVINGS_TO_FRIEND -> maturedPot("10000").getId();
            default -> null;
        });
    }

    MvcResult send(Way way, String amount, String code) throws Exception {
        return send(way, amount, code, "1234");
    }

    MvcResult send(Way way, String amount, String code, String pin) throws Exception {
        String toBank = "{\"amount\":" + amount + ",\"transactionPin\":\"" + pin + "\",\"bankCode\":\"058\","
                + "\"bankName\":\"GTBank\",\"accountNumber\":\"" + bankAccount + "\",\"accountName\":\"ADA OKAFOR\"}";
        String toFriend = "{\"recipientIdentity\":\"" + recipient.getEmail() + "\",\"amount\":" + amount
                + ",\"transactionPin\":\"" + pin + "\"";
        return switch (way.from()) {
            case WALLET_TO_BANK -> ask("/wallets/withdraw", toBank, code);
            case SAVINGS_TO_BANK -> ask("/savings/" + way.source() + "/transfer/bank", toBank, code);
            case ENVELOPE_TO_BANK -> ask("/envelopes/" + way.source() + "/transfer-external",
                    "{\"externalAccount\":{\"accountNumber\":\"" + bankAccount + "\",\"bankCode\":\"058\","
                            + "\"bankName\":\"GTBank\",\"recipientName\":\"Ada Okafor\"},\"amount\":" + amount
                            + ",\"withdrawalReason\":\"Rent\",\"transactionPin\":\"" + pin + "\"}", code);
            case WALLET_TO_FRIEND -> ask("/wallets/transfer/p2p", toFriend + "}", code);
            case ENVELOPE_TO_FRIEND -> ask("/envelopes/transfer/p2p",
                    toFriend + ",\"sourceEnvelopeId\":" + way.source() + "}", code);
            case SAVINGS_TO_FRIEND -> ask("/savings/" + way.source() + "/transfer/p2p", toFriend + "}", code);
        };
    }

    MvcResult ask(String path, String body, String code) throws Exception {
        return ask(sender, path, body, code);
    }

    MvcResult ask(User who, String path, String body, String code) throws Exception {
        var request = post(path)
                .with(user(who.getEmail()).roles("USER")).contentType(MediaType.APPLICATION_JSON).content(body);
        if (code != null) {
            request.header("X-Transfer-Code", code);
        }
        return mvc.perform(request).andReturn();
    }

    /** Money that truly reached the person or bank account this way sends to. */
    List<FakeBank.Payment> arrived(Way way) {
        return bank.paidTo(way.from().toFriend() ? friendAccount : bankAccount);
    }

    static String newCode() {
        return UUID.randomUUID().toString();
    }

    // ── What the app is told ────────────────────────────────────────────────

    String whatHappenedTo(String code) throws Exception {
        return json(mvc.perform(get("/transfers/" + code).with(user(sender.getEmail()).roles("USER"))).andReturn())
                .path("transferStatus").asText();
    }

    static JsonNode json(MvcResult r) throws Exception {
        return JSON.readTree(r.getResponse().getContentAsString());
    }

    static void assertAccepted(MvcResult r) throws Exception {
        assertEquals(2, r.getResponse().getStatus() / 100, show(r));
    }

    static String show(MvcResult r) throws Exception {
        return r.getResponse().getStatus() + " " + r.getResponse().getContentAsString();
    }

    // ── What the customer has ───────────────────────────────────────────────

    /** Everything that is still this person's: wallet, envelopes without the held part, fee reserve and pots. */
    BigDecimal canSpend() {
        return jdbc.queryForObject("""
                SELECT (SELECT balance FROM wallets WHERE user_id = ?)
                     + COALESCE((SELECT sum(e.total_remaining_amount - COALESCE(e.held_amount, 0)) FROM envelopes e
                                 JOIN budgets b ON b.id = e.budget_id WHERE b.user_id = ?), 0)
                     + COALESCE((SELECT balance FROM fee_reserves WHERE user_id = ?), 0)
                     + COALESCE((SELECT sum(current_balance) FROM savings_goals WHERE user_id = ?), 0)
                """, BigDecimal.class, sender.getId(), sender.getId(), sender.getId(), sender.getId());
    }

    BigDecimal balance(User u) {
        return jdbc.queryForObject("SELECT balance FROM wallets WHERE user_id = ?", BigDecimal.class, u.getId());
    }

    static void assertMoney(String expected, BigDecimal actual, String why) {
        assertMoney(new BigDecimal(expected), actual, why);
    }

    static void assertMoney(BigDecimal expected, BigDecimal actual, String why) {
        assertEquals(0, expected.compareTo(actual), why + " (expected " + expected + " but was " + actual + ")");
    }

    /** Moves this person's transfers into the past, as if this much time went by. */
    void makeOlder(User u, String howMuch) {
        for (String table : List.of("transaction_logs", "withdrawals", "transfer_codes")) {
            jdbc.update("UPDATE " + table + " SET created_at = created_at - CAST(? AS interval) WHERE user_id = ?",
                    howMuch, u.getId());
        }
    }

    /** Some things finish on another thread. */
    static void eventually(String what, java.util.function.BooleanSupplier done) throws InterruptedException {
        for (int i = 0; i < 100; i++) {
            if (done.getAsBoolean()) {
                return;
            }
            Thread.sleep(50);
        }
        fail("not in time: " + what);
    }

    // ── People, budgets and pots ────────────────────────────────────────────

    User customer(String name, BigDecimal balance) {
        User u = new User();
        u.setEmail("once-" + UUID.randomUUID().toString().substring(0, 12) + "@example.test");
        u.setPhone("0817" + ThreadLocalRandom.current().nextInt(1_000_000, 9_999_999));
        u.setPassword("not-used");
        u.setRole(Role.USER);
        u.setVerified(true);
        u.setCreatedAt(LocalDateTime.now().minusDays(60));
        u.setProfileData(new HashMap<>(Map.of("name", name)));
        u.setTransactionPin(PIN_HASH);
        u = users.saveAndFlush(u);
        Wallet w = new Wallet();
        w.setUser(u);
        w.setBalance(balance);
        w.setStatus(WalletStatus.ACTIVE);
        w.setAccountNumber("7" + ThreadLocalRandom.current().nextLong(100_000_000L, 999_999_999L));
        w.setProviderName("RUBIES");
        w.setProviderWalletRef(w.getAccountNumber());
        w.setUpdatedAt(LocalDateTime.now());
        wallets.saveAndFlush(w);
        return u;
    }

    Long envelopeWithMoney(String total) {
        EnvelopeRequest food = new EnvelopeRequest();
        food.setName("Food");
        food.setPercentage(new BigDecimal("100"));
        food.setConditions(new HashMap<>(Map.of("category", "Food", "type", "emergency")));
        BudgetRequest r = new BudgetRequest();
        r.setName("Once budget");
        r.setTotalAmount(new BigDecimal(total));
        r.setStartDate(LocalDate.now());
        r.setEndDate(LocalDate.now().plusDays(29));
        r.setEnvelopes(List.of(food));
        r.setTermsAccepted(true);
        budgetService.createBudget(r, sender.getEmail());
        return jdbc.queryForObject("SELECT min(e.id) FROM envelopes e WHERE e.budget_id ="
                + " (SELECT max(id) FROM budgets WHERE user_id = ?)", Long.class, sender.getId());
    }

    Long budgetOf(Long envelopeId) {
        return jdbc.queryForObject("SELECT budget_id FROM envelopes WHERE id = ?", Long.class, envelopeId);
    }

    SavingsGoal maturedPot(String balance) {
        SavingsGoal g = new SavingsGoal();
        g.setUser(sender);
        g.setName("Rent pot");
        g.setTargetAmount(new BigDecimal(balance));
        g.setCurrentBalance(new BigDecimal(balance));
        g.setAccruedInterest(BigDecimal.ZERO);
        g.setStartDate(LocalDate.now().minusMonths(3));
        g.setMaturityDate(LocalDate.now().minusDays(1));
        g.setStatus(SavingsStatus.MATURED);
        g.setCreatedAt(LocalDateTime.now().minusMonths(3));
        g.setUpdatedAt(LocalDateTime.now());
        return goals.saveAndFlush(g);
    }
}
