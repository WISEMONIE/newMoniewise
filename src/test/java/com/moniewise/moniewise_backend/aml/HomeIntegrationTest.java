package com.moniewise.moniewise_backend.aml;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.firebase.messaging.FirebaseMessaging;
import com.moniewise.moniewise_backend.dto.request.BudgetRequest;
import com.moniewise.moniewise_backend.dto.request.EnvelopeRequest;
import com.moniewise.moniewise_backend.dto.request.P2PTransferRequest;
import com.moniewise.moniewise_backend.entity.User;
import com.moniewise.moniewise_backend.entity.Wallet;
import com.moniewise.moniewise_backend.enums.Role;
import com.moniewise.moniewise_backend.enums.WalletStatus;
import com.moniewise.moniewise_backend.repository.NotificationRepository;
import com.moniewise.moniewise_backend.repository.UserRepository;
import com.moniewise.moniewise_backend.repository.WalletRepository;
import com.moniewise.moniewise_backend.security.JwtUtil;
import com.moniewise.moniewise_backend.service.AuthSessionService;
import com.moniewise.moniewise_backend.service.BudgetService;
import com.moniewise.moniewise_backend.service.EnvelopeService;
import com.moniewise.moniewise_backend.service.SystemConfigService;
import com.moniewise.moniewise_backend.service.UserService;
import com.moniewise.moniewise_backend.service.WalletOpeningService;
import com.moniewise.moniewise_backend.service.WalletService;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.CannotCreateTransactionException;

import javax.persistence.EntityManagerFactory;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * GET /home, called with a real sign-in token so the security checks run too.
 * Skipped unless AML_IT=true; see scripts/run-aml-integration-tests.sh.
 */
@SpringBootTest(properties = "spring.jpa.properties.hibernate.generate_statistics=true")
@AutoConfigureMockMvc
@EnabledIfEnvironmentVariable(named = "AML_IT", matches = "true")
class HomeIntegrationTest {

    /** Each part of the home answer, and the endpoint it must match. */
    private static final Map<String, String> PARTS = new LinkedHashMap<>();
    static {
        PARTS.put("wallet", "/wallets");
        PARTS.put("dashboard", "/budgets/dashboard");
        PARTS.put("profile", "/users/me");
        PARTS.put("unread", "/notifications/unread-count");
        PARTS.put("feeReserve", "/wallets/fee-reserve");
    }

    @Autowired private MockMvc mvc;
    @Autowired private ObjectMapper json;
    @Autowired private UserRepository users;
    @Autowired private WalletRepository wallets;
    @Autowired private UserService userService;
    @Autowired private EnvelopeService envelopes;
    @Autowired private AuthSessionService sessions;
    @Autowired private JwtUtil jwt;
    @Autowired private SystemConfigService config;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private EntityManagerFactory entityManagers;
    @SpyBean private BudgetService budgets;
    @SpyBean private WalletService walletService;
    @SpyBean private WalletOpeningService walletOpening;
    @SpyBean private NotificationRepository notifications;
    @SpyBean private StringRedisTemplate redis;
    @MockBean private FirebaseMessaging firebase;

    private User customer;
    private String token;

    @BeforeEach
    void customerWithABudget() throws Exception {
        customer = newUser("ADA OBI");
        token = signIn(customer);
        giveWallet(customer, "9" + ThreadLocalRandom.current().nextLong(100_000_000L, 999_999_999L), "100000");
        config.set(SystemConfigService.BUDGET_CREATION_FEE, "0", "home test");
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
        budgets.createBudget(r, customer.getEmail());
        waitForTheBudgetNotice();
    }

    private User newUser(String name) {
        User u = new User();
        u.setEmail("home-" + UUID.randomUUID().toString().substring(0, 8) + "@example.test");
        u.setPhone("0805" + ThreadLocalRandom.current().nextInt(1_000_000, 9_999_999));
        u.setPassword("not-used");
        u.setRole(Role.USER);
        u.setVerified(true);
        u.setCreatedAt(LocalDateTime.now().minusDays(40));
        u.setProfileData(new HashMap<>(Map.of("name", name)));
        return users.saveAndFlush(u);
    }

    private void giveWallet(User u, String accountNumber, String balance) {
        Wallet w = new Wallet();
        w.setUser(u);
        w.setBalance(new BigDecimal(balance));
        w.setStatus(WalletStatus.ACTIVE);
        w.setAccountNumber(accountNumber);
        w.setProviderName("RUBIES");
        w.setProviderWalletRef("REF-" + u.getId());
        wallets.saveAndFlush(w);
    }

    private String signIn(User u) {
        return jwt.generateToken(userService.buildUserDetails(u), sessions.createSession(u));
    }

    /**
     * "Your budget is ready" is saved in the background. Arriving later it would
     * change the count between two calls, or use a spy while a test sets it up.
     */
    private void waitForTheBudgetNotice() throws InterruptedException {
        for (int i = 0; i < 100; i++) {
            Integer saved = jdbc.queryForObject(
                    "SELECT count(*) FROM notifications WHERE user_id = ?", Integer.class, customer.getId());
            if (saved != null && saved > 0) break;
            Thread.sleep(100);
        }
        Thread.sleep(200); // the push after it
    }

    private BigDecimal balanceInDatabase() {
        BigDecimal balance = jdbc.queryForObject(
                "SELECT balance FROM wallets WHERE user_id = ?", BigDecimal.class, customer.getId());
        assertTrue(balance.signum() > 0);
        return balance;
    }

    private MockHttpServletResponse call(String path, String bearer) throws Exception {
        var request = get(path);
        if (bearer != null) request.header("Authorization", "Bearer " + bearer);
        return mvc.perform(request).andReturn().getResponse();
    }

    private JsonNode ok(String path) throws Exception {
        MockHttpServletResponse res = call(path, token);
        assertEquals(200, res.getStatus(), path);
        return json.readTree(res.getContentAsString());
    }

    @Test
    void everyPartIsTheSameAsItsOwnEndpoint() throws Exception {
        JsonNode home = ok("/home");
        assertEquals(0, home.get("missing").size(), home.get("missing").toString());
        for (Map.Entry<String, String> part : PARTS.entrySet()) {
            assertEquals(ok(part.getValue()), home.get(part.getKey()), part.getKey());
        }
        assertEquals("December", home.at("/dashboard/budgets/active/0/name").asText());
        assertEquals(0, balanceInDatabase().compareTo(home.at("/wallet/balance").decimalValue()));
        assertEquals(0, new BigDecimal("100000").compareTo(home.at("/wallet/totalHoldings").decimalValue()));
    }

    @Test
    void oneFailedPartDoesNotHideTheOthersOrShowZero() throws Exception {
        doThrow(new IllegalStateException("budgets down")).when(budgets).getDashboard(any());
        doThrow(new IllegalStateException("count down")).when(notifications).countByUserIdAndIsReadFalse(any());
        JsonNode home = ok("/home");
        assertEquals(json.readTree("[\"dashboard\",\"unread\"]"), home.get("missing"));
        assertFalse(home.has("dashboard"));
        assertFalse(home.has("unread"));
        assertEquals(0, balanceInDatabase().compareTo(home.at("/wallet/balance").decimalValue()));
        assertTrue(home.has("profile"));
    }

    @Test
    void aBalanceThatCannotBeReadIsMissingNotZero() throws Exception {
        doThrow(new IllegalStateException("db slow")).when(walletService).getHoldings(anyLong());
        JsonNode home = ok("/home");
        assertEquals(json.readTree("[\"wallet\"]"), home.get("missing"));
        assertFalse(home.has("wallet"));
    }

    @Test
    void noDatabaseStopsAtTheFirstPartInsteadOfWaitingFiveTimes() throws Exception {
        clearInvocations(budgets);
        doThrow(new CannotCreateTransactionException("no connection")).when(walletService).getWalletByUserId(anyLong());
        MockHttpServletResponse r = call("/home", token);
        assertEquals(503, r.getStatus());
        assertEquals(json.readTree("{\"missing\":[\"wallet\",\"dashboard\",\"profile\",\"unread\",\"feeReserve\"]}"),
                json.readTree(r.getContentAsString()));
        verify(budgets, never()).getDashboard(any());
    }

    @Test
    void noAccountNumberYetNeverWaitsForTheBank() throws Exception {
        User noWallet = newUser("NO WALLET");
        User noNumber = newUser("NO NUMBER");
        giveWallet(noNumber, null, "0");
        for (User u : List.of(noWallet, noNumber)) {
            clearInvocations(walletOpening);
            JsonNode home = json.readTree(call("/home", signIn(u)).getContentAsString());
            assertEquals(json.readTree("[\"wallet\"]"), home.get("missing"));
            assertTrue(home.has("dashboard"));
            verify(walletOpening, never()).tryOpenFromVerifiedKyc(any(), any());
        }
    }

    /** Monnie moves on the moment they do: nothing here may come from a saved copy. */
    @Test
    void monnieSpeaksToTheStepANewPersonIsOn() throws Exception {
        User person = newUser("NEW PERSON");
        person.getProfileData().put("firstName", "Bisi");
        users.saveAndFlush(person);
        String bearer = signIn(person);
        assertEquals("Bisi, open your account", monnie(bearer).get("title").asText());

        giveWallet(person, "8" + ThreadLocalRandom.current().nextLong(100_000_000L, 999_999_999L), "0");
        JsonNode fund = monnie(bearer);
        assertEquals("stage_money", fund.get("source").asText());
        assertEquals("fund_wallet", fund.get("actionType").asText());

        jdbc.update("UPDATE wallets SET balance = 700 WHERE user_id = ?", person.getId());
        JsonNode plan = monnie(bearer);
        assertEquals("stage_budget", plan.get("source").asText());
        assertEquals(3, plan.get("variants").size());

        assertFalse(monnie(token).get("source").asText().startsWith("stage_"), "has a budget already");
    }

    private JsonNode monnie(String bearer) throws Exception {
        MockHttpServletResponse r = call("/ai/dashboard-next-action", bearer);
        assertEquals(200, r.getStatus());
        return json.readTree(r.getContentAsString());
    }

    @Test
    void theBalanceIsCurrentAfterMoneyMoves() throws Exception {
        ok("/home");
        jdbc.update("UPDATE wallets SET balance = 250 WHERE user_id = ?", customer.getId());
        assertEquals(0, new BigDecimal("250").compareTo(ok("/home").at("/wallet/balance").decimalValue()));
    }

    /** Sending to a friend from a budget used to leave its card on the old amount. */
    @Test
    void theBudgetCardShowsWhatIsReallyLeft() throws Exception {
        User friend = newUser("BOLA ADE");
        giveWallet(friend, null, "0");
        jdbc.update("UPDATE wallets SET provider_name = 'INTERNAL', provider_wallet_ref = NULL WHERE user_id = ?", friend.getId());
        jdbc.update("UPDATE users SET transaction_pin = ? WHERE id = ?", new BCryptPasswordEncoder(4).encode("1234"), customer.getId());
        P2PTransferRequest send = new P2PTransferRequest();
        send.setSourceEnvelopeId(jdbc.queryForObject(
                "SELECT e.id FROM envelopes e JOIN budgets b ON b.id = e.budget_id WHERE b.user_id = ?", Long.class, customer.getId()));
        send.setRecipientIdentity(friend.getEmail());
        send.setAmount(new BigDecimal("3000"));
        send.setTransactionPin("1234");
        envelopes.transferToMonieWiseUser(send, customer.getEmail());

        JsonNode card = ok("/home").at("/dashboard/budgets/active/0");
        assertEquals(0, new BigDecimal("7000").compareTo(card.get("remainingAmount").decimalValue()), card.toString());
        assertEquals(0, new BigDecimal("3000").compareTo(card.get("spentAmount").decimalValue()), card.toString());
    }

    /** The list and the budget's own page must be able to say the same amount left. */
    @Test
    void theBudgetCardSaysHowMuchIsBeingSent() throws Exception {
        JsonNode before = ok("/home").at("/dashboard/budgets/active/0");
        assertEquals(0, BigDecimal.ZERO.compareTo(before.get("beingSent").decimalValue()), before.toString());
        jdbc.update("UPDATE envelopes SET held_amount = 1500.50 WHERE budget_id IN (SELECT id FROM budgets WHERE user_id = ?)", customer.getId());

        JsonNode card = ok("/home").at("/dashboard/budgets/active/0");
        assertEquals(0, new BigDecimal("1500.50").compareTo(card.get("beingSent").decimalValue()), card.toString());
        assertEquals(0, before.get("remainingAmount").decimalValue().compareTo(card.get("remainingAmount").decimalValue()), card.toString());
        assertEquals(0, BigDecimal.ZERO.compareTo(card.get("spentAmount").decimalValue()), card.toString());
    }

    @Test
    void onlyTheSignedInUserSeesTheirOwnHome() throws Exception {
        assertEquals(401, call("/home", null).getStatus());
        assertEquals(401, call("/home", "not.a.token").getStatus());
        User other = newUser("BOLA ADE");
        String otherToken = signIn(other);
        giveWallet(other, "9" + ThreadLocalRandom.current().nextLong(100_000_000L, 999_999_999L), "77");
        JsonNode theirs = json.readTree(call("/home", otherToken).getContentAsString());
        assertEquals(other.getEmail(), theirs.at("/profile/email").asText());
        assertEquals(0, new BigDecimal("77").compareTo(theirs.at("/wallet/balance").decimalValue()));

        String old = token;
        signIn(customer); // signing in on another phone ends the first session
        assertEquals(401, call("/home", old).getStatus());
    }

    @Test
    void itCostsLessThanTheFiveRequestsAndNeverWaitsOnRedis() throws Exception {
        Statistics db = entityManagers.unwrap(SessionFactory.class).getStatistics();
        ok("/app/config"); // settings are now in memory, for both sides of the comparison
        db.clear();
        int separateBytes = 0;
        for (String path : PARTS.values()) separateBytes += call(path, token).getContentAsByteArray().length;
        long separate = db.getPrepareStatementCount();
        db.clear();
        clearInvocations(redis);
        int homeBytes = call("/home", token).getContentAsByteArray().length;
        long together = db.getPrepareStatementCount();
        verifyNoInteractions(redis);
        System.out.println("[HOME] database reads separate=" + separate + " home=" + together
                + " body bytes separate=" + separateBytes + " home=" + homeBytes);
        assertTrue(together < separate, together + " vs " + separate);
    }
}
