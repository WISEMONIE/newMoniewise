package com.moniewise.moniewise_backend.aml;

import com.google.firebase.messaging.FirebaseMessaging;
import com.moniewise.moniewise_backend.dto.request.UpdateBankDetailsRequest;
import com.moniewise.moniewise_backend.dto.request.WalletP2PTransferRequest;
import com.moniewise.moniewise_backend.entity.TransactionLog;
import com.moniewise.moniewise_backend.entity.User;
import com.moniewise.moniewise_backend.entity.Wallet;
import com.moniewise.moniewise_backend.enums.Role;
import com.moniewise.moniewise_backend.enums.TransactionStatus;
import com.moniewise.moniewise_backend.enums.WalletStatus;
import com.moniewise.moniewise_backend.psp.PaymentGateway;
import com.moniewise.moniewise_backend.psp.PaymentGatewayResolver;
import com.moniewise.moniewise_backend.repository.TransactionLogRepository;
import com.moniewise.moniewise_backend.repository.UserRepository;
import com.moniewise.moniewise_backend.repository.WalletRepository;
import com.moniewise.moniewise_backend.service.NotificationService;
import com.moniewise.moniewise_backend.service.WalletService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Bank calls must never hold a database connection. A transfer saves "pending"
 * in a short transaction, calls the bank with nothing held, then records the
 * result in another short transaction. Skipped unless AML_IT=true.
 */
@SpringBootTest
@EnabledIfEnvironmentVariable(named = "AML_IT", matches = "true")
class BankCallConnectionIntegrationTest {

    @Autowired private WalletService walletService;
    @Autowired private WalletRepository wallets;
    @Autowired private UserRepository users;
    @Autowired private TransactionLogRepository logs;
    @Autowired private org.springframework.jdbc.core.JdbcTemplate jdbc;

    @MockBean private PaymentGatewayResolver resolver;
    @MockBean private OutflowGuard outflowGuard;
    @MockBean private NotificationService notifications;
    @MockBean private FirebaseMessaging firebase;
    @MockBean private com.moniewise.moniewise_backend.service.SecureWavePaymentProvider secureWave;
    @Autowired private com.moniewise.moniewise_backend.service.KycService kycService;
    @Autowired private com.moniewise.moniewise_backend.repository.KycProfileRepository kycProfiles;

    private final PaymentGateway gateway = mock(PaymentGateway.class);
    private User sender;
    private User recipient;

    @BeforeEach
    void twoCustomers() {
        // Startup jobs may call the resolver on other threads while it is being stubbed,
        // which can make Mockito drop a stub. Stub until it sticks.
        for (int attempt = 0; attempt < 5; attempt++) {
            doReturn(gateway).when(resolver).resolveByProviderName(any());
            doReturn(gateway).when(resolver).resolveForWallet(any());
            doReturn(gateway).when(resolver).resolveDefault();
            if (resolver.resolveByProviderName("RUBIES") == gateway
                    && resolver.resolveForWallet(null) == gateway
                    && resolver.resolveDefault() == gateway) {
                break;
            }
        }
        sender = customer("Ada", new BigDecimal("10000"), "RUBIES");
        recipient = customer("Bola", BigDecimal.ZERO, "RUBIES");
    }

    private User customer(String name, BigDecimal balance, String provider) {
        String tag = UUID.randomUUID().toString().substring(0, 8);
        User u = new User();
        u.setEmail("bank-it-" + tag + "@example.test");
        u.setPhone("0809" + ThreadLocalRandom.current().nextInt(1_000_000, 9_999_999));
        u.setPassword("not-used");
        u.setRole(Role.USER);
        u.setVerified(true);
        u.setCreatedAt(LocalDateTime.now().minusDays(60));
        u.setProfileData(new HashMap<>(Map.of("name", name)));
        u.setTransactionPin(new BCryptPasswordEncoder().encode("1234"));
        u = users.saveAndFlush(u);
        Wallet w = new Wallet();
        w.setUser(u);
        w.setBalance(balance);
        w.setStatus(WalletStatus.ACTIVE);
        w.setAccountNumber("8" + ThreadLocalRandom.current().nextLong(100_000_000L, 999_999_999L));
        w.setProviderName(provider);
        w.setProviderWalletRef(w.getAccountNumber());
        w.setUpdatedAt(LocalDateTime.now());
        wallets.saveAndFlush(w);
        return u;
    }

    private WalletP2PTransferRequest send(String amount) {
        WalletP2PTransferRequest r = new WalletP2PTransferRequest();
        r.setRecipientIdentity(recipient.getEmail());
        r.setAmount(new BigDecimal(amount));
        r.setTransactionPin("1234");
        return r;
    }

    private BigDecimal balance(User u) {
        return wallets.findByUserId(u.getId()).orElseThrow().getBalance();
    }

    private List<TransactionLog> logsOf(User u) {
        return logs.findAll().stream().filter(l -> u.getId().equals(l.getUserId())).toList();
    }

    @Test
    void transferHoldsNoConnectionWhileTheBankAnswers() {
        AtomicReference<String> during = new AtomicReference<>();
        AtomicReference<TransactionStatus> visibleDuring = new AtomicReference<>();
        when(gateway.initiateTransferWithContext(any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenAnswer(i -> {
                    during.set(boundToThread());
                    // Step 1 is already saved: the sender sees the pending debit.
                    visibleDuring.set(logsOf(sender).get(0).getStatus());
                    return "SESSION-123";
                });

        walletService.transferFromWalletToUser(send("2500"), sender.getEmail());

        assertEquals("nothing", during.get(), "no connection held during the bank call");
        assertEquals(TransactionStatus.PENDING, visibleDuring.get());
        assertEquals(0, new BigDecimal("7500").compareTo(balance(sender)));
        TransactionLog debit = logsOf(sender).get(0);
        assertEquals(TransactionStatus.COMPLETED, debit.getStatus());
        assertEquals("SESSION-123", debit.getProviderReference());
        assertEquals(0, new BigDecimal("-2500").compareTo(debit.getAmount()));
        TransactionLog credit = logsOf(recipient).get(0);
        assertEquals(TransactionStatus.COMPLETED, credit.getStatus());
        assertEquals(0, new BigDecimal("2500").compareTo(credit.getAmount()));
    }

    @Test
    void aRefusedTransferGivesTheMoneyBack() {
        when(gateway.initiateTransferWithContext(any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenThrow(new RuntimeException("Rubies transfer failed [51]: declined"));

        assertThrows(RuntimeException.class,
                () -> walletService.transferFromWalletToUser(send("2500"), sender.getEmail()));

        assertEquals(0, new BigDecimal("10000").compareTo(balance(sender)), "refunded in full");
        List<TransactionLog> senderLogs = logsOf(sender);
        assertEquals(1, senderLogs.size());
        assertEquals(TransactionStatus.FAILED, senderLogs.get(0).getStatus());
        assertTrue(logsOf(recipient).isEmpty(), "recipient gets nothing");
    }

    @Test
    void aWrongPinOrLowBalanceNeverReachesTheBank() {
        WalletP2PTransferRequest wrongPin = send("100");
        wrongPin.setTransactionPin("9999");
        assertThrows(IllegalArgumentException.class,
                () -> walletService.transferFromWalletToUser(wrongPin, sender.getEmail()));
        assertThrows(RuntimeException.class,
                () -> walletService.transferFromWalletToUser(send("50000"), sender.getEmail()));

        verify(gateway, never()).initiateTransferWithContext(any(), any(), any(), any(), any(), any(), any(), any(), any());
        assertEquals(0, new BigDecimal("10000").compareTo(balance(sender)));
        assertTrue(logsOf(sender).isEmpty());
    }

    @Test
    void transfersBetweenInternalWalletsStillCompleteAtOnce() {
        sender = customer("Chi", new BigDecimal("5000"), "INTERNAL");
        recipient = customer("Dayo", BigDecimal.ZERO, "INTERNAL");

        walletService.transferFromWalletToUser(send("1200"), sender.getEmail());

        verify(gateway, never()).initiateTransferWithContext(any(), any(), any(), any(), any(), any(), any(), any(), any());
        assertEquals(0, new BigDecimal("3800").compareTo(balance(sender)));
        assertEquals(0, new BigDecimal("1200").compareTo(balance(recipient)));
        assertEquals(TransactionStatus.COMPLETED, logsOf(sender).get(0).getStatus());
    }

    @Test
    void payoutAccountChangeHoldsNoConnectionAndKeepsTheBalance() {
        AtomicReference<String> duringNameCheck = new AtomicReference<>();
        AtomicReference<String> duringUpdate = new AtomicReference<>();
        when(gateway.resolveAccount("058", "0123456789")).thenAnswer(i -> {
            duringNameCheck.set(boundToThread());
            return "ADA OKAFOR";
        });
        when(gateway.updateWithdrawalBankInfo(any(), any(), any(), any(), any())).thenAnswer(i -> {
            duringUpdate.set(boundToThread());
            // Money arrives while the bank is answering; it must not be overwritten.
            Wallet w = wallets.findByUserId(sender.getId()).orElseThrow();
            w.setBalance(w.getBalance().add(new BigDecimal("700")));
            wallets.saveAndFlush(w);
            return true;
        });

        UpdateBankDetailsRequest req = new UpdateBankDetailsRequest();
        req.setBankCode("058");
        req.setBankName("GTBank");
        req.setAccountNumber("0123456789");
        walletService.updateSettlementAccount(sender.getId(), req);

        assertEquals("nothing", duringNameCheck.get());
        assertEquals("nothing", duringUpdate.get());
        Wallet saved = wallets.findByUserId(sender.getId()).orElseThrow();
        assertEquals("ADA OKAFOR", saved.getSettlementAccountName());
        assertEquals("0123456789", saved.getSettlementAccountNumber());
        assertEquals(0, new BigDecimal("10700").compareTo(saved.getBalance()), "deposit kept");
    }

    @Test
    void bvnCheckHoldsNoConnectionAndSavesTheResult() {
        String bvn = "2" + ThreadLocalRandom.current().nextLong(1_000_000_000L, 9_999_999_999L);
        AtomicReference<String> during = new AtomicReference<>();
        when(secureWave.verifyBvn(anyString(), anyString(), eq(bvn))).thenAnswer(i -> {
            during.set(boundToThread());
            com.moniewise.moniewise_backend.dto.response.BvnVerificationResultDto r =
                    new com.moniewise.moniewise_backend.dto.response.BvnVerificationResultDto();
            r.setFirstName("ADA");
            r.setLastName("OKAFOR");
            return r;
        });

        kycService.verifyBvnWithProvider(sender.getId(), bvn, null, null, null);

        assertEquals("nothing", during.get(), "no connection held during the BVN check");
        var profile = kycProfiles.findFirstByUserIdOrderByCreatedAtAsc(sender.getId()).orElseThrow();
        assertEquals(bvn, profile.getBvn());
        assertTrue(Boolean.TRUE.equals(profile.isBvnVerified()));
        assertEquals("ADA", profile.getFirstName());
        assertEquals(bvn, users.findById(sender.getId()).orElseThrow().getBvn());

        // A second check for the same BVN uses the saved result and does not call the provider again.
        kycService.verifyBvnWithProvider(sender.getId(), bvn, null, null, null);
        verify(secureWave, times(1)).verifyBvn(anyString(), anyString(), eq(bvn));
    }

    @Test
    void theWatchReportsOnlyTransfersTheBankIsNotClearAbout() {
        String tag = UUID.randomUUID().toString().substring(0, 8);
        // The bank never answered: reported after half an hour, until then we are still asking it.
        saveLog("WP2P-RB-DB-" + tag + "-stuck", TransactionStatus.PENDING, 40);
        saveLog("WP2P-RB-DB-" + tag + "-fresh", TransactionStatus.PENDING, 20);
        saveLog("WP2P-RB-DB-" + tag + "-done", TransactionStatus.COMPLETED, 40);
        saveLog("EXT-" + tag + "-stuck-FEE", TransactionStatus.PENDING, 40); // the transfer itself is reported
        saveLog("WD-" + tag + "-stuck", TransactionStatus.PROCESSING, 41, "RUBIES", null);
        saveLog("WD-" + tag + "-otherbank", TransactionStatus.PROCESSING, 41, "PROVIDUS", null);
        // The bank accepted it but never confirmed: reported after two hours.
        saveLog("WD-" + tag + "-accepted", TransactionStatus.PROCESSING, 100, "RUBIES", "SESSION-1");
        saveLog("WD-" + tag + "-slow", TransactionStatus.PROCESSING, 150, "RUBIES", "SESSION-2");
        saveLog("EXT-" + tag + "-slow", TransactionStatus.PROCESSING, 160, "RUBIES", "SESSION-3");
        // From before withdrawals were asked about. Nobody wants hundreds of alerts for those.
        saveLog("WD-" + tag + "-old", TransactionStatus.PROCESSING, 2 * 24 * 60, "RUBIES", "SESSION-4");

        List<String> found = jdbc.queryForList(
                com.moniewise.moniewise_backend.service.StuckPendingTransferWatch.STUCK_PENDING_SQL)
                .stream().map(r -> String.valueOf(r.get("reference"))).filter(r -> r.contains(tag)).toList();

        assertEquals(List.of("EXT-" + tag + "-slow", "WD-" + tag + "-slow",
                "WD-" + tag + "-stuck", "WP2P-RB-DB-" + tag + "-stuck"), found);
    }

    @Autowired private com.moniewise.moniewise_backend.service.StuckPendingTransferWatch watch;

    @Test
    void theWatchAlertsTheAdminsOncePerStuckTransferAndMovesNoMoney() {
        User admin = customer("Ops Admin", BigDecimal.ZERO, "RUBIES");
        admin.setRole(Role.ADMIN);
        users.saveAndFlush(admin);
        String tag = UUID.randomUUID().toString().substring(0, 8);
        String ref = "WP2P-RB-DB-" + tag + "-stuck";
        saveLog(ref, TransactionStatus.PENDING, 40);
        BigDecimal walletBefore = wallets.findByUserId(sender.getId()).orElseThrow().getBalance();

        watch.report();
        watch.report(); // the next run must not alert again for the same transfer

        verify(notifications, times(1)).sendNotification(eq(admin.getId().toString()),
                org.mockito.ArgumentMatchers.contains(ref),
                eq(com.moniewise.moniewise_backend.enums.NotificationType.ADMIN_STUCK_TRANSFER));
        assertEquals(TransactionStatus.PENDING, logs.findByReference(ref).orElseThrow().getStatus(),
                "left for a person to check with the bank");
        assertEquals(0, walletBefore.compareTo(wallets.findByUserId(sender.getId()).orElseThrow().getBalance()));
    }

    private void saveLog(String reference, TransactionStatus status, int minutesAgo) {
        saveLog(reference, status, minutesAgo, null, null);
    }

    private void saveLog(String reference, TransactionStatus status, int minutesAgo,
                         String providerName, String providerReference) {
        logs.saveAndFlush(TransactionLog.builder()
                .userId(sender.getId())
                .amount(new BigDecimal("-100"))
                .fee(BigDecimal.ZERO)
                .transactionType(com.moniewise.moniewise_backend.enums.TransactionType.WALLET_TO_USER)
                .status(status)
                .reference(reference)
                .providerName(providerName)
                .providerReference(providerReference)
                .description("watch test")
                .createdAt(LocalDateTime.now().minusMinutes(minutesAgo))
                .build());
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
