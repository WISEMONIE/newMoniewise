package com.moniewise.moniewise_backend.aml;

import com.moniewise.moniewise_backend.entity.User;
import com.moniewise.moniewise_backend.enums.Role;
import com.moniewise.moniewise_backend.repository.UserRepository;
import com.moniewise.moniewise_backend.service.EnvelopeAutoTransferService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;

import java.time.LocalDateTime;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Creating a transaction PIN from More, end to end against real PostgreSQL:
 * the PIN is saved as a hash, a second create cannot replace it, and
 * auto-transfer without a PIN says what to do.
 * Skipped unless AML_IT=true; see scripts/run-aml-integration-tests.sh.
 */
@SpringBootTest(properties = "moniewise.outbox.worker.fixed-delay-ms=3600000")
@AutoConfigureMockMvc
@EnabledIfEnvironmentVariable(named = "AML_IT", matches = "true")
class TransactionPinIntegrationTest {

    @Autowired private MockMvc mvc;
    @Autowired private UserRepository users;
    @Autowired private PasswordEncoder passwordEncoder;
    @Autowired private JdbcTemplate jdbc;

    @BeforeEach
    void productionConstraints() {
        for (String sql : AmlIntegrationTest.productionIndexes()) {
            jdbc.execute(sql);
        }
    }

    private User customerWithoutPin() {
        String tag = UUID.randomUUID().toString().substring(0, 8);
        User u = new User();
        u.setEmail("pin-it-" + tag + "@example.test");
        u.setPhone("0807" + ThreadLocalRandom.current().nextInt(1_000_000, 9_999_999));
        u.setPassword(passwordEncoder.encode("x"));
        u.setRole(Role.USER);
        u.setVerified(true);
        u.setCreatedAt(LocalDateTime.now().minusDays(3));
        return users.saveAndFlush(u);
    }

    private static String pinBody(String pin, String confirm) {
        return "{\"pin\":\"" + pin + "\",\"confirmPin\":\"" + confirm + "\"}";
    }

    @Test
    void createConfirmAndStoreOnlyTheHash() throws Exception {
        User u = customerWithoutPin();
        var as = user(u.getEmail()).roles("USER");

        mvc.perform(get("/transactions/pin/status").with(as))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.hasTransactionPin").value(false));

        mvc.perform(post("/transactions/pin/create").with(as)
                        .contentType(MediaType.APPLICATION_JSON).content(pinBody("1234", "1243")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("PINs do not match"));
        mvc.perform(post("/transactions/pin/create").with(as)
                        .contentType(MediaType.APPLICATION_JSON).content(pinBody("12a4", "12a4")))
                .andExpect(status().isBadRequest());

        mvc.perform(post("/transactions/pin/create").with(as)
                        .contentType(MediaType.APPLICATION_JSON).content(pinBody("1234", "1234")))
                .andExpect(status().isOk());

        String stored = jdbc.queryForObject(
                "select transaction_pin from users where id = ?", String.class, u.getId());
        assertNotNull(stored);
        assertNotEquals("1234", stored, "the PIN itself is never saved");
        assertTrue(stored.startsWith("$2"), "saved as a BCrypt hash");
        assertTrue(passwordEncoder.matches("1234", stored));

        mvc.perform(get("/transactions/pin/status").with(as))
                .andExpect(jsonPath("$.hasTransactionPin").value(true));
        mvc.perform(post("/transactions/pin/verify").with(as)
                        .contentType(MediaType.APPLICATION_JSON).content(pinBody("1234", "")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.valid").value(true));
    }

    @Test
    void aSecondCreateCannotReplaceThePin() throws Exception {
        User u = customerWithoutPin();
        var as = user(u.getEmail()).roles("USER");
        mvc.perform(post("/transactions/pin/create").with(as)
                        .contentType(MediaType.APPLICATION_JSON).content(pinBody("1234", "1234")))
                .andExpect(status().isOk());

        mvc.perform(post("/transactions/pin/create").with(as)
                        .contentType(MediaType.APPLICATION_JSON).content(pinBody("9999", "9999")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("You already have a PIN. Use Change PIN to update it."));

        String stored = jdbc.queryForObject(
                "select transaction_pin from users where id = ?", String.class, u.getId());
        assertTrue(passwordEncoder.matches("1234", stored), "the first PIN still works");
    }

    @Test
    void autoTransferWithoutAPinSaysCreateOneFirst() throws Exception {
        User u = customerWithoutPin();
        mvc.perform(post("/envelopes/1/auto-transfer").with(user(u.getEmail()).roles("USER"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"bankCode\":\"058\",\"accountNumber\":\"0123456789\","
                                + "\"accountName\":\"X\",\"transactionPin\":\"1234\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value(EnvelopeAutoTransferService.NO_PIN_MESSAGE));
    }
}
