package com.moniewise.moniewise_backend.aml;

import com.moniewise.moniewise_backend.entity.User;
import com.moniewise.moniewise_backend.entity.Wallet;
import com.moniewise.moniewise_backend.enums.Role;
import com.moniewise.moniewise_backend.enums.WalletStatus;
import com.moniewise.moniewise_backend.psp.PaymentGateway;
import com.moniewise.moniewise_backend.psp.PaymentGatewayResolver;
import com.moniewise.moniewise_backend.psp.WalletTransactionStatement;
import com.moniewise.moniewise_backend.repository.UserRepository;
import com.moniewise.moniewise_backend.repository.WalletRepository;
import com.moniewise.moniewise_backend.service.RevenueStatementService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * The revenue statement job must not hold a database connection while it
 * waits for Rubies. Before the fix, a method-wide transaction scope kept one
 * connection from the first query to the end of the run, so a slow
 * statement download tied up the pool (the leak warning on 9 Dec).
 * Skipped unless AML_IT=true; see scripts/run-aml-integration-tests.sh.
 */
@SpringBootTest
@EnabledIfEnvironmentVariable(named = "AML_IT", matches = "true")
class RevenueStatementConnectionIntegrationTest {

    @Autowired private RevenueStatementService service;
    @Autowired private WalletRepository wallets;
    @Autowired private UserRepository users;

    @MockBean private PaymentGatewayResolver resolver;

    private Wallet created;
    private Wallet existing;
    private String existingRef;

    @BeforeEach
    void revenueWallet() {
        Optional<Wallet> found = wallets.findByRevenueWalletTrue();
        if (found.isPresent()) {
            // Startup may create a revenue wallet with no Rubies reference;
            // give it one for this test and put it back afterwards.
            existing = found.get();
            existingRef = existing.getProviderWalletRef();
            existing.setProviderWalletRef("9000000001");
            wallets.saveAndFlush(existing);
            return;
        }
        String tag = UUID.randomUUID().toString().substring(0, 8);
        User u = new User();
        u.setEmail("revenue-it-" + tag + "@example.test");
        u.setPhone("0807" + ThreadLocalRandom.current().nextInt(1_000_000, 9_999_999));
        u.setPassword("not-used");
        u.setRole(Role.USER);
        u.setVerified(true);
        u.setCreatedAt(LocalDateTime.now().minusDays(60));
        u.setProfileData(new HashMap<>(Map.of("name", "Revenue")));
        u = users.saveAndFlush(u);
        Wallet w = new Wallet();
        w.setUser(u);
        w.setBalance(new BigDecimal("100"));
        w.setStatus(WalletStatus.ACTIVE);
        w.setAccountNumber("9" + ThreadLocalRandom.current().nextLong(100_000_000L, 999_999_999L));
        w.setProviderName("RUBIES");
        w.setProviderWalletRef(w.getAccountNumber());
        w.setRevenueWallet(true);
        w.setUpdatedAt(LocalDateTime.now());
        created = wallets.saveAndFlush(w);
    }

    @AfterEach
    void cleanUp() {
        if (existing != null) {
            Wallet w = wallets.findById(existing.getId()).orElseThrow();
            w.setProviderWalletRef(existingRef);
            wallets.saveAndFlush(w);
        }
        if (created != null) {
            wallets.delete(created);
            users.deleteById(created.getUser().getId());
        }
    }

    @Test
    void noConnectionIsHeldWhileRubiesIsCalled() {
        AtomicReference<String> duringStatement = new AtomicReference<>();
        AtomicReference<String> duringBalance = new AtomicReference<>();
        PaymentGateway gateway = mock(PaymentGateway.class);
        when(resolver.resolveForWallet(any())).thenReturn(gateway);
        when(gateway.fetchWalletTransactionStatement(anyString(), anyString(), anyString(), anyInt(), anyInt()))
                .thenAnswer(i -> {
                    duringStatement.set(boundToThread());
                    return Optional.of(new WalletTransactionStatement(List.of(), false));
                });
        when(gateway.fetchWalletBalance(anyString())).thenAnswer(i -> {
            duringBalance.set(boundToThread());
            return Optional.of(new BigDecimal("100"));
        });

        Map<String, Object> report = service.runReport();

        assertNotNull(duringStatement.get(), "the statement download was reached: " + report);
        assertEquals("nothing", duringStatement.get(), "no connection held during the statement download");
        assertEquals("nothing", duringBalance.get(), "no connection held during the balance check");
    }

    /** What this thread holds: a bound EntityManager/connection or an open transaction scope. */
    private static String boundToThread() {
        if (TransactionSynchronizationManager.isSynchronizationActive()
                || !TransactionSynchronizationManager.getResourceMap().isEmpty()) {
            return "scope=" + TransactionSynchronizationManager.isSynchronizationActive()
                    + " resources=" + TransactionSynchronizationManager.getResourceMap().keySet();
        }
        return "nothing";
    }
}
