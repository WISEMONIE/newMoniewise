package com.moniewise.moniewise_backend.aml;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.firebase.messaging.FirebaseMessaging;
import com.moniewise.moniewise_backend.dto.response.BvnVerificationResultDto;
import com.moniewise.moniewise_backend.entity.User;
import com.moniewise.moniewise_backend.enums.Role;
import com.moniewise.moniewise_backend.exception.BvnProviderUnavailableException;
import com.moniewise.moniewise_backend.psp.rubies.RubiesGateway;
import com.moniewise.moniewise_backend.repository.UserRepository;
import com.moniewise.moniewise_backend.security.JwtUtil;
import com.moniewise.moniewise_backend.service.AuthSessionService;
import com.moniewise.moniewise_backend.service.BvnWaitingService;
import com.moniewise.moniewise_backend.service.NotificationService;
import com.moniewise.moniewise_backend.service.SecureWavePaymentProvider;
import com.moniewise.moniewise_backend.service.SystemConfigService;
import com.moniewise.moniewise_backend.service.UserService;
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
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;
import static org.springframework.http.HttpStatus.BAD_GATEWAY;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * Both BVN services go down while people open accounts: they are told to be
 * patient, the server keeps trying, and each gets one notification and one
 * email when a check works. Real HTTP, sign-in and database; only the two
 * services and the mail are pretend.
 * Skipped unless AML_IT=true.
 */
@SpringBootTest(properties = {
        "moniewise.outbox.worker.fixed-delay-ms=3600000",
        "moniewise.bvn-waiting.initial-delay-ms=3600000"})
@AutoConfigureMockMvc
@EnabledIfEnvironmentVariable(named = "AML_IT", matches = "true")
class BvnWaitingIntegrationTest {

    @Autowired private MockMvc mvc;
    @Autowired private ObjectMapper json;
    @Autowired private UserRepository users;
    @Autowired private UserService userService;
    @Autowired private AuthSessionService sessions;
    @Autowired private JwtUtil jwt;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private BvnWaitingService service;
    @Autowired private SystemConfigService config;
    @SpyBean private SecureWavePaymentProvider secureWave;
    @SpyBean private RubiesGateway rubies;
    @SpyBean private NotificationService notifications;
    @MockBean private FirebaseMessaging firebase;

    private User ada;
    private String bvn;

    @BeforeEach
    void setUp() {
        config.set(SystemConfigService.PSP_ACTIVE, "RUBIES", "bvn waiting test");
        jdbc.update("DELETE FROM bvn_service_waiting");
        ada = newUser();
        bvn = newBvn();
        doReturn(true).when(notifications).sendBvnServiceBackEmail(any(), any());
        doAnswer(i -> new HashMap<>(Map.of(
                "accountNumber", "9" + ThreadLocalRandom.current().nextLong(100_000_000L, 999_999_999L),
                "accountName", "ADA OBI", "bank", "Rubies MFB", "bankCode", "090175",
                "providerCustomerRef", "C", "providerWalletRef", UUID.randomUUID().toString())))
                .when(rubies).createVirtualAccount(any(User.class));
        bothDown();
    }

    private void bothDown() {
        doThrow(new BvnProviderUnavailableException("down")).when(secureWave).verifyBvn(any(), any(), anyString());
        doThrow(new ResourceAccessException("timeout")).when(rubies).verifyBvn(any(), any(), any(), any(), any());
    }

    private static BvnVerificationResultDto person() {
        BvnVerificationResultDto r = new BvnVerificationResultDto();
        r.setFirstName("ADA");
        r.setLastName("OBI");
        r.setDateOfBirth("1995-04-12");
        return r;
    }

    private void secureWaveBack() {
        doAnswer(i -> person()).when(secureWave).verifyBvn(any(), any(), anyString());
    }

    private User newUser() {
        User u = new User();
        u.setEmail("bvnwait-" + UUID.randomUUID().toString().substring(0, 8) + "@example.test");
        u.setPhone("0807" + ThreadLocalRandom.current().nextInt(1_000_000, 9_999_999));
        u.setPassword("not-used");
        u.setRole(Role.USER);
        u.setVerified(true);
        u.setCreatedAt(LocalDateTime.now());
        u.setProfileData(new HashMap<>(Map.of("name", "adaeze")));
        return users.saveAndFlush(u);
    }

    private static String newBvn() {
        return "2" + ThreadLocalRandom.current().nextLong(1_000_000_000L, 9_999_999_999L);
    }

    private MockHttpServletResponse check(User u, String number, boolean askFirst) throws Exception {
        return check(signIn(u), number, askFirst);
    }

    private MockHttpServletResponse check(String token, String number, boolean askFirst) throws Exception {
        return mvc.perform(post("/api/kyc/bvn/verify").contentType("application/json")
                .content(json.writeValueAsString(Map.of("bvn", number, "askFirst", askFirst,
                        "firstName", "Ada", "lastName", "Obi", "dateOfBirth", "1995-04-12")))
                .header("Authorization", "Bearer " + token)).andReturn().getResponse();
    }

    private String signIn(User u) {
        return jwt.generateToken(userService.buildUserDetails(u), sessions.createSession(u));
    }

    private String state(User u) throws Exception {
        return json.readTree(mvc.perform(get("/api/kyc/bvn/state").header("Authorization", "Bearer " + signIn(u)))
                .andReturn().getResponse().getContentAsString()).get("state").asText();
    }

    /** As if the next try were due. */
    private void round() {
        ReflectionTestUtils.setField(service, "nextTry", Instant.EPOCH);
        service.run();
    }

    private int waiting(User u) {
        return jdbc.queryForObject("SELECT count(*) FROM bvn_service_waiting WHERE user_id = ?", Integer.class, u.getId());
    }

    private List<Map<String, Object>> alerts(User u) {
        return jdbc.queryForList("SELECT event_type, payload->>'__title' AS title, payload->>'__redirectUrl' AS route "
                + "FROM outbox_events WHERE user_id = ? AND payload->>'__title' = 'BVN check is back'", u.getId());
    }

    @Test
    void theWholeOutageFromStartToAnOpenAccount() throws Exception {
        MockHttpServletResponse r = check(ada, bvn, true);
        assertEquals(503, r.getStatus());
        JsonNode body = json.readTree(r.getContentAsString());
        assertEquals("BVN_CHECK_UNAVAILABLE", body.get("code").asText());
        assertTrue(body.get("willTell").asBoolean());
        assertFalse(r.getContentAsString().contains(bvn));
        assertEquals(1, waiting(ada));

        round();
        assertEquals(0, alerts(ada).size(), "still down: nothing is sent");
        verify(notifications, never()).sendBvnServiceBackEmail(any(), any());

        secureWaveBack();
        round();
        assertEquals(1, alerts(ada).size());
        assertEquals("SPECIAL_ANNOUNCEMENT", alerts(ada).get(0).get("event_type"), "a type that reaches the phone");
        assertEquals("/dashboard?open=wallet", alerts(ada).get(0).get("route"));
        verify(notifications).sendBvnServiceBackEmail(ada.getEmail(), "Adaeze");
        assertEquals(0, waiting(ada), "the BVN is not kept");

        round();
        round();
        assertEquals(1, alerts(ada).size(), "told once");

        // Back in the app: "Is this you?" is already there, with no second paid check.
        assertEquals("CONFIRM", state(ada));
        clearInvocations(secureWave);
        JsonNode held = json.readTree(check(ada, bvn, true).getContentAsString());
        verify(secureWave, never()).verifyBvn(any(), any(), anyString());
        JsonNode done = json.readTree(mvc.perform(post("/api/kyc/bvn/confirm").contentType("application/json")
                .content(json.writeValueAsString(Map.of("confirmationId", held.get("confirmationId").asText())))
                .header("Authorization", "Bearer " + signIn(ada))).andReturn().getResponse().getContentAsString());
        assertEquals("READY", done.get("state").asText());
    }

    @Test
    void rubiesComingBackIsEnough() throws Exception {
        check(ada, bvn, true);
        doAnswer(i -> person()).when(rubies).verifyBvn(any(), any(), any(), any(), any());
        round();
        assertEquals(1, alerts(ada).size());
        assertEquals("CONFIRM", state(ada));
    }

    @Test
    void everyKindOfProviderFailureGetsTheSameAnswer() throws Exception {
        for (RuntimeException failure : List.of(new HttpServerErrorException(BAD_GATEWAY),
                new ResourceAccessException("timed out"), new BvnProviderUnavailableException("failed"))) {
            doThrow(failure).when(secureWave).verifyBvn(any(), any(), anyString());
            MockHttpServletResponse r = check(ada, bvn, true);
            assertEquals(503, r.getStatus(), failure.toString());
            assertTrue(r.getContentAsString().contains("\"willTell\":true"));
        }
        assertEquals(1, waiting(ada));
    }

    @Test
    void anOlderAppIsAlsoTold() throws Exception {
        assertEquals(503, check(ada, bvn, false).getStatus());
        secureWaveBack();
        round();
        assertEquals(1, alerts(ada).size());
    }

    @Test
    void oneCheckTellsEveryoneWaiting() throws Exception {
        User bola = newUser();
        check(ada, bvn, true);
        check(bola, newBvn(), true);
        secureWaveBack();
        clearInvocations(secureWave);
        round();
        verify(secureWave, times(1)).verifyBvn(any(), any(), anyString());
        assertEquals(1, alerts(ada).size());
        assertEquals(1, alerts(bola).size());
    }

    @Test
    void aWrongBvnStillMeansTheServiceIsBack() throws Exception {
        check(ada, bvn, true);
        doThrow(new IllegalArgumentException(SecureWavePaymentProvider.BVN_NOT_FOUND_MESSAGE))
                .when(secureWave).verifyBvn(any(), any(), anyString());
        round();
        assertEquals(1, alerts(ada).size());
        assertEquals("NONE", state(ada));
    }

    @Test
    void someoneWhoGotThroughThemselvesIsNotTold() throws Exception {
        check(ada, bvn, true);
        secureWaveBack();
        assertEquals(200, check(ada, bvn, true).getStatus());
        assertEquals(0, waiting(ada));
        round();
        assertEquals(0, alerts(ada).size());
        verify(notifications, never()).sendBvnServiceBackEmail(any(), any());
    }

    @Test
    void aClosedAccountIsNotTold() throws Exception {
        check(ada, bvn, true);
        jdbc.update("UPDATE users SET is_deleted = true WHERE id = ?", ada.getId());
        secureWaveBack();
        round();
        assertEquals(0, alerts(ada).size());
        assertEquals(0, waiting(ada));
    }

    @Test
    void aFailedEmailGoesLaterWithoutASecondNotification() throws Exception {
        check(ada, bvn, true);
        secureWaveBack();
        doReturn(false).when(notifications).sendBvnServiceBackEmail(any(), any());
        round();
        assertEquals(1, waiting(ada));
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM bvn_service_waiting WHERE user_id = ? "
                + "AND bvn IS NULL AND first_name IS NULL", Integer.class, ada.getId()), "already wiped");
        doReturn(true).when(notifications).sendBvnServiceBackEmail(any(), any());
        round();
        assertEquals(0, waiting(ada));
        assertEquals(1, alerts(ada).size());
        verify(notifications, times(2)).sendBvnServiceBackEmail(eq(ada.getEmail()), any());
    }

    @Test
    void manyTapsAtOnceKeepOnePlace() throws Exception {
        String token = signIn(ada); // one phone, one sign-in
        ExecutorService pool = Executors.newFixedThreadPool(6);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<Integer>> answers = new java.util.ArrayList<>();
        for (int i = 0; i < 6; i++) {
            answers.add(pool.submit(() -> {
                go.await();
                return check(token, bvn, true).getStatus();
            }));
        }
        go.countDown();
        for (Future<Integer> a : answers) assertEquals(503, a.get());
        pool.shutdown();
        assertEquals(1, waiting(ada));
    }

    @Test
    void theBvnIsForgottenAfterAWeek() throws Exception {
        check(ada, bvn, true);
        jdbc.update("UPDATE bvn_service_waiting SET created_at = ? WHERE user_id = ?",
                LocalDateTime.now().minusDays(8), ada.getId());
        round();
        assertEquals(0, waiting(ada));
    }
}
