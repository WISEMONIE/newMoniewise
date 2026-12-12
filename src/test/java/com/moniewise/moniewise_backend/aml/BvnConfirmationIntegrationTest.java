package com.moniewise.moniewise_backend.aml;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.firebase.messaging.FirebaseMessaging;
import com.moniewise.moniewise_backend.dto.response.BvnVerificationResultDto;
import com.moniewise.moniewise_backend.entity.User;
import com.moniewise.moniewise_backend.enums.Gender;
import com.moniewise.moniewise_backend.enums.Role;
import com.moniewise.moniewise_backend.exception.BvnProviderUnavailableException;
import com.moniewise.moniewise_backend.exception.WalletProvisioningException;
import com.moniewise.moniewise_backend.psp.rubies.RubiesGateway;
import com.moniewise.moniewise_backend.repository.UserRepository;
import com.moniewise.moniewise_backend.security.JwtUtil;
import com.moniewise.moniewise_backend.service.AuthSessionService;
import com.moniewise.moniewise_backend.service.BvnConfirmationService;
import com.moniewise.moniewise_backend.service.SecureWavePaymentProvider;
import com.moniewise.moniewise_backend.service.SystemConfigService;
import com.moniewise.moniewise_backend.service.UserService;
import com.moniewise.moniewise_backend.service.WalletOpeningService;
import com.moniewise.moniewise_backend.utils.DateOfBirth;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * "Is this you?": the BVN check, the answer, and every way the app can vanish
 * in between. Real HTTP layer, sign-in, database and saving; only the BVN
 * checker and the bank are pretend.
 * Skipped unless AML_IT=true; see scripts/run-aml-integration-tests.sh.
 */
@SpringBootTest
@AutoConfigureMockMvc
@EnabledIfEnvironmentVariable(named = "AML_IT", matches = "true")
class BvnConfirmationIntegrationTest {

    @Autowired private MockMvc mvc;
    @Autowired private ObjectMapper json;
    @Autowired private UserRepository users;
    @Autowired private UserService userService;
    @Autowired private AuthSessionService sessions;
    @Autowired private JwtUtil jwt;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private WalletOpeningService opening;
    @Autowired private BvnConfirmationService confirmations;
    @Autowired private SystemConfigService config;
    @SpyBean private SecureWavePaymentProvider checker;
    @SpyBean private RubiesGateway bank;
    @MockBean private FirebaseMessaging firebase;

    private User ada;
    private String token;
    private String bvn;

    @BeforeEach
    void setUp() {
        config.set(SystemConfigService.PSP_ACTIVE, "RUBIES", "bvn test");
        ada = newUser();
        token = signIn(ada);
        bvn = newBvn();
        doAnswer(i -> {
            BvnVerificationResultDto r = new BvnVerificationResultDto();
            r.setBvnNumber(i.getArgument(2));
            r.setFirstName("ADA");
            r.setLastName("OBI");
            r.setGender("Female");
            r.setDateOfBirth("12-Apr-1995");
            r.setNin("99999999999");
            return r;
        }).when(checker).verifyBvn(any(), any(), anyString());
        bankWorks();
    }

    private void bankWorks() {
        doAnswer(i -> new HashMap<>(Map.of(
                "accountNumber", "9" + ThreadLocalRandom.current().nextLong(100_000_000L, 999_999_999L),
                "accountName", "ADA OBI", "bank", "Rubies MFB", "bankCode", "090175",
                "providerCustomerRef", "C", "providerWalletRef", UUID.randomUUID().toString())))
                .when(bank).createVirtualAccount(any(User.class));
    }

    private void bankDown() {
        doThrow(WalletProvisioningException.providerUnavailable("timeout"))
                .when(bank).createVirtualAccount(any(User.class));
    }

    private User newUser() {
        User u = new User();
        u.setEmail("bvn-" + UUID.randomUUID().toString().substring(0, 8) + "@example.test");
        u.setPhone("0806" + ThreadLocalRandom.current().nextInt(1_000_000, 9_999_999));
        u.setPassword("not-used");
        u.setRole(Role.USER);
        u.setVerified(true);
        u.setCreatedAt(LocalDateTime.now());
        u.setProfileData(new HashMap<>(Map.of("name", "adaeze", "occupation", "Trader")));
        return users.saveAndFlush(u);
    }

    private static String newBvn() {
        return "2" + ThreadLocalRandom.current().nextLong(1_000_000_000L, 9_999_999_999L);
    }

    private String signIn(User u) {
        return jwt.generateToken(userService.buildUserDetails(u), sessions.createSession(u));
    }

    private MockHttpServletResponse send(MockHttpServletRequestBuilder request, Object body, String bearer)
            throws Exception {
        if (body != null) request.contentType("application/json").content(json.writeValueAsString(body));
        if (bearer != null) request.header("Authorization", "Bearer " + bearer);
        return mvc.perform(request).andReturn().getResponse();
    }

    private JsonNode ok(MockHttpServletResponse r) throws Exception {
        assertEquals(200, r.getStatus(), r.getContentAsString());
        return json.readTree(r.getContentAsString());
    }

    private JsonNode check(String number) throws Exception {
        return ok(send(post("/api/kyc/bvn/verify"), Map.of("bvn", number, "askFirst", true), token));
    }

    private MockHttpServletResponse confirm(String id) throws Exception {
        return send(post("/api/kyc/bvn/confirm"), id == null ? Map.of() : Map.of("confirmationId", id), token);
    }

    private JsonNode state() throws Exception {
        return ok(send(get("/api/kyc/bvn/state"), null, token));
    }

    private int count(String sql, Object... args) {
        Integer n = jdbc.queryForObject(sql, Integer.class, args);
        return n == null ? 0 : n;
    }

    private void nothingSaved(User u) {
        assertEquals(0, count("SELECT count(*) FROM kyc_profiles WHERE user_id = ?", u.getId()));
        assertEquals(0, count("SELECT count(*) FROM wallets WHERE user_id = ?", u.getId()));
        assertEquals(0, count("SELECT count(*) FROM users WHERE id = ? AND bvn IS NOT NULL", u.getId()));
    }

    @Test
    void nothingOpensBeforeYes() throws Exception {
        assertEquals("NONE", state().get("state").asText());
        JsonNode ask = check(bvn);

        assertEquals("CONFIRM", ask.get("state").asText());
        assertEquals("ADA", ask.get("firstName").asText());
        assertEquals("OBI", ask.get("lastName").asText());
        assertEquals("1995-04-12", ask.get("dateOfBirth").asText());
        assertFalse(ask.toString().contains(bvn), "the BVN is never sent back");
        assertFalse(ask.toString().contains("99999999999"), "nor the NIN");

        // The two things that open accounts by themselves must leave it alone.
        opening.retryStuckOpenings();
        send(get("/wallets"), null, token);
        nothingSaved(ada);
        verify(bank, never()).createVirtualAccount(argThat(u -> u.getId().equals(ada.getId())));
        assertEquals("false", send(get("/api/kyc/status"), null, token).getContentAsString());
    }

    @Test
    void yesOpensTheAccountInThePersonsName() throws Exception {
        JsonNode done = ok(confirm(check(bvn).get("confirmationId").asText()));

        assertEquals("READY", done.get("state").asText());
        assertEquals("OPENED", done.at("/wallet/status").asText());
        assertEquals("READY", state().get("state").asText());
        JsonNode wallet = ok(send(get("/wallets"), null, token));
        assertTrue(wallet.get("accountNumber").asText().matches("\\d{10}"), wallet.toString());
        User saved = users.findById(ada.getId()).orElseThrow();
        assertEquals(bvn, saved.getBvn());
        assertEquals(Gender.FEMALE, saved.getGender());
        assertEquals("Ada Obi", saved.getProfileData().get("name"));
        assertEquals("1995-04-12", saved.getProfileData().get("dateOfBirth"));
        assertEquals(List.of(1995, 4, 12), saved.getProfileData().get("dob"));
        assertEquals("Trader", saved.getProfileData().get("occupation"), "other answers stay");
        assertEquals(0, count("SELECT count(*) FROM bvn_confirmations WHERE user_id = ?", ada.getId()));
    }

    /**
     * The app before "Is this you?" sent two requests: the check, then the
     * person's details to /users/profile. Both ways must leave the same data.
     */
    @Test
    void savesWhatTheOlderAppSaved() throws Exception {
        for (Map<String, Object> profile : List.<Map<String, Object>>of(
                Map.of("occupation", "Trader"),
                Map.of("name", "adaeze", "auth_provider", "google"),
                Map.of("name", "Tee Bakare", "firstName", "Tee", "lastName", "Bakare"))) {
            User before = newUser();
            before.setProfileData(new HashMap<>(profile));
            users.saveAndFlush(before);
            token = signIn(before);
            String oldBvn = newBvn();
            ok(send(post("/api/kyc/bvn/verify"), Map.of("bvn", oldBvn), token));
            ok(send(post("/users/profile"), Map.of("firstName", "Ada", "lastName", "Obi",
                    "bvn", oldBvn, "gender", "FEMALE", "dob", "1995-04-12"), token));

            User now = newUser();
            now.setProfileData(new HashMap<>(profile));
            users.saveAndFlush(now);
            token = signIn(now);
            ok(confirm(check(newBvn()).get("confirmationId").asText()));

            assertEquals(saved(before), saved(now), "started with " + profile);
        }
    }

    /** All that is stored about a person, without the parts that differ for everyone. */
    private Map<String, Object> saved(User u) throws Exception {
        Map<String, Object> all = new TreeMap<>();
        for (String table : List.of("users", "kyc_profiles", "wallets")) {
            Map<String, Object> row = jdbc.queryForMap("SELECT * FROM " + table + " WHERE "
                    + (table.equals("users") ? "id" : "user_id") + " = ?", u.getId());
            row.keySet().removeAll(List.of("id", "user_id", "bvn", "email", "phone", "created_at", "updated_at",
                    "account_number", "provider_wallet_ref", "opened_at", "last_balance_sync_at", "profile_data"));
            row.forEach((column, value) -> all.put(table + "." + column, String.valueOf(value)));
        }
        Map<String, Object> profile = new TreeMap<>(users.findById(u.getId()).orElseThrow().getProfileData());
        profile.computeIfPresent("dateOfBirth", (k, v) -> DateOfBirth.toIso(v.toString())); // was "12-Apr-1995"
        all.put("profile", json.writeValueAsString(profile));
        return all;
    }

    @Test
    void aNameTheyAlreadyUseStaysEvenWhenTheBankIsSlow() throws Exception {
        ada.setProfileData(new HashMap<>(Map.of("name", "Tee Bakare", "firstName", "Tee", "lastName", "Bakare")));
        users.saveAndFlush(ada);
        bankDown();
        ok(confirm(check(bvn).get("confirmationId").asText()));
        bankWorks();
        assertEquals("READY", ok(confirm(null)).get("state").asText());
        Map<String, Object> profile = users.findById(ada.getId()).orElseThrow().getProfileData();
        assertEquals("Tee Bakare", profile.get("name"));
        assertEquals("Tee", profile.get("firstName"));
        assertEquals("ADA", profile.get("bvnFirstName"), "the bank still gets the BVN name");
    }

    @Test
    void appClosedOnTheQuestionCarriesOnThere() throws Exception {
        JsonNode ask = check(bvn);
        token = signIn(ada); // reopened, signed in again
        assertEquals(ask, state());
        assertEquals("READY", ok(confirm(state().get("confirmationId").asText())).get("state").asText());
    }

    @Test
    void aLostCheckReplyIsNotPaidForTwice() throws Exception {
        JsonNode first = check(bvn);
        assertEquals(first, check(bvn));
        verify(checker, times(1)).verifyBvn(any(), any(), argThat(bvn::equals));
    }

    @Test
    void aLostYesReplyCanBeSentAgain() throws Exception {
        String id = check(bvn).get("confirmationId").asText();
        ok(confirm(id));
        assertEquals("READY", ok(confirm(id)).get("state").asText());
        assertEquals(1, count("SELECT count(*) FROM wallets WHERE user_id = ?", ada.getId()));
        verify(bank, times(1)).createVirtualAccount(argThat(u -> u.getId().equals(ada.getId())));
    }

    @Test
    void tappingYesManyTimesAtOnceOpensOneAccount() throws Exception {
        String id = check(bvn).get("confirmationId").asText();
        ExecutorService pool = Executors.newFixedThreadPool(8);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<MockHttpServletResponse>> all = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            all.add(pool.submit(() -> {
                go.await();
                return confirm(id);
            }));
        }
        go.countDown();
        for (Future<MockHttpServletResponse> f : all) assertEquals("READY", ok(f.get()).get("state").asText());
        pool.shutdown();
        assertEquals(1, count("SELECT count(*) FROM wallets WHERE user_id = ?", ada.getId()));
        assertEquals(1, count("SELECT count(*) FROM kyc_profiles WHERE user_id = ?", ada.getId()));
        verify(bank, times(1)).createVirtualAccount(argThat(u -> u.getId().equals(ada.getId())));
    }

    @Test
    void bankDownAfterYesStillEndsWithAnAccount() throws Exception {
        bankDown();
        JsonNode answer = ok(confirm(check(bvn).get("confirmationId").asText()));
        assertEquals("CONFIRMED", answer.get("state").asText());
        assertEquals("FAILED", answer.at("/wallet/status").asText());
        assertTrue(answer.at("/wallet/retryable").asBoolean());
        assertEquals("CONFIRMED", state().get("state").asText());
        assertEquals("ADA", state().get("firstName").asText(), "a reopened app still shows their name");

        bankWorks();
        opening.retryStuckOpenings(); // the app is closed; the server finishes alone
        assertEquals("READY", state().get("state").asText());
    }

    @Test
    void tryAgainAfterTheBankFailedNeedsNoId() throws Exception {
        bankDown();
        ok(confirm(check(bvn).get("confirmationId").asText()));
        bankWorks();
        assertEquals("READY", ok(confirm(null)).get("state").asText());
    }

    @Test
    void noForgetsThePersonAndAnotherBvnWorks() throws Exception {
        String id = check(bvn).get("confirmationId").asText();
        assertEquals(204, send(post("/api/kyc/bvn/reject"), Map.of("confirmationId", id), token).getStatus());
        assertEquals("NONE", state().get("state").asText());
        nothingSaved(ada);
        assertEquals(409, confirm(id).getStatus());
        assertEquals("READY", ok(confirm(check(newBvn()).get("confirmationId").asText())).get("state").asText());
    }

    @Test
    void yesForAnOlderPersonIsRefused() throws Exception {
        String old = check(bvn).get("confirmationId").asText();
        String now = check(newBvn()).get("confirmationId").asText(); // the "No" never arrived
        assertNotEquals(old, now);
        MockHttpServletResponse refused = confirm(old);
        assertEquals(409, refused.getStatus());
        assertTrue(refused.getContentAsString().contains("BVN_CONFIRMATION_GONE"));
        send(post("/api/kyc/bvn/reject"), Map.of("confirmationId", old), token); // late, must not remove the new one
        assertEquals(now, state().get("confirmationId").asText());
        nothingSaved(ada);
    }

    @Test
    void anUnansweredCheckNeverBlocksTheRealOwner() throws Exception {
        check(bvn); // a stranger typed it
        User owner = newUser();
        String strangerToken = token;
        token = signIn(owner);
        assertEquals("READY", ok(confirm(check(bvn).get("confirmationId").asText())).get("state").asText());

        token = strangerToken;
        MockHttpServletResponse late = confirm(state().get("confirmationId").asText());
        assertEquals(400, late.getStatus());
        assertTrue(late.getContentAsString().contains("already linked"));
        nothingSaved(ada);
    }

    @Test
    void anUnansweredCheckExpiresAfterADay() throws Exception {
        String id = check(bvn).get("confirmationId").asText();
        jdbc.update("UPDATE bvn_confirmations SET created_at = ? WHERE user_id = ?",
                LocalDateTime.now().minusHours(25), ada.getId());
        assertEquals("NONE", state().get("state").asText());
        assertEquals(409, confirm(id).getStatus());
        confirmations.removeUnanswered();
        assertEquals(0, count("SELECT count(*) FROM bvn_confirmations WHERE user_id = ?", ada.getId()));
    }

    @Test
    void checkersDownSavesNothingAndSaysTryAgain() throws Exception {
        doThrow(new BvnProviderUnavailableException("down")).when(checker).verifyBvn(any(), any(), anyString());
        // No verified name on file, so the app is asked for one.
        User blank = newUser();
        blank.setProfileData(new HashMap<>());
        users.saveAndFlush(blank);
        token = signIn(blank);
        MockHttpServletResponse r = send(post("/api/kyc/bvn/verify"), Map.of("bvn", bvn, "askFirst", true), token);
        assertEquals(409, r.getStatus());
        assertTrue(r.getContentAsString().contains("BVN_FALLBACK_IDENTITY_REQUIRED"));
        assertEquals("NONE", state().get("state").asText());
    }

    @Test
    void olderAppsStillOpenTheAccountFromTheCheck() throws Exception {
        check(bvn); // started on the new app, finished on an old one
        JsonNode r = ok(send(post("/api/kyc/bvn/verify"), Map.of("bvn", bvn), token));
        assertEquals("ADA", r.get("firstName").asText());
        assertTrue(r.get("bvnVerified").asBoolean());
        assertEquals("OPENED", r.at("/wallet/status").asText());
        assertEquals("READY", state().get("state").asText());
        assertEquals(0, count("SELECT count(*) FROM bvn_confirmations WHERE user_id = ?", ada.getId()));
    }

    @Test
    void someoneWithAnAccountIsNotCheckedAgain() throws Exception {
        ok(confirm(check(bvn).get("confirmationId").asText()));
        String other = newBvn();
        assertEquals("READY", check(other).get("state").asText());
        verify(checker, never()).verifyBvn(any(), any(), argThat(other::equals));
        assertEquals(bvn, users.findById(ada.getId()).orElseThrow().getBvn());
    }

    @Test
    void signInIsRequiredAndOthersCannotAnswerForYou() throws Exception {
        String id = check(bvn).get("confirmationId").asText();
        assertEquals(401, send(get("/api/kyc/bvn/state"), null, null).getStatus());
        assertEquals(401, send(post("/api/kyc/bvn/confirm"), Map.of("confirmationId", id), null).getStatus());
        token = signIn(newUser());
        assertEquals(409, confirm(id).getStatus());
        send(post("/api/kyc/bvn/reject"), Map.of("confirmationId", id), token);
        token = signIn(ada);
        assertEquals("CONFIRM", state().get("state").asText());
    }
}
