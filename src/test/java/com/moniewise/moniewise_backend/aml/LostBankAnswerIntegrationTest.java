package com.moniewise.moniewise_backend.aml;

import com.moniewise.moniewise_backend.config.StartupSettlementRunner;
import com.moniewise.moniewise_backend.entity.User;
import com.moniewise.moniewise_backend.service.ExternalTransferSettlementService;
import com.moniewise.moniewise_backend.service.StuckPendingTransferWatch;
import com.moniewise.moniewise_backend.testsupport.FakeBank;
import com.moniewise.moniewise_backend.testsupport.FakeBank.Mode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MvcResult;

import java.math.BigDecimal;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * The bank may have paid although we never heard so. Then the money is held, the customer sees
 * "processing", and only a clear yes or no from the bank ends it.
 * Skipped unless AML_IT=true; see scripts/run-aml-integration-tests.sh.
 */
@EnabledIfEnvironmentVariable(named = "AML_IT", matches = "true")
class LostBankAnswerIntegrationTest extends TransferTestBase {

    // ── The bank paid, its answer never arrived ─────────────────────────────

    @ParameterizedTest
    @EnumSource(From.class)
    void theMoneyStaysHeldAndTheTransferIsFinishedLater(From from) throws Exception {
        Way way = ready(from);
        BigDecimal before = canSpend();
        bank.mode = Mode.PAY_THEN_DROP;
        String code = newCode();

        MvcResult r = send(way, "2000", code);

        assertEquals(202, r.getResponse().getStatus(), "not a plain success: " + show(r));
        assertEquals("PROCESSING", whatHappenedTo(code));
        BigDecimal held = canSpend();
        assertTrue(before.subtract(held).compareTo(new BigDecimal("2000")) >= 0, "the money is out of reach: " + held);

        makeOlder(sender, "5 minutes");
        followUps.recoverStuckTransfers();
        assertEquals("SENT", whatHappenedTo(code));
        assertMoney(held, canSpend(), "nothing came back");
        assertEquals(1, arrived(way).size());

        followUps.recoverStuckTransfers();
        assertMoney(held, canSpend(), "asking again changes nothing");
    }

    @ParameterizedTest
    @ValueSource(strings = {"PAY_THEN_502", "PAY_THEN_NONSENSE", "PAY_THEN_EMPTY", "PAY_THEN_ODD_CODE"})
    void anAnswerWeCannotReadIsTreatedTheSame(Mode mode) throws Exception {
        for (From from : List.of(From.WALLET_TO_BANK, From.ENVELOPE_TO_BANK, From.WALLET_TO_FRIEND)) {
            Way way = ready(from);
            bank.mode = mode;
            String code = newCode();
            MvcResult r = send(way, "2000", code);
            assertEquals(202, r.getResponse().getStatus(), from + " " + mode + " " + show(r));
            assertEquals("PROCESSING", whatHappenedTo(code), from + " " + mode);
        }
    }

    @Test
    void anAutomaticTransferIsNotSentAgain() throws Exception {
        Long envelope = envelopeWithMoney("10000");
        Long task = dueAutoTransfer(envelope);
        bank.mode = Mode.PAY_THEN_DROP;
        runSchedulerUntilDone(task);
        assertEquals(1, bank.paidTo(bankAccount).size());
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM scheduled_tasks WHERE envelope_id = ?"
                + " AND task_type = 'AUTO_TRANSFER' AND status = 'PENDING'", Integer.class, envelope), "no second send is booked");

        makeOlder(sender, "5 minutes");
        followUps.recoverStuckTransfers();
        assertEquals("COMPLETED", logStatus("AUTO-EXT-%"));
        assertMoney("0", held(envelope), "nothing is held any more");
    }

    // ── The bank never paid ─────────────────────────────────────────────────

    @ParameterizedTest
    @EnumSource(From.class)
    void aTransferTheBankNeverSawComesBackOnce(From from) throws Exception {
        theBankHasPaidOthersBefore();
        Way way = ready(from);
        BigDecimal before = canSpend();
        bank.mode = Mode.DROP_WITHOUT_PAYING;
        String code = newCode();
        assertAccepted(send(way, "2000", code));
        BigDecimal held = canSpend();

        makeOlder(sender, "10 minutes");
        followUps.recoverStuckTransfers();
        assertMoney(held, canSpend(), "ten minutes is too early to believe that the bank has no record");

        makeOlder(sender, "6 minutes");
        followUps.recoverStuckTransfers();
        assertEquals("FAILED", whatHappenedTo(code));
        assertMoney(before, canSpend(), "everything is back, the fee too");

        followUps.recoverStuckTransfers();
        assertMoney(before, canSpend(), "and only once");
        assertTrue(arrived(way).isEmpty());
    }

    @ParameterizedTest
    @EnumSource(From.class)
    void withoutProofThatTheBankKnowsOurReferenceTheMoneyStaysHeld(From from) throws Exception {
        theBankHasPaidOthersBefore();
        Way way = ready(from);
        bank.mode = Mode.PAY_THEN_DROP; // it did pay, but cannot find it by what we know
        bank.findsOurReference = false;
        String code = newCode();
        assertAccepted(send(way, "2000", code));
        BigDecimal held = canSpend();
        makeOlder(sender, "2 hours");
        followUps.recoverStuckTransfers();
        assertEquals("PROCESSING", whatHappenedTo(code));
        assertMoney(held, canSpend(), "a refund here would pay twice");
    }

    @ParameterizedTest
    @EnumSource(From.class)
    void aKnownPaidTransferOfAnotherKindProvesNothing(From from) throws Exception {
        theBankHasPaidOthersBefore();
        // Only the one of the other kind is known to be paid.
        if (from.toFriend()) {
            jdbc.update("DELETE FROM transaction_logs WHERE reference LIKE 'REV-%'");
        } else {
            jdbc.update("UPDATE transaction_logs SET provider_reference = NULL WHERE status = 'COMPLETED'"
                    + " AND (reference LIKE 'WD-%' OR reference LIKE 'EXT-%' OR reference LIKE 'AUTO-EXT-%')");
        }
        Way way = ready(from);
        bank.mode = Mode.DROP_WITHOUT_PAYING;
        String code = newCode();
        assertAccepted(send(way, "2000", code));
        makeOlder(sender, "20 minutes");
        followUps.recoverStuckTransfers();
        assertEquals("PROCESSING", whatHappenedTo(code));
    }

    /**
     * Somebody else's transfer to a bank, with its fee to our own account, finished and known to the bank by
     * our reference. The first is the kind that leaves Rubies, the second the kind that stays inside.
     */
    private void theBankHasPaidOthersBefore() throws Exception {
        User now = sender;
        String nowTo = bankAccount;
        sender = customer("Earlier", new BigDecimal("50000"));
        bankAccount = "0100000001";
        assertAccepted(send(ready(From.WALLET_TO_BANK), "2000", newCode()));
        makeOlder(sender, "5 minutes");
        followUps.recoverStuckTransfers();
        assertEquals("COMPLETED", logStatus("WD-%"));
        eventually("the fee", () -> "COMPLETED".equals(logStatus("REV-WD-%")));
        sender = now;
        bankAccount = nowTo;
        bank.sendRequests.clear();
    }

    // ── The bank accepted it and later gives an unclear answer ──────────────

    @ParameterizedTest
    @ValueSource(strings = {"22", "96", "25", "12", "77", "09"})
    void onlyAPlainNoFromTheBankGivesMoneyBack(String code) throws Exception {
        for (From from : List.of(From.WALLET_TO_BANK, From.ENVELOPE_TO_BANK, From.SAVINGS_TO_BANK)) {
            Way way = ready(from);
            String transfer = newCode();
            bank.statusCode = null;
            assertAccepted(send(way, "2000", transfer));
            BigDecimal held = canSpend();
            bank.statusCode = code;
            makeOlder(sender, "20 minutes");
            followUps.recoverStuckTransfers();
            assertEquals("PROCESSING", whatHappenedTo(transfer), from + " " + code);
            assertMoney(held, canSpend(), from + ": the bank paid, and code " + code + " does not say it failed");
        }
        assertFalse(bank.statusQuestions.isEmpty());
    }

    @ParameterizedTest
    @EnumSource(value = From.class, names = {"WALLET_TO_BANK", "ENVELOPE_TO_BANK", "SAVINGS_TO_BANK"})
    void aPlainNoGivesTheMoneyBackOnce(From from) throws Exception {
        Way way = ready(from);
        BigDecimal before = canSpend();
        String code = newCode();
        assertAccepted(send(way, "2000", code));
        bank.statusCode = "51";
        makeOlder(sender, "5 minutes");
        followUps.recoverStuckTransfers();
        followUps.recoverStuckTransfers();
        assertEquals("FAILED", whatHappenedTo(code));
        assertMoney(before, canSpend(), "everything is back, once");
    }

    @Test
    void aRefusalIsRefundedEvenWhenTheBankExplainsAtLength() throws Exception {
        for (From from : From.values()) {
            Way way = ready(from);
            BigDecimal before = canSpend();
            bank.mode = Mode.REFUSE;
            bank.refusal = "The debit could not be applied. ".repeat(12);
            MvcResult r = send(way, "2000", newCode());
            assertNotEquals(2, r.getResponse().getStatus() / 100, show(r));
            assertMoney(before, canSpend(), from + ": nothing was paid, so everything comes back");
        }
    }

    // ── Messages from the bank ──────────────────────────────────────────────

    @ParameterizedTest
    @EnumSource(value = From.class, names = {"WALLET_TO_BANK", "ENVELOPE_TO_BANK"})
    void aMessageThatSaysPendingOrSomethingUnclearMovesNoMoney(From from) throws Exception {
        Way way = ready(from);
        String code = newCode();
        assertAccepted(send(way, "2000", code));
        FakeBank.Payment paid = arrived(way).get(0);
        BigDecimal held = canSpend();

        debitMessage("09", paid);
        debitMessage("96", paid);
        assertEquals("PROCESSING", whatHappenedTo(code));
        assertMoney(held, canSpend(), "still held");

        debitMessage("00", paid);
        assertEquals("SENT", whatHappenedTo(code), "the earlier messages did not hide this one");
        assertMoney(held, canSpend(), "sent once");
    }

    @ParameterizedTest
    @EnumSource(value = From.class, names = {"WALLET_TO_BANK", "ENVELOPE_TO_BANK"})
    void aMessageThatSaysRefusedGivesTheMoneyBackOnce(From from) throws Exception {
        Way way = ready(from);
        BigDecimal before = canSpend();
        String code = newCode();
        assertAccepted(send(way, "2000", code));
        FakeBank.Payment sent = arrived(way).get(0);
        debitMessage("51", sent);
        debitMessage("51", sent);
        debitMessage("61", sent);
        assertEquals("FAILED", whatHappenedTo(code));
        assertMoney(before, canSpend(), "back once");
    }

    @ParameterizedTest
    @CsvSource({"WALLET_TO_BANK, SESS-EARLY", "WALLET_TO_BANK,", "ENVELOPE_TO_BANK, SESS-EARLY", "ENVELOPE_TO_BANK,",
            "SAVINGS_TO_BANK, SESS-EARLY", "SAVINGS_TO_BANK,"})
    void theFinalAnswerMayOvertakeTheFirstOne(From from, String sessionId) throws Exception {
        Way way = ready(from);
        String code = newCode();
        bank.whileSending = reference -> {
            if (!reference.startsWith("REV-")) {
                message(FakeBank.message("DR", "00", reference, sessionId, bankAccount, new BigDecimal("2000"), "Rent"));
            }
        };
        MvcResult r = send(way, "2000", code);
        assertEquals(200, r.getResponse().getStatus(), "it has arrived, so it is not called on its way: " + show(r));
        assertEquals("SENT", whatHappenedTo(code), "a finished transfer is not opened again");
    }

    @Test
    void aFriendGetsTheMoneyOnceWhicheverNewsComesFirst() throws Exception {
        for (boolean messageFirst : new boolean[]{true, false}) {
            Way way = ready(From.WALLET_TO_FRIEND);
            BigDecimal friendHad = balance(recipient);
            bank.payments.clear();
            bank.mode = Mode.PAY_THEN_DROP;
            String code = newCode();
            assertAccepted(send(way, "2000", code));
            FakeBank.Payment paid = arrived(way).get(0);
            makeOlder(sender, "5 minutes");

            if (messageFirst) {
                creditMessage(paid, friendAccount, "Wisemonie Wallet P2P");
                bank.findsOurReference = false; // the friend's message is proof enough
                followUps.recoverStuckTransfers();
                bank.findsOurReference = true;
            } else {
                followUps.recoverStuckTransfers();
                creditMessage(paid, friendAccount, "Wisemonie Wallet P2P");
            }
            creditMessage(paid, friendAccount, "Wisemonie Wallet P2P");

            assertEquals("SENT", whatHappenedTo(code));
            assertMoney(friendHad.add(new BigDecimal("2000")), balance(recipient), "message first: " + messageFirst);
        }
    }

    /** Rubies sends the money of a failed transfer back as a payment with "reversal" in its text. */
    @ParameterizedTest
    @EnumSource(value = From.class, names = {"WALLET_TO_BANK", "ENVELOPE_TO_BANK"})
    void moneyTheBankSendsBackIsNotCountedTwice(From from) throws Exception {
        for (boolean refundedFirst : new boolean[]{true, false}) {
            Way way = ready(from);
            BigDecimal before = canSpend();
            String code = newCode();
            bank.payments.clear();
            bank.statusCode = null;
            assertAccepted(send(way, "2000", code));
            FakeBank.Payment sent = arrived(way).get(0);
            makeOlder(sender, "5 minutes");
            FakeBank.Payment back = new FakeBank.Payment("RET-" + code, "SESS-RET-" + code, bankAccount, "090175",
                    accountOf(sender), new BigDecimal("2000"), sent.at());
            bank.statusCode = "51";

            if (refundedFirst) {
                followUps.recoverStuckTransfers();
            }
            creditMessage(back, accountOf(sender), "REVERSAL of " + sent.reference());
            creditMessage(back, accountOf(sender), "REVERSAL of " + sent.reference());
            followUps.recoverStuckTransfers();

            assertEquals("FAILED", whatHappenedTo(code));
            assertMoney(before, canSpend(), "refunded first: " + refundedFirst);
        }
    }

    // ── The budget is gone by the time we know ──────────────────────────────

    @ParameterizedTest
    @EnumSource(value = From.class, names = {"ENVELOPE_TO_BANK", "ENVELOPE_TO_FRIEND"})
    void aRefundFindsItsWayWhenTheBudgetWasDeleted(From from) throws Exception {
        theBankHasPaidOthersBefore();
        Way way = ready(from);
        BigDecimal before = canSpend();
        bank.mode = Mode.DROP_WITHOUT_PAYING;
        String code = newCode();
        assertAccepted(send(way, "2000", code));
        budgetService.deleteBudget(budgetOf(way.source()), sender.getEmail());

        makeOlder(sender, "20 minutes");
        followUps.recoverStuckTransfers();

        assertEquals("FAILED", whatHappenedTo(code));
        assertMoney(before, balance(sender), "all of it is in the wallet, where the customer can reach it");
        assertMoney("0", held(way.source()), "nothing is left behind");
    }

    @ParameterizedTest
    @EnumSource(value = From.class, names = {"ENVELOPE_TO_BANK", "ENVELOPE_TO_FRIEND"})
    void aPaidTransferIsFinishedWhenTheBudgetWasDeleted(From from) throws Exception {
        Way way = ready(from);
        bank.mode = Mode.PAY_THEN_DROP;
        String code = newCode();
        assertAccepted(send(way, "2000", code));
        BigDecimal held = canSpend();
        budgetService.deleteBudget(budgetOf(way.source()), sender.getEmail());

        makeOlder(sender, "5 minutes");
        followUps.recoverStuckTransfers();

        assertEquals("SENT", whatHappenedTo(code));
        assertMoney(held, balance(sender), "the rest of the budget is back in the wallet, the transfer is not");
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM envelopes WHERE id = ?"
                + " AND (total_remaining_amount < 0 OR held_amount <> 0)", Integer.class, way.source()));
    }

    // ── A restart ───────────────────────────────────────────────────────────

    @Autowired private StartupSettlementRunner onStartup;

    @Test
    void aRestartAsksTheBankInsteadOfCallingTransfersSent() throws Exception {
        Way refused = ready(From.ENVELOPE_TO_BANK);
        BigDecimal before = canSpend();
        String code = newCode();
        assertAccepted(send(refused, "2000", code));
        makeOlder(sender, "20 minutes");

        bank.statusCode = "96";
        int asked = bank.statusQuestions.size();
        onStartup.settleStuckTransfersOnStartup();
        eventually("the question", () -> bank.statusQuestions.size() > asked);
        Thread.sleep(300);
        assertEquals("PROCESSING", whatHappenedTo(code), "the bank did not say");

        bank.statusCode = "51";
        onStartup.settleStuckTransfersOnStartup();
        eventually("the refund", () -> "REVERSED".equals(logStatus("EXT-%")));
        assertMoney(before, canSpend(), "the bank did not pay, so the customer has everything back");
    }

    // ── Our own fee sweep ───────────────────────────────────────────────────

    @Autowired private ExternalTransferSettlementService budgetTransfers;

    @Test
    void aFeeIsNeverTakenTwice() throws Exception {
        bank.feeMode = Mode.PAY_THEN_DROP;
        assertAccepted(send(ready(From.ENVELOPE_TO_BANK), "2000", newCode()));
        makeOlder(sender, "5 minutes");
        followUps.recoverStuckTransfers();
        eventually("the sweep", () -> feeSweeps() == 1);
        Thread.sleep(300);
        assertEquals("PENDING", logStatus("REV-EXT-%"), "we do not know, so it is not called failed");

        bank.feeMode = Mode.ACCEPT;
        budgetTransfers.retryFailedFeeCollections();
        eventually("the answer", () -> "COMPLETED".equals(logStatus("REV-EXT-%")));
        budgetTransfers.retryFailedFeeCollections();
        Thread.sleep(300);
        assertEquals(1, feeSweeps(), "the bank was asked, not paid again");
    }

    @Test
    void aFeeTheBankRefusedIsTakenLater() throws Exception {
        bank.feeMode = Mode.REFUSE;
        assertAccepted(send(ready(From.ENVELOPE_TO_BANK), "2000", newCode()));
        makeOlder(sender, "5 minutes");
        followUps.recoverStuckTransfers();
        eventually("the refusal", () -> "FAILED".equals(logStatus("REV-EXT-%")));

        bank.feeMode = Mode.ACCEPT;
        budgetTransfers.retryFailedFeeCollections();
        eventually("the fee", () -> "COMPLETED".equals(logStatus("REV-EXT-%")));
        assertEquals(1, bank.payments.stream().filter(p -> isFeeOfThisCustomer(p.reference())).count());
    }

    private long feeSweeps() {
        return bank.sendRequests.stream().filter(this::isFeeOfThisCustomer).count();
    }

    private boolean isFeeOfThisCustomer(String reference) {
        return reference.startsWith("REV-") && jdbc.queryForObject("SELECT count(*) FROM transaction_logs"
                + " WHERE user_id = ? AND reference = ?", Integer.class, sender.getId(), reference) > 0;
    }

    // ── The last way out: a person ──────────────────────────────────────────

    @ParameterizedTest
    @EnumSource(From.class)
    void anAdminCanCloseATransferTheBankIsNotClearAbout(From from) throws Exception {
        for (boolean paid : new boolean[]{true, false}) {
            Way way = ready(from);
            BigDecimal before = canSpend();
            bank.mode = Mode.PAY_THEN_DROP;
            bank.findsOurReference = false;
            String code = newCode();
            assertAccepted(send(way, "2000", code));
            BigDecimal held = canSpend();
            String reference = openReference();

            assertEquals(403, mvc.perform(post("/admin/rubies/settle/" + reference + "?paid=" + paid)
                    .with(user(sender.getEmail()).roles("USER"))).andReturn().getResponse().getStatus());
            for (int i = 0; i < 2; i++) { // a second click changes nothing
                mvc.perform(post("/admin/rubies/settle/" + reference + "?paid=" + paid)
                        .with(user("ops@example.test").roles("ADMIN"))).andReturn();
            }

            assertEquals(paid ? "SENT" : "FAILED", whatHappenedTo(code), from + " paid=" + paid);
            assertMoney(paid ? held : before, canSpend(), from + " paid=" + paid);
        }
    }

    @Autowired private StuckPendingTransferWatch watch;

    @Test
    void theAdminsHearAboutATransferTheBankIsNotClearAbout() throws Exception {
        User admin = customer("Ops", BigDecimal.ZERO);
        jdbc.update("UPDATE users SET role = 'ADMIN' WHERE id = ?", admin.getId());
        bank.mode = Mode.PAY_THEN_DROP;
        assertAccepted(send(ready(From.WALLET_TO_BANK), "2000", newCode()));
        String reference = openReference();
        makeOlder(sender, "20 minutes");
        watch.report();
        verify(notifications, never()).sendNotification(eq(admin.getId().toString()), contains(reference), any());
        makeOlder(sender, "20 minutes");
        watch.report();
        watch.report();
        verify(notifications, times(1)).sendNotification(eq(admin.getId().toString()), contains(reference), any());
    }

    // ── helpers ─────────────────────────────────────────────────────────────

    private void message(String body) {
        try {
            MvcResult r = mvc.perform(post("/api/webhooks/rubies").header("X-Bank-Key", "test-only")
                    .contentType(MediaType.APPLICATION_JSON).content(body)).andReturn();
            assertAccepted(r);
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    private void debitMessage(String code, FakeBank.Payment p) {
        message(FakeBank.message("DR", code, p.reference(), p.sessionId(), p.toAccount(), p.amount(), "Rent"));
    }

    private void creditMessage(FakeBank.Payment p, String account, String narration) {
        message(FakeBank.message("CR", "00", p.reference(), p.sessionId(), account, p.amount(), narration));
    }

    private String accountOf(User u) {
        return wallets.findByUserId(u.getId()).orElseThrow().getAccountNumber();
    }

    /** The newest of this person's history rows with such a reference. */
    private String logStatus(String referenceLike) {
        return jdbc.queryForList("SELECT status FROM transaction_logs WHERE user_id = ? AND reference LIKE ?"
                        + " AND reference NOT LIKE '%-FEE' ORDER BY id DESC LIMIT 1", String.class, sender.getId(), referenceLike)
                .stream().findFirst().orElse(null);
    }

    private String openReference() {
        return jdbc.queryForObject("SELECT reference FROM transaction_logs WHERE user_id = ?"
                + " AND status IN ('PENDING', 'PROCESSING') AND reference NOT LIKE '%-FEE' AND reference NOT LIKE 'REV-%'"
                + " AND reference NOT LIKE 'WFT-%' ORDER BY id DESC LIMIT 1", String.class, sender.getId());
    }

    private BigDecimal held(Long envelopeId) {
        return jdbc.queryForObject("SELECT held_amount FROM envelopes WHERE id = ?", BigDecimal.class, envelopeId);
    }

    private Long dueAutoTransfer(Long envelopeId) {
        jdbc.update("UPDATE envelopes SET is_automated = true WHERE id = ?", envelopeId);
        jdbc.update("INSERT INTO envelope_auto_transfers (envelope_id, user_id, bank_code, bank_name, account_number,"
                + " account_name, created_at, updated_at) VALUES (?, ?, '058', 'GTBank', ?, 'ADA OKAFOR', now(), now())",
                envelopeId, sender.getId(), bankAccount);
        jdbc.update("INSERT INTO scheduled_tasks (envelope_id, task_type, trigger_time, status, retry_count, created_at)"
                + " VALUES (?, 'AUTO_TRANSFER', now() - interval '1 minute', 'PENDING', 0, now())", envelopeId);
        return jdbc.queryForObject("SELECT max(id) FROM scheduled_tasks WHERE envelope_id = ? AND task_type = 'AUTO_TRANSFER'",
                Long.class, envelopeId);
    }

    private void runSchedulerUntilDone(Long taskId) throws InterruptedException {
        eventually("the automatic transfer", () -> {
            lifecycle.processScheduledTasks();
            return "COMPLETED".equals(jdbc.queryForObject(
                    "SELECT status FROM scheduled_tasks WHERE id = ?", String.class, taskId));
        });
    }
}
