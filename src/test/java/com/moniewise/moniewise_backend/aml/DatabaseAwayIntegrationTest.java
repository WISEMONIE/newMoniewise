package com.moniewise.moniewise_backend.aml;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.firebase.messaging.FirebaseMessaging;
import com.moniewise.moniewise_backend.entity.User;
import com.moniewise.moniewise_backend.enums.Role;
import com.moniewise.moniewise_backend.repository.UserRepository;
import com.moniewise.moniewise_backend.security.JwtUtil;
import com.moniewise.moniewise_backend.service.AuthSessionService;
import com.moniewise.moniewise_backend.service.UserService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.function.ThrowingSupplier;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.boot.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.transaction.CannotCreateTransactionException;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doCallRealMethod;

/**
 * The database goes away for a moment while people are signed in. They must hear
 * "try again", never "you are not signed in", because the app signs them out on that.
 *
 * <p>Runs on a real port, because the wrong answer came from the server's own error
 * page, which MockMvc skips. Skipped unless AML_IT=true; see
 * scripts/run-aml-integration-tests.sh.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "spring.datasource.hikari.connection-timeout=1000")
@EnabledIfEnvironmentVariable(named = "AML_IT", matches = "true")
class DatabaseAwayIntegrationTest {

    private static final String PASSWORD = "Right-Pass-1";

    @LocalServerPort private int port;
    @Value("${spring.datasource.url}") private String databaseUrl;
    @Value("${spring.datasource.username}") private String databaseUser;
    @Value("${spring.datasource.password}") private String databasePassword;
    @Autowired private ObjectMapper json;
    @Autowired private UserRepository users;
    @Autowired private UserService userService;
    @Autowired private JwtUtil jwt;
    @Autowired private JdbcTemplate jdbc;
    @SpyBean private AuthSessionService sessions;
    @MockBean private FirebaseMessaging firebase;

    private final HttpClient http = HttpClient.newHttpClient();
    private User customer;
    private String token;

    @BeforeEach
    void someoneIsSignedIn() {
        customer = new User();
        customer.setEmail("away-" + UUID.randomUUID().toString().substring(0, 8) + "@example.test");
        customer.setPhone("0804" + ThreadLocalRandom.current().nextInt(1_000_000, 9_999_999));
        customer.setPassword(new BCryptPasswordEncoder(4).encode(PASSWORD));
        customer.setRole(Role.USER);
        customer.setVerified(true);
        customer.setCreatedAt(LocalDateTime.now().minusDays(40));
        customer.setProfileData(new HashMap<>(Map.of("name", "ADA OBI")));
        customer = users.saveAndFlush(customer);
        token = signIn();
    }

    private String signIn() {
        return jwt.generateToken(userService.buildUserDetails(customer), sessions.createSession(customer));
    }

    private HttpResponse<String> send(String method, String path, String bearer, String body) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .header("Content-Type", "application/json")
                .header("Origin", "https://web.wisemonie.app")
                .method(method, body == null
                        ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        if (bearer != null) request.header("Authorization", "Bearer " + bearer);
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private int status(String method, String path, String bearer) throws Exception {
        return send(method, path, bearer, null).statusCode();
    }

    private String rightPassword() {
        return "{\"emailOrPhone\":\"" + customer.getEmail() + "\",\"password\":\"" + PASSWORD + "\"}";
    }

    /** Cuts every connection and refuses new ones, as when the database restarts. */
    private <T> T whileTheDatabaseIsAway(ThrowingSupplier<T> check) throws Exception {
        String name = databaseUrl.substring(databaseUrl.lastIndexOf('/') + 1);
        String elsewhere = databaseUrl.substring(0, databaseUrl.lastIndexOf('/') + 1) + "postgres";
        try (Connection admin = DriverManager.getConnection(elsewhere, databaseUser, databasePassword);
             Statement sql = admin.createStatement()) {
            sql.execute("ALTER DATABASE " + name + " ALLOW_CONNECTIONS false");
            try {
                sql.execute("SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE datname = '" + name + "'");
                return check.get();
            } catch (Throwable t) {
                throw new AssertionError(t);
            } finally {
                sql.execute("ALTER DATABASE " + name + " ALLOW_CONNECTIONS true");
            }
        }
    }

    /** What the customer hears once the database is back. The pool needs a moment to connect again. */
    private int afterItIsBack(String method, String path) throws Exception {
        int status = 0;
        for (int i = 0; i < 40 && status != 200; i++) {
            status = status(method, path, token);
            assertNotEquals(401, status, "signed out although the session is fine");
            if (status != 200) Thread.sleep(250);
        }
        return status;
    }

    @Test
    void peopleStaySignedInWhileTheDatabaseIsAway() throws Exception {
        assertEquals(200, status("GET", "/users/me", token));

        Map<String, HttpResponse<String>> heard = whileTheDatabaseIsAway(() -> {
            Map<String, HttpResponse<String>> all = new LinkedHashMap<>();
            for (String call : new String[]{"GET /users/me", "GET /home", "GET /wallets", "POST /auth/refresh"}) {
                all.put(call, send(call.split(" ")[0], call.split(" ")[1], token, null));
            }
            all.put("POST /auth/login", send("POST", "/auth/login", null, rightPassword()));
            return all;
        });

        for (Map.Entry<String, HttpResponse<String>> call : heard.entrySet()) {
            HttpResponse<String> r = call.getValue();
            assertEquals(503, r.statusCode(), call.getKey() + " " + r.body());
            JsonNode body = json.readTree(r.body());
            assertEquals("DATABASE_TEMPORARILY_UNAVAILABLE", body.path("code").asText(), call.getKey());
            assertEquals("Service is temporarily busy. Please try again.", body.path("message").asText());
            assertEquals("5", r.headers().firstValue("Retry-After").orElse(""), call.getKey());
            // Without this a browser hides the answer from the web app.
            assertEquals("https://web.wisemonie.app",
                    r.headers().firstValue("Access-Control-Allow-Origin").orElse(""), call.getKey());
        }
        assertEquals(200, afterItIsBack("GET", "/users/me"), "the same sign-in still works");
        assertEquals(200, afterItIsBack("POST", "/auth/refresh"), "and can still be renewed");
    }

    /** It can also go away between the sign-in check and the renewal itself. */
    @Test
    void aRenewalThatLosesTheDatabaseHalfwayIsNotARefusal() throws Exception {
        doCallRealMethod().doThrow(new CannotCreateTransactionException("no connection"))
                .when(sessions).isSessionActive(any(), any());
        assertEquals(503, status("POST", "/auth/refresh", token));
    }

    @Test
    void aRealNoIsStillANo() throws Exception {
        for (String call : new String[]{"GET /users/me", "POST /auth/refresh"}) {
            String method = call.split(" ")[0];
            String path = call.split(" ")[1];
            assertEquals(401, status(method, path, null), "no sign-in: " + call);
            assertEquals(401, status(method, path, "not.a.token"), "a made-up sign-in: " + call);
        }
        String old = token;
        token = signIn(); // signing in on another phone ends the first session
        assertEquals(401, status("GET", "/users/me", old), "an ended session");
        assertEquals(401, status("POST", "/auth/refresh", old), "an ended session is not renewed");
        assertEquals(200, status("GET", "/users/me", token));

        jdbc.update("UPDATE users SET is_deleted = true WHERE id = ?", customer.getId());
        assertEquals(401, status("GET", "/users/me", token), "a closed account");
        assertEquals(401, status("POST", "/auth/refresh", token), "a closed account is not renewed");

        String wrong = rightPassword().replace(PASSWORD, "Wrong-Pass-1");
        assertEquals(401, send("POST", "/auth/login", null, wrong).statusCode());
    }

    /** Anything else that goes wrong also keeps its own answer, so it never signs anyone out. */
    @Test
    void onlyASignInProblemSaysNotSignedIn() throws Exception {
        assertEquals(404, status("GET", "/there-is-no-such-page", token));
        assertEquals(403, status("GET", "/admin/aml/reviews", token), "a customer on an admin page");
        assertEquals(404, status("GET", "/images/no-such-picture.png", null));
        assertEquals(401, status("GET", "/there-is-no-such-page", null), "signed out");
        assertEquals(401, status("GET", "/error", null), "the error page itself is not open to visitors");
    }
}
