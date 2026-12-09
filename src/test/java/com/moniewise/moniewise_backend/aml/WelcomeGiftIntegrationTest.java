package com.moniewise.moniewise_backend.aml;

import com.google.api.client.json.gson.GsonFactory;
import com.google.firebase.messaging.FirebaseMessaging;
import com.google.firebase.messaging.Message;
import com.moniewise.moniewise_backend.config.IncompleteSignupLifecycleManager;
import com.moniewise.moniewise_backend.dto.request.BudgetRequest;
import com.moniewise.moniewise_backend.dto.request.EnvelopeRequest;
import com.moniewise.moniewise_backend.entity.User;
import com.moniewise.moniewise_backend.entity.Wallet;
import com.moniewise.moniewise_backend.enums.WalletStatus;
import com.moniewise.moniewise_backend.repository.WalletRepository;
import com.moniewise.moniewise_backend.service.BudgetService;
import com.moniewise.moniewise_backend.enums.Role;
import com.moniewise.moniewise_backend.repository.UserRepository;
import com.moniewise.moniewise_backend.service.NotificationService;
import com.moniewise.moniewise_backend.service.SystemConfigService;
import com.moniewise.moniewise_backend.service.WelcomeGiftService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * The welcome gift against real PostgreSQL: the gift card endpoint, the
 * picture it points to, and the daily push job down to the message handed
 * to Firebase (replaced, so nothing is really sent).
 * Skipped unless AML_IT=true; see scripts/run-aml-integration-tests.sh.
 */
@SpringBootTest
@AutoConfigureMockMvc
@EnabledIfEnvironmentVariable(named = "AML_IT", matches = "true")
class WelcomeGiftIntegrationTest {

    @Autowired private MockMvc mvc;
    @Autowired private UserRepository users;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private SystemConfigService config;
    @Autowired private WelcomeGiftService gifts;
    @Autowired private NotificationService notifications;

    @Autowired private BudgetService budgetService;
    @Autowired private WalletRepository wallets;
    @Autowired private IncompleteSignupLifecycleManager onboarding;

    @MockBean private FirebaseMessaging firebase;

    private String feeBefore;

    @BeforeEach
    void feeIs200() {
        feeBefore = config.getString(SystemConfigService.BUDGET_CREATION_FEE, null);
        config.set(SystemConfigService.BUDGET_CREATION_FEE, "200", "welcome gift test");
    }

    @AfterEach
    void restoreFee() {
        config.set(SystemConfigService.BUDGET_CREATION_FEE, feeBefore == null ? "0" : feeBefore, "welcome gift test");
    }

    private User joined(long daysAgo) {
        String tag = UUID.randomUUID().toString().substring(0, 8);
        User u = new User();
        u.setEmail("gift-it-" + tag + "@example.test");
        u.setPhone("0806" + ThreadLocalRandom.current().nextInt(1_000_000, 9_999_999));
        u.setPassword("not-used");
        u.setRole(Role.USER);
        u.setVerified(true);
        u.setCreatedAt(LocalDateTime.now().minusDays(daysAgo).minusHours(2));
        u.setProfileData(new HashMap<>(Map.of("name", "CHIOMA EZE")));
        u = users.saveAndFlush(u);
        jdbc.update("INSERT INTO user_device_tokens (user_id, fcm_token, device_platform, device_id, active, created_at, last_seen_at, push_failure_count) "
                + "VALUES (?, ?, 'ANDROID', ?, true, now(), now(), 0)", u.getId(), "gift-token-" + tag, "phone-" + tag);
        return u;
    }

    private static String json(Message m) {
        try {
            return GsonFactory.getDefaultInstance().toString(m);
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void aNewCustomerSeesTheGift() throws Exception {
        User u = joined(1);
        mvc.perform(get("/users/welcome-gift").with(user(u.getEmail()).roles("USER")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.eligible").value(true))
                .andExpect(jsonPath("$.amount").value(200))
                .andExpect(jsonPath("$.imageUrl").value("/images/welcome-gift.jpg"))
                .andExpect(jsonPath("$.claimRoute").value("/create_budget"));
    }

    @Test
    void anOlderCustomerDoesNot() throws Exception {
        User u = joined(31);
        mvc.perform(get("/users/welcome-gift").with(user(u.getEmail()).roles("USER")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.eligible").value(false))
                .andExpect(jsonPath("$.amount").doesNotExist());
    }

    @Test
    void thePictureIsServedWithoutSigningIn() throws Exception {
        mvc.perform(get("/images/welcome-gift.jpg"))
                .andExpect(status().isOk())
                .andExpect(content().contentType("image/jpeg"));
    }

    @Test
    void theDailyJobSendsTheDueGiftPushOnceAndItOpensBudgetSetup() throws Exception {
        User u = joined(3);

        gifts.sendDuePushes();
        gifts.sendDuePushes(); // a second run the same day sends nothing more

        List<Long> events = jdbc.queryForList(
                "SELECT id FROM outbox_events WHERE user_id = ? AND event_type = 'WELCOME_GIFT'", Long.class, u.getId());
        assertEquals(1, events.size(), "one gift push queued");
        notifications.deliverOutboxEvent(events.get(0));

        ArgumentCaptor<Message> sent = ArgumentCaptor.forClass(Message.class);
        verify(firebase, atLeastOnce()).send(sent.capture());
        String json = sent.getAllValues().stream()
                .map(WelcomeGiftIntegrationTest::json)
                .filter(j -> j.contains("gift-token-"))
                .filter(j -> j.contains("Your gift is waiting"))
                .findFirst()
                .orElseThrow(() -> new AssertionError("no gift push sent"));
        assertTrue(json.contains("We saved a free gift just for you. Tap to claim it."), json);
        assertTrue(json.contains("/create_budget"), "opens budget setup: " + json);
        assertEquals(0, jdbc.queryForObject(
                "SELECT count(*) FROM notifications WHERE user_id = ?", Integer.class, u.getId()),
                "gift pushes stay out of the inbox");
    }

    private Wallet walletWith(User u, String balance) {
        Wallet w = new Wallet();
        w.setUser(u);
        w.setBalance(new BigDecimal(balance));
        w.setStatus(WalletStatus.ACTIVE);
        w.setAccountNumber("9" + ThreadLocalRandom.current().nextLong(100_000_000L, 999_999_999L));
        w.setProviderName("RUBIES");
        w.setProviderWalletRef(w.getAccountNumber());
        w.setUpdatedAt(LocalDateTime.now());
        return wallets.saveAndFlush(w);
    }

    private BudgetRequest budget(String name) {
        EnvelopeRequest food = new EnvelopeRequest();
        food.setName("Food");
        food.setPercentage(new BigDecimal("100"));
        food.setConditions(new HashMap<>(Map.of("category", "Food", "type", "monthly", "limit", 10000)));
        BudgetRequest r = new BudgetRequest();
        r.setName(name);
        r.setTotalAmount(new BigDecimal("10000"));
        r.setStartDate(LocalDate.now());
        r.setEndDate(LocalDate.now().plusDays(29));
        r.setEnvelopes(List.of(food));
        r.setTermsAccepted(true);
        return r;
    }

    private int events(User u, String type) {
        return jdbc.queryForObject("SELECT count(*) FROM outbox_events WHERE user_id = ? AND event_type = ?",
                Integer.class, u.getId(), type);
    }

    /** The whole claim: the first budget is free, says "Gift claimed" once, and the gift is gone. */
    @Test
    void creatingTheFirstBudgetClaimsTheGiftOnce() throws Exception {
        User u = joined(2);
        Wallet w = walletWith(u, "30000");

        budgetService.createBudget(budget("First budget"), u.getEmail());

        // Money out = the budget + the transfer-fee reserve every budget keeps. No setup fee.
        BigDecimal after = wallets.findById(w.getId()).orElseThrow().getBalance();
        BigDecimal reserve = jdbc.queryForObject(
                "SELECT COALESCE(SUM(initial_amount), 0) FROM fee_reserves WHERE user_id = ?", BigDecimal.class, u.getId());
        assertEquals(0, new BigDecimal("20000").subtract(reserve).compareTo(after),
                "no setup fee on the first budget: balance " + after + ", reserve " + reserve);
        assertEquals(1, events(u, "WELCOME_GIFT_CLAIMED"));
        String payload = jdbc.queryForObject(
                "SELECT CAST(payload AS text) FROM outbox_events WHERE user_id = ? AND event_type = 'WELCOME_GIFT_CLAIMED'",
                String.class, u.getId());
        assertTrue(payload.contains("Your ₦200 gift covered the setup fee on your first budget."), payload);

        mvc.perform(get("/users/welcome-gift").with(user(u.getEmail()).roles("USER")))
                .andExpect(jsonPath("$.eligible").value(false));
        gifts.sendDuePushes();
        assertEquals(0, events(u, "WELCOME_GIFT"), "no gift pushes once they have a budget");

        budgetService.createBudget(budget("Second budget"), u.getEmail());
        assertEquals(1, events(u, "WELCOME_GIFT_CLAIMED"), "said once only");
    }

    /** The 2-hourly "finish your setup" push stops while a gift can be claimed, and comes back without one. */
    @Test
    void theOldOnboardingPushPausesOnlyWhileThereIsAGift() {
        User u = joined(1); // no wallet, no KYC: an incomplete sign-up

        onboarding.pushIncompleteSignups();
        assertEquals(0, events(u, "ONBOARDING_REMINDER"), "the gift pushes replace it");

        config.set(SystemConfigService.BUDGET_CREATION_FEE, "0", "welcome gift test");
        onboarding.pushIncompleteSignups();
        assertEquals(1, events(u, "ONBOARDING_REMINDER"), "no gift, so the old push goes out");
    }
}
