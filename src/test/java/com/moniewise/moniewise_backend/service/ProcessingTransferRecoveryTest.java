package com.moniewise.moniewise_backend.service;

import com.moniewise.moniewise_backend.entity.TransactionLog;
import com.moniewise.moniewise_backend.enums.TransactionStatus;
import com.moniewise.moniewise_backend.exception.EntityNotFoundException;
import com.moniewise.moniewise_backend.psp.PaymentGateway;
import com.moniewise.moniewise_backend.psp.PaymentGatewayResolver;
import com.moniewise.moniewise_backend.psp.TransferCheck;
import com.moniewise.moniewise_backend.psp.TransferCheck.State;
import com.moniewise.moniewise_backend.repository.TransactionLogRepository;
import com.moniewise.moniewise_backend.repository.WithdrawalRepository;
import com.moniewise.moniewise_backend.service.ProcessingTransferRecoveryScheduler.Verdict;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * What we make of the bank's answer about a transfer. The rule under test: only a clear yes or no ends
 * it, because a wrong "not paid" gives a customer money that already left.
 */
class ProcessingTransferRecoveryTest {

    private static final String OURS = "WD-1-aaa";
    private static final String KNOWN_PAID = "WD-9-known";
    private static final String KNOWN_PAID_INSIDE = "REV-WD-9-known";
    private static final String SESSION = "SESSION-1";
    private static final BigDecimal AMOUNT = new BigDecimal("2000.00");

    private final TransactionLogRepository logs = mock(TransactionLogRepository.class);
    private final WithdrawalRepository withdrawals = mock(WithdrawalRepository.class);
    private final ExternalTransferSettlementService budgets = mock(ExternalTransferSettlementService.class);
    private final PaymentGateway gateway = mock(PaymentGateway.class);
    private final WalletService wallet = mock(WalletService.class);
    private final EnvelopeService envelopes = mock(EnvelopeService.class);
    private final SavingsService savings = mock(SavingsService.class);

    /** What the bank says about each reference. Everything else gets {@link #otherwise}. */
    private final Map<String, TransferCheck> bank = new HashMap<>();
    private TransferCheck otherwise = new TransferCheck(State.UNCLEAR, "25", null, null, "unable to locate record");
    private final List<String> asked = new ArrayList<>();

    private ProcessingTransferRecoveryScheduler job;

    @BeforeEach
    void setUp() {
        PaymentGatewayResolver gateways = mock(PaymentGatewayResolver.class);
        when(gateways.resolveByProviderName("RUBIES")).thenReturn(gateway);
        when(gateway.checkTransfer(anyString())).thenAnswer(i -> {
            asked.add(i.getArgument(0));
            return bank.getOrDefault(i.<String>getArgument(0), otherwise);
        });
        job = new ProcessingTransferRecoveryScheduler(logs, withdrawals, budgets, gateways, wallet, envelopes,
                savings, new int[0]);
        // By default the bank finds what we know it paid.
        TransactionLog known = log(KNOWN_PAID, TransactionStatus.COMPLETED, 60);
        TransactionLog knownInside = log(KNOWN_PAID_INSIDE, TransactionStatus.COMPLETED, 60);
        knownInside.setAmount(new BigDecimal("10"));
        when(logs.findLatestPaidBankTransfers(any(), any())).thenReturn(List.of(known));
        when(logs.findLatestCollectedFees(any(), any())).thenReturn(List.of(knownInside));
        bank.put(KNOWN_PAID, record(State.PAID, "SESSION-9", AMOUNT));
        bank.put(KNOWN_PAID_INSIDE, record(State.PAID, "SESSION-8", new BigDecimal("10")));
    }

    // ── The bank's answer to our request was lost ───────────────────────────

    @Test
    void aRecordWithOurAmountIsAnAnswer() {
        bank.put(OURS, record(State.PAID, SESSION, AMOUNT));
        assertVerdict(Verdict.PAID, unanswered(5));
        assertEquals(SESSION, job.whatHappened(unanswered(5)).sessionId(), "we keep the bank's own reference");

        bank.put(OURS, record(State.NOT_PAID, SESSION, AMOUNT));
        assertVerdict(Verdict.NOT_PAID, unanswered(5));
    }

    @Test
    void aRecordForAnotherAmountIsForAPerson() {
        bank.put(OURS, record(State.PAID, SESSION, new BigDecimal("10")));
        assertVerdict(Verdict.WAIT, unanswered(60));
        bank.put(OURS, record(State.NOT_PAID, SESSION, new BigDecimal("10")));
        assertVerdict(Verdict.WAIT, unanswered(60));
    }

    @Test
    void noRecordCountsAfterAQuarterOfAnHour() {
        assertVerdict(Verdict.WAIT, unanswered(5));
        assertVerdict(Verdict.WAIT, unanswered(14));
        assertVerdict(Verdict.NOT_PAID, unanswered(16));
    }

    @Test
    void noRecordMeansNothingWhenTheBankCannotFindWhatItSurelyPaid() {
        bank.remove(KNOWN_PAID);
        assertVerdict(Verdict.WAIT, unanswered(60));
        when(logs.findLatestPaidBankTransfers(any(), any())).thenReturn(List.of());
        assertVerdict(Verdict.WAIT, unanswered(60));
    }

    @Test
    void noRecordMeansNothingWhenTheBankSaysSomethingElseAboutAMadeUpReference() {
        bank.put(OURS, new TransferCheck(State.UNCLEAR, "77", null, null, "something about this one"));
        assertVerdict(Verdict.WAIT, unanswered(60));
    }

    /** A bank that answers "ok" to every question has told us nothing. */
    @Test
    void aBareOkIsNotAnAnswer() {
        otherwise = new TransferCheck(State.PAID, "00", null, null, "successful");
        bank.clear();
        assertVerdict(Verdict.WAIT, unanswered(5));
        assertVerdict(Verdict.WAIT, unanswered(60));
        // Nor is our own reference coming back.
        bank.put(OURS, new TransferCheck(State.PAID, "00", OURS, null, "successful"));
        assertVerdict(Verdict.WAIT, unanswered(60));
    }

    @Test
    void aBareNoIsCheckedLikeNoRecord() {
        bank.put(OURS, new TransferCheck(State.NOT_PAID, "51", null, null, "not enough money"));
        assertVerdict(Verdict.WAIT, unanswered(5));
        assertVerdict(Verdict.NOT_PAID, unanswered(16));
        bank.remove(KNOWN_PAID);
        assertVerdict(Verdict.WAIT, unanswered(16));
    }

    @ParameterizedTest
    @EnumSource(value = State.class, names = {"PENDING", "NO_ANSWER"})
    void stillWorkingOnItOrNoAnswerMeansWaiting(State state) {
        bank.put(OURS, TransferCheck.of(state));
        assertVerdict(Verdict.WAIT, unanswered(5));
        assertVerdict(Verdict.WAIT, unanswered(6 * 24 * 60));
    }

    @Test
    void aBankThatCannotBeReachedMeansWaiting() {
        when(gateway.checkTransfer(anyString())).thenThrow(new RuntimeException("no connection"));
        assertVerdict(Verdict.WAIT, unanswered(60));
        assertVerdict(Verdict.WAIT, accepted(60));
        reset(gateway);
        assertVerdict(Verdict.WAIT, unanswered(60)); // answers null
    }

    /** Payments between two Rubies accounts may be looked up in another place than those to other banks. */
    @Test
    void eachKindIsCheckedAgainstItsOwnKind() {
        TransactionLog toFriend = log("WP2P-RB-DB-" + "WP2P-RB-1", TransactionStatus.PENDING, 60);
        toFriend.setCounterpartyUserId(7L);
        bank.remove(KNOWN_PAID_INSIDE);
        assertVerdict(Verdict.WAIT, toFriend);
        bank.put(KNOWN_PAID_INSIDE, record(State.PAID, "SESSION-8", new BigDecimal("10")));
        bank.remove(KNOWN_PAID);
        assertVerdict(Verdict.NOT_PAID, toFriend);
        assertVerdict(Verdict.WAIT, unanswered(60));
    }

    @Test
    void aFriendWhoHasTheMoneyIsProofEnough() {
        TransactionLog toFriend = log("WP2P-RB-DB-WP2P-RB-1", TransactionStatus.PENDING, 5);
        toFriend.setCounterpartyUserId(7L);
        when(logs.friendWasCredited(7L, AMOUNT, "WP2P-RB-1")).thenReturn(true);
        assertVerdict(Verdict.PAID, toFriend);
        assertTrue(asked.isEmpty());
    }

    // ── The bank accepted it ────────────────────────────────────────────────

    @Test
    void anAcceptedTransferFollowsTheBanksWord() {
        bank.put(SESSION, TransferCheck.of(State.PAID));
        assertVerdict(Verdict.PAID, accepted(1));
        bank.put(SESSION, TransferCheck.of(State.NOT_PAID, "51"));
        assertVerdict(Verdict.NOT_PAID, accepted(1));
        bank.put(SESSION, TransferCheck.of(State.PENDING));
        assertVerdict(Verdict.WAIT, accepted(60));
        bank.put(SESSION, TransferCheck.of(State.NO_ANSWER));
        assertVerdict(Verdict.WAIT, accepted(60));
    }

    @Test
    void anAcceptedTransferIsNeverRefundedForMissingPaperwork() {
        assertVerdict(Verdict.WAIT, accepted(6 * 24 * 60));
        assertTrue(asked.contains(OURS), "we also asked with our own reference");
        bank.put(OURS, record(State.PAID, "SESSION-OTHER", AMOUNT));
        assertVerdict(Verdict.PAID, accepted(60));
        bank.put(OURS, record(State.PAID, "SESSION-OTHER", new BigDecimal("10")));
        assertVerdict(Verdict.WAIT, accepted(60));
    }

    // ── Finishing ───────────────────────────────────────────────────────────

    @Test
    void everyKindOfTransferIsFinishedInItsOwnPlace() {
        TransactionLog walletFriend = open("WP2P-RB-DB-WP2P-RB-1");
        TransactionLog budgetFriend = open("P2P-RB-DB-P2P-RB-2");
        TransactionLog savingsFriend = open("P2P-RB-SV-DB-P2P-RB-SV-3");
        TransactionLog budgetBank = open("EXT-4");
        budgetBank.setSourceEnvelopeId(4L);
        TransactionLog automatic = open("AUTO-EXT-5");
        automatic.setSourceEnvelopeId(5L);
        TransactionLog toBank = open("WD-6");
        when(withdrawals.findIdByClientReference("WD-6")).thenReturn(Optional.of(66L));
        for (String sentAs : List.of("WP2P-RB-1", "P2P-RB-2", "P2P-RB-SV-3", "EXT-4", "AUTO-EXT-5", "WD-6")) {
            bank.put(sentAs, record(State.PAID, SESSION, AMOUNT));
        }
        theOpenOnesAre(walletFriend, budgetFriend, savingsFriend, budgetBank, automatic, toBank);

        job.recoverStuckTransfers();

        verify(wallet).settleLateWalletP2P(walletFriend.getId(), true, SESSION, null);
        verify(envelopes).settleLateEnvelopeP2P(budgetFriend.getId(), true, SESSION, null);
        verify(savings).settleLateSavingsP2P(savingsFriend.getId(), true, SESSION, null);
        verify(budgets).settleExternalTransfer("EXT-4", "SUCCESS", SESSION);
        verify(budgets).settleExternalTransfer("AUTO-EXT-5", "SUCCESS", SESSION);
        verify(wallet).confirmWithdrawalPaid(66L, SESSION);
    }

    @Test
    void aBankThatIsDownIsNotAskedAboutEverything() {
        otherwise = TransferCheck.of(State.NO_ANSWER, "timeout");
        bank.clear();
        theOpenOnesAre(open("WD-1"), open("WD-2"), open("WD-3"), open("WD-4"), open("WD-5"));
        job.recoverStuckTransfers();
        assertEquals(List.of("WD-1", "WD-2", "WD-3"), asked);
    }

    @Test
    void oneBrokenRecordDoesNotStopTheOthers() {
        bank.put("WD-1", record(State.PAID, SESSION, AMOUNT));
        bank.put("WD-2", record(State.PAID, SESSION, AMOUNT));
        when(withdrawals.findIdByClientReference("WD-1")).thenThrow(new IllegalStateException("broken"));
        when(withdrawals.findIdByClientReference("WD-2")).thenReturn(Optional.of(2L));
        theOpenOnesAre(open("WD-1"), open("WD-2"));
        job.recoverStuckTransfers();
        verify(wallet).confirmWithdrawalPaid(2L, SESSION);
    }

    @Test
    void theControlQuestionsAreAskedOncePerRun() {
        when(withdrawals.findIdByClientReference(anyString())).thenReturn(Optional.of(1L));
        theOpenOnesAre(open("WD-1"), open("WD-2"), open("WD-3"));
        job.recoverStuckTransfers();
        assertEquals(1, asked.stream().filter(KNOWN_PAID::equals).count());
        assertEquals(1, asked.stream().filter(r -> r.startsWith("WD-0-")).count());
        verify(wallet, times(3)).markWithdrawalFailed(eq(1L), contains("no record"));
    }

    @Test
    void moneyTheBankAlreadyReturnedAsADepositIsNotAddedAgain() {
        TransactionLog returned = open("WD-1");
        when(logs.wasReturnedAsDeposit(eq(returned.getUserId()), eq(AMOUNT), any())).thenReturn(true);
        theOpenOnesAre(returned);
        job.recoverStuckTransfers();
        verifyNoInteractions(wallet);
    }

    @Test
    void aQuickCheckOnlyTouchesOpenRubiesTransfers() {
        TransactionLog done = log("WD-1", TransactionStatus.COMPLETED, 1);
        TransactionLog elsewhere = open("WD-2");
        elsewhere.setProviderName("PROVIDUS");
        when(logs.findByReference("WD-1")).thenReturn(Optional.of(done));
        when(logs.findByReference("WD-2")).thenReturn(Optional.of(elsewhere));
        job.checkNow("WD-1");
        job.checkNow("WD-2");
        job.checkNow("WD-3");
        assertTrue(asked.isEmpty());
    }

    // ── Closing one by hand ─────────────────────────────────────────────────

    /**
     * During a release the old server may still be sending while it stops. The money has left by then, so
     * this must not look like a failed transfer: the next server asks the bank about it.
     */
    @Test
    void aServerThatIsStoppingCannotBookAQuickCheckAndThatIsNoError() {
        ProcessingTransferRecoveryScheduler stopping = new ProcessingTransferRecoveryScheduler(logs, withdrawals,
                budgets, mock(PaymentGatewayResolver.class), wallet, envelopes, savings, new int[]{5, 15});
        stopping.stopQuickChecks();
        assertDoesNotThrow(() -> stopping.scheduleImmediateRecovery(OURS, SESSION));
    }

    @Test
    void aPersonCanCloseAnOpenTransferOnce() {
        TransactionLog stuck = open("WD-1");
        when(logs.findByReference("WD-1")).thenReturn(Optional.of(stuck));
        when(withdrawals.findIdByClientReference("WD-1")).thenReturn(Optional.of(1L));
        assertTrue(job.closeByHand("WD-1", false, "ops"));
        verify(wallet).markWithdrawalFailed(eq(1L), anyString());
        stuck.setStatus(TransactionStatus.FAILED);
        assertFalse(job.closeByHand("WD-1", true, "ops"));
        verify(wallet, never()).confirmWithdrawalPaid(any(), any());
    }

    @Test
    void onlyTransfersCanBeClosedByHand() {
        for (String reference : List.of("EXT-1-FEE", "REV-WD-1", "DEP-1")) {
            when(logs.findByReference(reference)).thenReturn(Optional.of(open(reference)));
            assertThrows(EntityNotFoundException.class, () -> job.closeByHand(reference, false, "ops"), reference);
        }
        assertThrows(EntityNotFoundException.class, () -> job.closeByHand("WD-404", false, "ops"));
    }

    // ── helpers ─────────────────────────────────────────────────────────────

    private void assertVerdict(Verdict expected, TransactionLog log) {
        var finding = job.whatHappened(log);
        assertEquals(expected, finding.verdict(), String.valueOf(finding.reason()));
    }

    private static TransferCheck record(State state, String sessionId, BigDecimal amount) {
        return new TransferCheck(state, state == State.PAID ? "00" : "51", sessionId, amount, "details");
    }

    private void theOpenOnesAre(TransactionLog... open) {
        when(logs.findOpenBankTransfers(any(), any(), any())).thenReturn(List.of(open));
    }

    private static TransactionLog unanswered(int minutesAgo) {
        return log(OURS, TransactionStatus.PROCESSING, minutesAgo);
    }

    private static TransactionLog accepted(int minutesAgo) {
        TransactionLog log = log(OURS, TransactionStatus.PROCESSING, minutesAgo);
        log.setProviderReference(SESSION);
        return log;
    }

    private static TransactionLog open(String reference) {
        return log(reference, TransactionStatus.PENDING, 60);
    }

    private static long nextId = 1;

    private static TransactionLog log(String reference, TransactionStatus status, int minutesAgo) {
        TransactionLog log = TransactionLog.builder()
                .userId(1L)
                .reference(reference)
                .amount(AMOUNT)
                .status(status)
                .providerName("RUBIES")
                .createdAt(LocalDateTime.now().minusMinutes(minutesAgo))
                .build();
        log.setId(nextId++);
        return log;
    }
}
