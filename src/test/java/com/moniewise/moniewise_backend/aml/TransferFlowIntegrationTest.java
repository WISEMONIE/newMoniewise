package com.moniewise.moniewise_backend.aml;

import com.google.firebase.messaging.FirebaseMessaging;
import com.moniewise.moniewise_backend.dto.request.BudgetRequest;
import com.moniewise.moniewise_backend.dto.request.EnvelopeRequest;
import com.moniewise.moniewise_backend.entity.SavingsGoal;
import com.moniewise.moniewise_backend.entity.TransactionLog;
import com.moniewise.moniewise_backend.entity.User;
import com.moniewise.moniewise_backend.entity.Wallet;
import com.moniewise.moniewise_backend.enums.Role;
import com.moniewise.moniewise_backend.enums.SavingsStatus;
import com.moniewise.moniewise_backend.enums.TransactionStatus;
import com.moniewise.moniewise_backend.enums.WalletStatus;
import com.moniewise.moniewise_backend.psp.PaymentGateway;
import com.moniewise.moniewise_backend.psp.PaymentGatewayResolver;
import com.moniewise.moniewise_backend.repository.SavingsGoalRepository;
import com.moniewise.moniewise_backend.repository.TransactionLogRepository;
import com.moniewise.moniewise_backend.repository.UserRepository;
import com.moniewise.moniewise_backend.repository.WalletRepository;
import com.moniewise.moniewise_backend.service.BudgetService;
import com.moniewise.moniewise_backend.service.NotificationService;
import com.moniewise.moniewise_backend.service.SystemConfigService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.math.BigDecimal;
import java.time.LocalDate;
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
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Transfer flows end to end through the real endpoints, with the bank mocked.
 * Each bank-backed transfer must: hold no database connection during the bank
 * call, settle on success with the same log names as before, and put the
 * money back on failure. Skipped unless AML_IT=true.
 */
@SpringBootTest(properties = "spring.jpa.open-in-view=false")
@AutoConfigureMockMvc
@EnabledIfEnvironmentVariable(named = "AML_IT", matches = "true")
class TransferFlowIntegrationTest {

    @Autowired private MockMvc mvc;
    @Autowired private WalletRepository wallets;
    @Autowired private UserRepository users;
    @Autowired private TransactionLogRepository logs;
    @Autowired private SavingsGoalRepository goals;
    @Autowired private BudgetService budgetService;
    @Autowired private SystemConfigService config;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private com.moniewise.moniewise_backend.config.BudgetLifeCycleManager lifecycle;
    @Autowired private com.moniewise.moniewise_backend.service.ExternalTransferSettlementService settlement;

    @MockBean private PaymentGatewayResolver resolver;
    @MockBean private OutflowGuard outflowGuard;
    @MockBean private NotificationService notifications;
    @MockBean private FirebaseMessaging firebase;

    private final PaymentGateway gateway = mock(PaymentGateway.class);
    private final AtomicReference<String> duringBankCall = new AtomicReference<>();
    private User sender;
    private User recipient;

    @BeforeEach
    void setUp() {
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
        sender = customer("Ada", new BigDecimal("100000"));
        recipient = customer("Bola", BigDecimal.ZERO);
    }

    private User customer(String name, BigDecimal balance) {
        String tag = UUID.randomUUID().toString().substring(0, 8);
        User u = new User();
        u.setEmail("flow-it-" + tag + "@example.test");
        u.setPhone("0816" + ThreadLocalRandom.current().nextInt(1_000_000, 9_999_999));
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
        w.setAccountNumber("7" + ThreadLocalRandom.current().nextLong(100_000_000L, 999_999_999L));
        w.setProviderName("RUBIES");
        w.setProviderWalletRef(w.getAccountNumber());
        w.setUpdatedAt(LocalDateTime.now());
        wallets.saveAndFlush(w);
        return u;
    }

    private void bankAccepts(String sessionId) {
        when(gateway.initiateTransferWithContext(any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenAnswer(i -> {
                    duringBankCall.set(boundToThread());
                    return sessionId;
                });
    }

    private void bankRefuses() {
        when(gateway.initiateTransferWithContext(any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenAnswer(i -> {
                    duringBankCall.set(boundToThread());
                    throw new RuntimeException("Rubies transfer failed [51]: declined");
                });
    }

    private Long envelopeWithMoney() {
        return envelopeWithMoney("10000");
    }

    private Long envelopeWithMoney(String total) {
        String feeBefore = config.getString(SystemConfigService.BUDGET_CREATION_FEE, null);
        config.set(SystemConfigService.BUDGET_CREATION_FEE, "0", "transfer flow test");
        try {
            EnvelopeRequest food = new EnvelopeRequest();
            food.setName("Food");
            food.setPercentage(new BigDecimal("100"));
            food.setConditions(new HashMap<>(Map.of("category", "Food", "type", "emergency")));
            BudgetRequest r = new BudgetRequest();
            r.setName("Flow budget");
            r.setTotalAmount(new BigDecimal(total));
            r.setStartDate(LocalDate.now());
            r.setEndDate(LocalDate.now().plusDays(29));
            r.setEnvelopes(List.of(food));
            r.setTermsAccepted(true);
            budgetService.createBudget(r, sender.getEmail());
        } finally {
            config.set(SystemConfigService.BUDGET_CREATION_FEE, feeBefore == null ? "0" : feeBefore, "transfer flow test");
        }
        Long budgetId = jdbc.queryForObject("SELECT max(id) FROM budgets WHERE user_id = ?", Long.class, sender.getId());
        return jdbc.queryForObject("SELECT min(id) FROM envelopes WHERE budget_id = ?", Long.class, budgetId);
    }

    private Map<String, Object> envelope(Long id) {
        return jdbc.queryForMap(
                "SELECT total_remaining_amount, remaining_amount, held_amount FROM envelopes WHERE id = ?", id);
    }

    private static BigDecimal num(Object o) {
        return o == null ? BigDecimal.ZERO : new BigDecimal(o.toString());
    }

    private List<TransactionLog> logsOf(User u) {
        return logs.findAll().stream().filter(l -> u.getId().equals(l.getUserId())).toList();
    }

    private String envelopeBody(Long envelopeId, String amount) {
        return "{\"sourceEnvelopeId\":" + envelopeId + ",\"recipientIdentity\":\"" + recipient.getEmail()
                + "\",\"amount\":" + amount + ",\"withdrawalReason\":\"Test\",\"transactionPin\":\"1234\"}";
    }

    // ── Envelope to user ────────────────────────────────────────────────────

    @Test
    void envelopeTransferSettlesWithTheOriginalLogNames() throws Exception {
        Long envelopeId = envelopeWithMoney();
        Map<String, Object> before = envelope(envelopeId);
        bankAccepts("SESS-ENV-1");

        mvc.perform(post("/envelopes/transfer/p2p").with(user(sender.getEmail()).roles("USER"))
                        .contentType(MediaType.APPLICATION_JSON).content(envelopeBody(envelopeId, "1500")))
                .andExpect(status().is2xxSuccessful());

        assertEquals("nothing", duringBankCall.get(), "no connection held during the bank call");
        Map<String, Object> after = envelope(envelopeId);
        assertEquals(0, num(before.get("total_remaining_amount")).subtract(new BigDecimal("1500"))
                .compareTo(num(after.get("total_remaining_amount"))));
        assertEquals(0, num(before.get("held_amount")).compareTo(num(after.get("held_amount"))), "no money left on hold");
        TransactionLog debit = logsOf(sender).stream()
                .filter(l -> "P2P-RB-DB-SESS-ENV-1".equals(l.getReference())).findFirst().orElseThrow();
        assertEquals(TransactionStatus.COMPLETED, debit.getStatus());
        // The deposit webhook looks for exactly this name to avoid a second alert.
        assertTrue(logs.existsByReference("P2P-RB-CR-SESS-ENV-1"));
    }

    @Test
    void refusedEnvelopeTransferPutsTheMoneyBack() throws Exception {
        Long envelopeId = envelopeWithMoney();
        Map<String, Object> before = envelope(envelopeId);
        bankRefuses();

        mvc.perform(post("/envelopes/transfer/p2p").with(user(sender.getEmail()).roles("USER"))
                        .contentType(MediaType.APPLICATION_JSON).content(envelopeBody(envelopeId, "1500")));

        assertEquals("nothing", duringBankCall.get());
        Map<String, Object> after = envelope(envelopeId);
        assertEquals(0, num(before.get("total_remaining_amount")).compareTo(num(after.get("total_remaining_amount"))));
        assertEquals(0, num(before.get("remaining_amount")).compareTo(num(after.get("remaining_amount"))));
        assertEquals(0, num(before.get("held_amount")).compareTo(num(after.get("held_amount"))));
        assertTrue(logsOf(sender).stream().anyMatch(l -> l.getStatus() == TransactionStatus.FAILED));
        assertTrue(logsOf(recipient).isEmpty());
    }

    // ── Savings to user ─────────────────────────────────────────────────────

    private SavingsGoal maturedPot(String balance) {
        SavingsGoal g = new SavingsGoal();
        g.setUser(sender);
        g.setName("Rent pot");
        g.setTargetAmount(new BigDecimal(balance));
        g.setCurrentBalance(new BigDecimal(balance));
        g.setAccruedInterest(new BigDecimal("100"));
        g.setStartDate(LocalDate.now().minusMonths(3));
        g.setMaturityDate(LocalDate.now().minusDays(1));
        g.setStatus(SavingsStatus.MATURED);
        g.setCreatedAt(LocalDateTime.now().minusMonths(3));
        g.setUpdatedAt(LocalDateTime.now());
        return goals.saveAndFlush(g);
    }

    private String savingsBody(String amount) {
        return "{\"recipientIdentity\":\"" + recipient.getEmail() + "\",\"amount\":" + amount
                + ",\"transactionPin\":\"1234\"}";
    }

    @Test
    void savingsTransferSettlesAndReturnsThePot() throws Exception {
        SavingsGoal pot = maturedPot("5000");
        bankAccepts("SESS-SV-1");

        mvc.perform(post("/savings/" + pot.getId() + "/transfer/p2p").with(user(sender.getEmail()).roles("USER"))
                        .contentType(MediaType.APPLICATION_JSON).content(savingsBody("2000")))
                .andExpect(status().isOk());

        assertEquals("nothing", duringBankCall.get());
        SavingsGoal after = goals.findById(pot.getId()).orElseThrow();
        assertEquals(0, new BigDecimal("3100").compareTo(after.getCurrentBalance()), "5000 + 100 interest - 2000");
        assertTrue(logs.existsByReference("P2P-RB-SV-DB-SESS-SV-1"));
        assertTrue(logs.existsByReference("P2P-RB-SV-CR-SESS-SV-1"));
    }

    @Test
    void refusedSavingsTransferRefillsAndReopensThePot() throws Exception {
        SavingsGoal pot = maturedPot("2000");
        bankRefuses();

        // Sending everything would close the pot; the refusal must reopen it.
        mvc.perform(post("/savings/" + pot.getId() + "/transfer/p2p").with(user(sender.getEmail()).roles("USER"))
                .contentType(MediaType.APPLICATION_JSON).content(savingsBody("2100")));

        SavingsGoal after = goals.findById(pot.getId()).orElseThrow();
        assertEquals(0, new BigDecimal("2100").compareTo(after.getCurrentBalance()));
        assertEquals(SavingsStatus.MATURED, after.getStatus());
        assertTrue(logsOf(sender).stream().anyMatch(l -> l.getStatus() == TransactionStatus.FAILED));
    }

    // ── Wallet to user through the endpoint ─────────────────────────────────

    @Test
    void walletTransferEndpointSettlesWithTheOriginalLogNames() throws Exception {
        bankAccepts("SESS-W-1");

        mvc.perform(post("/wallets/transfer/p2p").with(user(sender.getEmail()).roles("USER"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"recipientIdentity\":\"" + recipient.getEmail()
                                + "\",\"amount\":2500,\"transactionPin\":\"1234\"}"))
                .andExpect(status().isOk());

        assertEquals("nothing", duringBankCall.get());
        assertEquals(0, new BigDecimal("97500").compareTo(wallets.findByUserId(sender.getId()).orElseThrow().getBalance()));
        assertTrue(logs.existsByReference("WP2P-RB-DB-SESS-W-1"));
        assertTrue(logs.existsByReference("WP2P-RB-CR-SESS-W-1"));
    }

    // ── Envelope to bank ────────────────────────────────────────────────────

    private String bankBody(String amount) {
        return "{\"externalAccount\":{\"accountNumber\":\"0123456789\",\"bankCode\":\"058\",\"bankName\":\"GTBank\","
                + "\"recipientName\":\"Ada Okafor\"},\"amount\":" + amount
                + ",\"withdrawalReason\":\"Rent\",\"transactionPin\":\"1234\"}";
    }

    private BigDecimal walletBalance() {
        return wallets.findByUserId(sender.getId()).orElseThrow().getBalance();
    }

    private BigDecimal reserveBalance() {
        List<BigDecimal> b = jdbc.queryForList("SELECT balance FROM fee_reserves WHERE user_id = ?",
                BigDecimal.class, sender.getId());
        return b.isEmpty() ? BigDecimal.ZERO : b.get(0);
    }

    private final AtomicReference<String> duringNameCheck = new AtomicReference<>();

    private void nameCheckAnswers() {
        when(gateway.resolveAccount(anyString(), anyString())).thenAnswer(i -> {
            duringNameCheck.set(boundToThread());
            return "ADA OKAFOR";
        });
    }

    @Test
    void bankTransferIsProcessingWithTheHoldAndFeeInPlace() throws Exception {
        Long envelopeId = envelopeWithMoney();
        Map<String, Object> before = envelope(envelopeId);
        BigDecimal walletBefore = walletBalance();
        nameCheckAnswers();
        bankAccepts("SESS-EXT-1");

        mvc.perform(post("/envelopes/" + envelopeId + "/transfer-external").with(user(sender.getEmail()).roles("USER"))
                        .contentType(MediaType.APPLICATION_JSON).content(bankBody("2000")))
                .andExpect(status().is2xxSuccessful());

        assertEquals("nothing", duringNameCheck.get(), "no connection held during the account-name check");
        assertEquals("nothing", duringBankCall.get(), "no connection held during the transfer request");
        Map<String, Object> after = envelope(envelopeId);
        assertEquals(0, num(before.get("held_amount")).add(new BigDecimal("2000")).compareTo(num(after.get("held_amount"))),
                "amount held until the bank settles");
        assertEquals(0, num(before.get("remaining_amount")).subtract(new BigDecimal("2000"))
                .compareTo(num(after.get("remaining_amount"))));
        TransactionLog txn = logsOf(sender).stream()
                .filter(l -> l.getReference() != null && l.getReference().startsWith("EXT-")
                        && !l.getReference().endsWith("-FEE"))
                .findFirst().orElseThrow();
        assertEquals(TransactionStatus.PROCESSING, txn.getStatus());
        assertEquals("SESS-EXT-1", txn.getProviderReference());
        BigDecimal fee = walletBefore.subtract(walletBalance());
        assertTrue(fee.signum() >= 0, "fee taken from the wallet, never added");
        if (fee.signum() > 0) {
            assertTrue(logs.existsByReference("WFT-" + txn.getReference()), "wallet fee shown in history");
        }
    }

    @Test
    void refusedBankTransferUndoesTheHoldAndTheFeeExactly() throws Exception {
        Long envelopeId = envelopeWithMoney();
        Map<String, Object> before = envelope(envelopeId);
        BigDecimal walletBefore = walletBalance();
        BigDecimal reserveBefore = reserveBalance();
        nameCheckAnswers();
        bankRefuses();

        mvc.perform(post("/envelopes/" + envelopeId + "/transfer-external").with(user(sender.getEmail()).roles("USER"))
                .contentType(MediaType.APPLICATION_JSON).content(bankBody("2000")));

        assertEquals("nothing", duringBankCall.get());
        Map<String, Object> after = envelope(envelopeId);
        assertEquals(0, num(before.get("held_amount")).compareTo(num(after.get("held_amount"))));
        assertEquals(0, num(before.get("remaining_amount")).compareTo(num(after.get("remaining_amount"))));
        assertEquals(0, num(before.get("total_remaining_amount")).compareTo(num(after.get("total_remaining_amount"))));
        assertEquals(0, walletBefore.compareTo(walletBalance()), "every naira of the fee refunded");
        assertEquals(0, reserveBefore.compareTo(reserveBalance()), "fee reserve exactly as before");
        assertTrue(logsOf(sender).stream()
                .filter(l -> l.getReference() != null && l.getReference().startsWith("EXT-"))
                .allMatch(l -> l.getStatus() == TransactionStatus.FAILED));
    }

    @Test
    void aBadAccountNumberStopsBeforeAnyMoneyMoves() throws Exception {
        Long envelopeId = envelopeWithMoney();
        Map<String, Object> before = envelope(envelopeId);
        BigDecimal walletBefore = walletBalance();
        when(gateway.resolveAccount(anyString(), anyString())).thenThrow(new RuntimeException("Rubies failed: invalid account"));
        bankAccepts("SESS-NEVER");

        mvc.perform(post("/envelopes/" + envelopeId + "/transfer-external").with(user(sender.getEmail()).roles("USER"))
                .contentType(MediaType.APPLICATION_JSON).content(bankBody("2000")));

        verify(gateway, never()).initiateTransferWithContext(any(), any(), any(), any(), any(), any(), any(), any(), any());
        assertEquals(before, envelope(envelopeId));
        assertEquals(0, walletBefore.compareTo(walletBalance()));
        assertTrue(logsOf(sender).stream().noneMatch(l -> l.getReference() != null && l.getReference().startsWith("EXT-")));
    }

    // ── Scheduled auto-transfer ─────────────────────────────────────────────

    private Long dueAutoTransfer(Long envelopeId) {
        jdbc.update("UPDATE envelopes SET is_automated = true WHERE id = ?", envelopeId);
        jdbc.update("INSERT INTO envelope_auto_transfers (envelope_id, user_id, bank_code, bank_name, account_number,"
                + " account_name, created_at, updated_at) VALUES (?, ?, '058', 'GTBank', '0123456789', 'ADA OKAFOR', now(), now())",
                envelopeId, sender.getId());
        jdbc.update("INSERT INTO scheduled_tasks (envelope_id, task_type, trigger_time, status, retry_count, created_at)"
                + " VALUES (?, 'AUTO_TRANSFER', now() - interval '1 minute', 'PENDING', 0, now())", envelopeId);
        return jdbc.queryForObject("SELECT max(id) FROM scheduled_tasks WHERE envelope_id = ? AND task_type = 'AUTO_TRANSFER'",
                Long.class, envelopeId);
    }

    private String taskStatus(Long taskId) {
        return jdbc.queryForObject("SELECT status FROM scheduled_tasks WHERE id = ?", String.class, taskId);
    }

    private void runSchedulerUntilDone(Long taskId) throws InterruptedException {
        // The app's own 30s scheduler may be mid-run; keep nudging until our task is done.
        for (int i = 0; i < 40 && !"COMPLETED".equals(taskStatus(taskId)); i++) {
            lifecycle.processScheduledTasks();
            if (!"COMPLETED".equals(taskStatus(taskId))) Thread.sleep(250);
        }
    }

    @Test
    void scheduledAutoTransferCallsTheBankAfterTheBatchCommits() throws Exception {
        Long envelopeId = envelopeWithMoney();
        Long taskId = dueAutoTransfer(envelopeId);
        bankAccepts("SESS-AUTO-1");

        runSchedulerUntilDone(taskId);

        assertEquals("COMPLETED", taskStatus(taskId));
        assertEquals("nothing", duringBankCall.get(), "no connection held during the auto-transfer bank call");
        TransactionLog txn = logsOf(sender).stream()
                .filter(l -> l.getReference() != null && l.getReference().startsWith("AUTO-EXT-")
                        && !l.getReference().endsWith("-FEE"))
                .findFirst().orElseThrow();
        assertEquals(TransactionStatus.PROCESSING, txn.getStatus());
        assertEquals("SESS-AUTO-1", txn.getProviderReference());
        verify(gateway, times(1)).initiateTransferWithContext(any(), any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void refusedAutoTransferIsUndoneAndRetriedLater() throws Exception {
        Long envelopeId = envelopeWithMoney();
        Map<String, Object> before = envelope(envelopeId);
        BigDecimal walletBefore = walletBalance();
        BigDecimal reserveBefore = reserveBalance();
        Long taskId = dueAutoTransfer(envelopeId);
        bankRefuses();

        runSchedulerUntilDone(taskId);

        assertEquals("COMPLETED", taskStatus(taskId));
        Map<String, Object> after = envelope(envelopeId);
        assertEquals(0, num(before.get("held_amount")).compareTo(num(after.get("held_amount"))));
        assertEquals(0, num(before.get("remaining_amount")).compareTo(num(after.get("remaining_amount"))));
        assertEquals(0, walletBefore.compareTo(walletBalance()), "fee refunded in full");
        assertEquals(0, reserveBefore.compareTo(reserveBalance()), "fee reserve exactly as before");
        Integer retries = jdbc.queryForObject("SELECT count(*) FROM scheduled_tasks WHERE envelope_id = ?"
                + " AND task_type = 'AUTO_TRANSFER' AND status = 'PENDING' AND retry_count = 1", Integer.class, envelopeId);
        assertEquals(1, retries, "one retry booked 30 minutes later, as before");
    }

    // ── Late bank failure (webhook / status check) ──────────────────────────

    @Test
    void lateFailureRefundsEveryNairaOfTheFeeIncludingStampDuty() throws Exception {
        Long envelopeId = envelopeWithMoney("20000");
        Map<String, Object> before = envelope(envelopeId);
        BigDecimal moneyBefore = walletBalance().add(reserveBalance());
        nameCheckAnswers();
        bankAccepts("SESS-LATE-1");

        mvc.perform(post("/envelopes/" + envelopeId + "/transfer-external").with(user(sender.getEmail()).roles("USER"))
                        .contentType(MediaType.APPLICATION_JSON).content(bankBody("12000")))
                .andExpect(status().is2xxSuccessful());
        TransactionLog txn = logsOf(sender).stream()
                .filter(l -> l.getReference() != null && l.getReference().startsWith("EXT-")
                        && !l.getReference().endsWith("-FEE"))
                .findFirst().orElseThrow();
        assertEquals(TransactionStatus.PROCESSING, txn.getStatus());
        BigDecimal feeTaken = moneyBefore.subtract(walletBalance().add(reserveBalance()));
        System.out.println("[LATE-FAIL] fee taken=" + feeTaken + " stampDuty=" + txn.getStampDuty());

        settlement.settleExternalTransfer(txn.getReference(), "FAILED"); // the bank reports failure later

        assertEquals(0, moneyBefore.compareTo(walletBalance().add(reserveBalance())),
                "fee of " + feeTaken + " refunded in full (stamp duty " + txn.getStampDuty() + ")");
        Map<String, Object> after = envelope(envelopeId);
        assertEquals(0, num(before.get("held_amount")).compareTo(num(after.get("held_amount"))));
        assertEquals(0, num(before.get("remaining_amount")).compareTo(num(after.get("remaining_amount"))));
    }

    @Test
    void lateFailureGivesTheReservePaidPartOfTheFeeBackToTheReserve() throws Exception {
        Long envelopeId = envelopeWithMoney("20000");
        // A small Fee Cover that pays only part of the fee; the wallet pays the rest.
        jdbc.update("INSERT INTO fee_reserves (user_id, balance, initial_amount, estimated_total_fees, shortfall,"
                + " created_at, updated_at) VALUES (?, 30, 30, 0, 0, now(), now())"
                + " ON CONFLICT (user_id) DO UPDATE SET balance = 30", sender.getId());
        BigDecimal walletBefore = walletBalance();
        BigDecimal reserveBefore = reserveBalance();
        nameCheckAnswers();
        bankAccepts("SESS-LATE-RES");

        mvc.perform(post("/envelopes/" + envelopeId + "/transfer-external").with(user(sender.getEmail()).roles("USER"))
                        .contentType(MediaType.APPLICATION_JSON).content(bankBody("12000")))
                .andExpect(status().is2xxSuccessful());
        TransactionLog txn = logsOf(sender).stream()
                .filter(l -> l.getReference() != null && l.getReference().startsWith("EXT-")
                        && !l.getReference().endsWith("-FEE"))
                .findFirst().orElseThrow();
        assertEquals(0, BigDecimal.ZERO.compareTo(reserveBalance()), "the reserve paid its ₦30 towards the fee");

        settlement.settleExternalTransfer(txn.getReference(), "FAILED");
        settlement.settleExternalTransfer(txn.getReference(), "FAILED"); // a repeated webhook changes nothing

        assertEquals(0, reserveBefore.compareTo(reserveBalance()), "the ₦30 is back in the reserve");
        assertEquals(0, walletBefore.compareTo(walletBalance()), "the wallet's own part is back in the wallet");
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM fee_reserve_transactions WHERE reference = ?",
                Integer.class, "fee-cover-return:" + txn.getReference()), "returned once");
    }

    @Test
    void lateFailureNeverRefundsAFeeThatWasNotTaken() {
        Long envelopeId = envelopeWithMoney();
        // An older-provider transfer: the amount is held, but no wallet fee was taken (no WFT- log).
        jdbc.update("UPDATE envelopes SET held_amount = held_amount + 2000, remaining_amount = remaining_amount - 2000"
                + " WHERE id = ?", envelopeId);
        String ref = "EXT-" + UUID.randomUUID();
        Long budgetId = jdbc.queryForObject("SELECT budget_id FROM envelopes WHERE id = ?", Long.class, envelopeId);
        logs.saveAndFlush(TransactionLog.builder()
                .userId(sender.getId()).budgetId(budgetId).sourceEnvelopeId(envelopeId)
                .amount(new BigDecimal("-2000")).fee(BigDecimal.ZERO)
                .transactionType(com.moniewise.moniewise_backend.enums.TransactionType.ENVELOPE_TO_EXTERNAL)
                .status(TransactionStatus.PROCESSING).reference(ref).providerName("SECUREWAVE")
                .description("Transfer to Ada").createdAt(LocalDateTime.now()).build());
        BigDecimal walletBefore = walletBalance();

        settlement.settleExternalTransfer(ref, "FAILED");

        assertEquals(0, walletBefore.compareTo(walletBalance()), "no refund of a bank charge that was never taken");
        assertEquals(0, BigDecimal.ZERO.compareTo(num(envelope(envelopeId).get("held_amount"))));
    }

    private static String boundToThread() {
        if (TransactionSynchronizationManager.isSynchronizationActive()
                || !TransactionSynchronizationManager.getResourceMap().isEmpty()) {
            return "scope=" + TransactionSynchronizationManager.isSynchronizationActive()
                    + " resources=" + TransactionSynchronizationManager.getResourceMap().keySet();
        }
        return "nothing";
    }
}
