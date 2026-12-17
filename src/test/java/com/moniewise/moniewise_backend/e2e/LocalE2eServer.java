package com.moniewise.moniewise_backend.e2e;

import com.moniewise.moniewise_backend.entity.User;
import com.moniewise.moniewise_backend.entity.Wallet;
import com.moniewise.moniewise_backend.enums.Role;
import com.moniewise.moniewise_backend.enums.WalletStatus;
import com.moniewise.moniewise_backend.repository.UserRepository;
import com.moniewise.moniewise_backend.repository.WalletRepository;
import com.moniewise.moniewise_backend.security.JwtUtil;
import com.moniewise.moniewise_backend.service.AuthSessionService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;

/**
 * Not a test: keeps the real server running on port 9000 for the app's
 * end-to-end run (scripts/run-local-e2e.sh). It seeds one signed-in test
 * person with a wallet, writes their token to E2E_DIR/token.txt and a random
 * sign-in (for the web app on localhost) to E2E_DIR/login.txt, then waits
 * until E2E_DIR/stop appears or E2E_MINUTES (default 30) pass. Runs only when E2E_SERVE=true, against the
 * throwaway database the script makes.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT, properties = {
        "server.port=9000",
        "moniewise.outbox.worker.fixed-delay-ms=3600000"})
@EnabledIfEnvironmentVariable(named = "E2E_SERVE", matches = "true")
class LocalE2eServer {

    @Autowired private UserRepository users;
    @Autowired private WalletRepository wallets;
    @Autowired private AuthSessionService sessions;
    @Autowired private JwtUtil jwt;
    @Autowired private UserDetailsService people;
    @Autowired private PasswordEncoder passwords;

    @Test
    void serve() throws Exception {
        ZoneId lagos = ZoneId.of("Africa/Lagos");
        User u = new User();
        u.setEmail("e2e@example.test");
        u.setPhone("08030000001");
        byte[] raw = new byte[12];
        new SecureRandom().nextBytes(raw);
        String password = HexFormat.of().formatHex(raw);
        u.setPassword(passwords.encode(password));
        u.setTestAccount(true); // signs in without the emailed code, as on the review account
        u.setBvn("00000000000"); // made-up, only in this throwaway database
        u.setRole(Role.USER);
        u.setVerified(true);
        u.setTncAccepted(true);
        u.setCreatedAt(LocalDateTime.now(lagos).minusDays(40));
        u.setProfileData(new HashMap<>(Map.of("name", "ADA E2E", "firstName", "Ada", "lastName", "Test")));
        User user = users.saveAndFlush(u);

        Wallet w = new Wallet();
        w.setUser(user);
        w.setBalance(new BigDecimal("50000"));
        w.setStatus(WalletStatus.ACTIVE);
        w.setAccountNumber("9000000001");
        w.setProviderName("RUBIES");
        w.setProviderWalletRef("9000000001");
        w.setUpdatedAt(LocalDateTime.now(lagos));
        wallets.saveAndFlush(w);

        String session = sessions.createSession(user);
        String token = jwt.generateToken(people.loadUserByUsername(user.getEmail()), session);
        Path dir = Path.of(System.getenv("E2E_DIR"));
        Files.writeString(dir.resolve("token.txt"), token + "\n" + user.getEmail() + "\n" + user.getId() + "\n");

        Files.writeString(dir.resolve("login.txt"), user.getEmail() + "\n" + password + "\n");

        String minutes = System.getenv("E2E_MINUTES");
        long until = System.currentTimeMillis() + Long.parseLong(minutes == null ? "30" : minutes) * 60_000L;
        while (!Files.exists(dir.resolve("stop")) && System.currentTimeMillis() < until) {
            Thread.sleep(500);
        }
    }
}
