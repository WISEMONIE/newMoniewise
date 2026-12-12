package com.moniewise.moniewise_backend.aml;

import com.google.firebase.messaging.FirebaseMessaging;
import com.moniewise.moniewise_backend.entity.User;
import com.moniewise.moniewise_backend.entity.Wallet;
import com.moniewise.moniewise_backend.enums.Role;
import com.moniewise.moniewise_backend.enums.WalletStatus;
import com.moniewise.moniewise_backend.repository.UserRepository;
import com.moniewise.moniewise_backend.repository.WalletRepository;
import com.moniewise.moniewise_backend.service.WalletService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ThreadLocalRandom;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mockingDetails;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The requests the app sends when it opens must not wait on Redis (144ms a
 * trip in production), and a balance must always be the one in the database.
 * Skipped unless AML_IT=true; see scripts/run-aml-integration-tests.sh.
 */
@SpringBootTest
@AutoConfigureMockMvc
@EnabledIfEnvironmentVariable(named = "AML_IT", matches = "true")
class FastReadsIntegrationTest {

    @Autowired private MockMvc mvc;
    @Autowired private UserRepository users;
    @Autowired private WalletRepository wallets;
    @Autowired private WalletService walletService;
    @Autowired private TransactionTemplate tx;
    @SpyBean private StringRedisTemplate redis;
    @MockBean private FirebaseMessaging firebase;

    private User customer;

    @BeforeEach
    void customerWithMoney() {
        User u = new User();
        u.setEmail("fast-" + UUID.randomUUID().toString().substring(0, 8) + "@example.test");
        u.setPhone("0806" + ThreadLocalRandom.current().nextInt(1_000_000, 9_999_999));
        u.setPassword("not-used");
        u.setRole(Role.USER);
        u.setVerified(true);
        u.setCreatedAt(LocalDateTime.now().minusDays(40));
        u.setProfileData(new HashMap<>(Map.of("name", "ADA OBI")));
        customer = users.saveAndFlush(u);
        Wallet w = new Wallet();
        w.setUser(customer);
        w.setBalance(new BigDecimal("5000"));
        w.setStatus(WalletStatus.ACTIVE);
        w.setAccountNumber("9" + ThreadLocalRandom.current().nextLong(100_000_000L, 999_999_999L));
        w.setAccountName("ADA OBI");
        w.setBankName("Rubies MFB");
        w.setProviderName("RUBIES");
        w.setProviderWalletRef(w.getAccountNumber());
        w.setProviderCustomerRef("CUST-1");
        w.setSettlementAccountNumber("0123456789");
        w.setProviderMetadata(new HashMap<>(Map.of("tier", "1")));
        w.setOpenedAt(LocalDateTime.now().minusDays(30));
        wallets.saveAndFlush(w);
    }

    private void take(String amount) {
        Wallet w = wallets.findByUserIdForUpdate(customer.getId()).orElseThrow();
        w.setBalance(w.getBalance().subtract(new BigDecimal(amount)));
        wallets.saveAndFlush(w);
    }

    private int redisTrips(String path) throws Exception {
        clearInvocations(redis);
        mvc.perform(get(path).with(user(customer.getEmail()).roles("USER"))).andExpect(status().isOk());
        return mockingDetails(redis).getInvocations().size();
    }

    @Test
    void openingTheAppDoesNotWaitOnRedis() throws Exception {
        Map<String, Integer> trips = new java.util.LinkedHashMap<>();
        for (String path : new String[]{"/app/version-check?platform=android&version=1.0.0&build=30",
                "/app/config", "/wallets", "/budgets/dashboard", "/users/me",
                "/notifications/unread-count", "/wallets/fee-reserve"}) {
            trips.put(path, redisTrips(path));
        }
        System.out.println("[FAST-READS] redis calls " + trips);
        assertEquals(0, trips.values().stream().mapToInt(Integer::intValue).sum(), trips.toString());
    }

    @Test
    void theBalanceIsRightStraightAfterMoneyMoves() throws Exception {
        tx.executeWithoutResult(s -> {
            take("1500");
            // Another request reads before the debit is final: it must not be remembered.
            BigDecimal seen = CompletableFuture.supplyAsync(
                    () -> walletService.getWalletByUserId(customer.getId()).getBalance()).join();
            assertEquals(0, new BigDecimal("5000").compareTo(seen));
        });
        mvc.perform(get("/wallets").with(user(customer.getEmail()).roles("USER")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.balance").value(3500.0))
                .andExpect(jsonPath("$.totalHoldings").value(3500.0));
    }

    @Test
    void readingFirstDoesNotSpoilTheLockedRead() {
        tx.executeWithoutResult(s -> {
            walletService.getWalletByUserId(customer.getId());
            // Money leaves in another request between this read and the lock.
            CompletableFuture.runAsync(() -> tx.executeWithoutResult(t -> take("4000"))).join();
            Wallet locked = wallets.findByUserIdForUpdate(customer.getId()).orElseThrow();
            assertEquals(0, new BigDecimal("1000").compareTo(locked.getBalance()));
        });
    }

    @Test
    void aReadSeesItsOwnTransactionAndEveryFieldCallersUse() {
        tx.executeWithoutResult(s -> {
            take("500");
            assertEquals(0, new BigDecimal("4500")
                    .compareTo(walletService.getWalletByUserId(customer.getId()).getBalance()));
        });
        Wallet read = walletService.getWalletByUserId(customer.getId());
        Wallet saved = wallets.findByUserId(customer.getId()).orElseThrow();
        assertEquals(saved.getId(), read.getId());
        assertEquals(saved.getStatus(), read.getStatus());
        assertEquals(saved.getCurrency(), read.getCurrency());
        assertEquals(saved.getAccountNumber(), read.getAccountNumber());
        assertEquals(saved.getAccountName(), read.getAccountName());
        assertEquals(saved.getBankName(), read.getBankName());
        assertEquals(saved.getOpenedAt(), read.getOpenedAt());
        assertEquals(saved.getUpdatedAt(), read.getUpdatedAt());
        assertEquals(saved.getProviderName(), read.getProviderName());
        assertEquals(saved.getProviderWalletRef(), read.getProviderWalletRef());
        assertEquals(saved.getProviderCustomerRef(), read.getProviderCustomerRef());
        assertEquals(saved.getSettlementAccountNumber(), read.getSettlementAccountNumber());
        assertEquals(saved.getProviderMetadata(), read.getProviderMetadata());
    }
}
