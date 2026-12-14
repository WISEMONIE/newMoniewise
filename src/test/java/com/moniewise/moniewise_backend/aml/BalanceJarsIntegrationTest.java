package com.moniewise.moniewise_backend.aml;

import com.fasterxml.jackson.databind.JsonNode;
import com.moniewise.moniewise_backend.dto.request.BudgetRequest;
import com.moniewise.moniewise_backend.dto.request.EnvelopeRequest;
import com.moniewise.moniewise_backend.entity.User;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * The four jars on the home card, and setting money aside for the next transaction fee.
 * Skipped unless AML_IT=true; see scripts/run-aml-integration-tests.sh.
 */
@EnabledIfEnvironmentVariable(named = "AML_IT", matches = "true")
class BalanceJarsIntegrationTest extends TransferTestBase {

    /** Sending 10,000: the bank's 26.88 and our 2.25. */
    private static final String FEE = "29.13";

    // ── The jars ────────────────────────────────────────────────────────────

    @Test
    void theJarsAreThePartsOfTheTotal() throws Exception {
        envelopeWithMoney("10000");
        scheduledBudget("6000");
        pot("2500", "ACTIVE");
        JsonNode w = wallet();
        assertJar("16000", w, "budgets");
        assertJar("2500", w, "savings");
        assertMoney(feeMoney(), jar(w, "fees"), "fees");
        assertTrue(feeMoney().signum() > 0);
        assertMoney(balance(sender), jar(w, "available"), "available");
        assertMoney(balance(sender), w.get("balance").decimalValue(), "older apps read this one");
        assertAddsUp("102500", w);
    }

    /** The bug: money left the total on the day a goal unlocked, before anyone took it out. */
    @ParameterizedTest(name = "{0} goal with {1} in it counts {2}")
    @CsvSource({"ACTIVE,5000,5000", "MATURED,5000,5000", "WITHDRAWN,0,0", "CANCELLED,0,0", "CANCELLED,5000,0"})
    void savingsCountUntilTheMoneyIsTakenOut(String status, String balance, String counted) throws Exception {
        pot(balance, status);
        assertJar(counted, wallet(), "savings");
        assertAddsUp(new BigDecimal("100000").add(new BigDecimal(counted)).toPlainString(), wallet());
    }

    @Test
    void theTotalStaysTheSameFromUnlockDayUntilTheLastNairaIsOut() throws Exception {
        Long goal = pot("5000", "ACTIVE");
        assertAddsUp("105000", wallet());
        jdbc.update("UPDATE savings_goals SET maturity_date = ? WHERE id = ?", LocalDate.now().minusDays(1), goal);
        lifecycle(goal);
        assertEquals("MATURED", jdbc.queryForObject("SELECT status FROM savings_goals WHERE id = ?", String.class, goal));
        assertJar("5000", wallet(), "savings");
        assertAddsUp("105000", wallet());

        assertAccepted(ask("/savings/" + goal + "/withdraw", "{\"amount\":2000,\"transactionPin\":\"1234\"}", newCode()));
        assertJar("3000", wallet(), "savings");
        assertJar("102000", wallet(), "available");
        assertAddsUp("105000", wallet());

        assertAccepted(ask("/savings/" + goal + "/withdraw", "{\"amount\":3000,\"transactionPin\":\"1234\"}", newCode()));
        assertJar("0", wallet(), "savings");
        assertAddsUp("105000", wallet());
    }

    @Test
    void somebodyElsesMoneyIsNeverInTheJars() throws Exception {
        envelopeWithMoney("10000");
        pot("5000", "MATURED");
        JsonNode w = json(mvc.perform(get("/wallets").with(user(recipient.getEmail()).roles("USER"))).andReturn());
        assertAddsUp("0", w);
        assertFalse(w.has("nextTransferFee"));
    }

    // ── Is the next fee covered? ────────────────────────────────────────────

    @ParameterizedTest(name = "fees {0}, available {1}: {2}, then {3} and {4}")
    @CsvSource({
            "29.13,       0, COVERED, 29.13, 0",
            "780,       500, COVERED, 780,   500",
            "29.12,    0.01, TOP_UP,  29.13, 0",
            "0,       29.13, TOP_UP,  29.13, 0",
            "10,       6240, TOP_UP,  29.13, 6220.87",
            "10,      19.12, LOW,     10,    19.12",
            "0,           0, LOW,     0,     0"})
    void onlyWhatIsMissingMovesAndOnlyWhenItIsEnough(String fees, String available, String status,
                                                     String feesAfter, String availableAfter) throws Exception {
        envelopeWithMoney("10000");
        set(fees, available);
        JsonNode before = wallet();
        assertEquals(status, before.at("/nextTransferFee/status").asText(), before.toString());
        assertMoney(FEE, before.at("/nextTransferFee/amount").decimalValue(), "the fee for sending 10,000");

        JsonNode answer = topUp(sender);
        assertMoney(new BigDecimal(feesAfter).subtract(new BigDecimal(fees)), answer.get("moved").decimalValue(), "moved");
        JsonNode after = answer.get("wallet");
        assertJar(feesAfter, after, "fees");
        assertJar(availableAfter, after, "available");
        assertMoney(before.get("totalHoldings").decimalValue(), after.get("totalHoldings").decimalValue(), "the total");
        assertEquals("TOP_UP".equals(status) ? "COVERED" : status, after.at("/nextTransferFee/status").asText());

        assertMoney("0", topUp(sender).get("moved").decimalValue(), "asking again moves nothing");
    }

    @Test
    void itIsShownInActivityButNotCountedAsSpendingOrIncome() throws Exception {
        envelopeWithMoney("10000");
        JsonNode month = read("/transactions/month-totals");
        set("10", "6240");
        topUp(sender);
        JsonNode newest = read("/transactions?page=0&size=5").at("/content/0");
        assertEquals("Set aside for transaction fees", newest.get("title").asText(), newest.toString());
        assertMoney("19.13", newest.get("amount").decimalValue().abs(), "the amount moved");
        assertEquals(month, read("/transactions/month-totals"));
        assertEquals("Set aside for transaction fees",
                read("/transactions/" + newest.get("id").asText()).get("title").asText());
    }

    /** What it is for: the transfer goes through on the money set aside, and the wallet is left alone. */
    @Test
    void theNextTransferIsPaidFromWhatWasSetAside() throws Exception {
        Long envelope = envelopeWithMoney("10000");
        set("0", "100");
        topUp(sender);
        assertMoney("70.87", balance(sender), "available after setting 29.13 aside");
        assertAccepted(send(new Way(From.ENVELOPE_TO_BANK, envelope), "10000", newCode()));
        assertMoney("70.87", balance(sender), "the transfer did not touch it");
        assertMoney("0", feeMoney(), "the fee money paid");
        assertEquals(1, bank.paidTo(bankAccount).size());
        assertFalse(wallet().has("nextTransferFee"), "nothing is left to send");
    }

    @Test
    void whenTheBudgetEndsAllOfItComesBack() throws Exception {
        Long envelope = envelopeWithMoney("10000");
        // Less planned than is in the jar, as when a one-day budget was topped up for a bigger fee.
        jdbc.update("UPDATE fee_reserve_estimates SET estimated_total = 13 WHERE budget_id = ?", budgetOf(envelope));
        set("0", "100");
        topUp(sender);
        budgetService.deleteBudget(budgetOf(envelope), sender.getEmail());
        assertMoney("0", feeMoney(), "nothing is stuck in the jar");
        assertJar("10100", wallet(), "available");
        assertAddsUp("10100", wallet());
    }

    @Test
    void whenOneOfTwoBudgetsEndsTheOtherCanStillPayItsNextFee() throws Exception {
        Long first = envelopeWithMoney("10000");
        Long second = envelopeWithMoney("10000");
        budgetService.deleteBudget(budgetOf(first), sender.getEmail());
        assertAddsUp("100000", wallet());
        topUp(sender);
        assertTrue(feeMoney().compareTo(new BigDecimal(FEE)) >= 0, "fee money " + feeMoney());
        assertEquals("COVERED", wallet().at("/nextTransferFee/status").asText());
        budgetService.deleteBudget(budgetOf(second), sender.getEmail());
        assertMoney("0", feeMoney(), "after the last budget");
        assertAddsUp("100000", wallet());
    }

    @Test
    void nothingMovesWhenThereIsNothingToSend() throws Exception {
        assertFalse(wallet().has("nextTransferFee"), "no budget");
        scheduledBudget("6000");
        set("0", "5000");
        assertFalse(wallet().has("nextTransferFee"), "the budget has not started");
        assertMoney("0", topUp(sender).get("moved").decimalValue(), "moved");
        assertMoney("5000", balance(sender), "available");
    }

    @Test
    void lockedMoneyIsPricedForItsNextRelease() throws Exception {
        Long envelope = envelopeWithMoney("60000");
        jdbc.update("UPDATE envelopes SET remaining_amount = 0, next_disbursement_at = now() + interval '1 day',"
                + " conditions = '{\"type\":\"dynamic\",\"limit\":2000}' WHERE id = ?", envelope);
        assertMoney("13.00", wallet().at("/nextTransferFee/amount").decimalValue(), "2,000 a day, not 60,000");
    }

    @Test
    void aFrozenWalletIsNotTouched() throws Exception {
        envelopeWithMoney("10000");
        set("0", "500");
        jdbc.update("UPDATE wallets SET status = 'FROZEN' WHERE user_id = ?", sender.getId());
        assertMoney("0", topUp(sender).get("moved").decimalValue(), "moved");
        assertEquals("COVERED", wallet().at("/nextTransferFee/status").asText());
    }

    @Test
    void itNeedsASignInAndOnlyTouchesYourOwnMoney() throws Exception {
        envelopeWithMoney("10000");
        set("0", "500");
        int status = mvc.perform(post("/wallets/fee-reserve/top-up")).andReturn().getResponse().getStatus();
        assertTrue(status == 401 || status == 403, "" + status);
        assertMoney("0", topUp(recipient).get("moved").decimalValue(), "moved");
        assertMoney("500", balance(sender), "available");
    }

    /** Money never appears or disappears, even for a moment, while it moves between the jars. */
    @RepeatedTest(3)
    void askingManyTimesAtOnceMovesItOnce() throws Exception {
        envelopeWithMoney("10000");
        set("0", "500");
        ExecutorService pool = Executors.newFixedThreadPool(8);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<BigDecimal>> moves = new ArrayList<>();
        List<Future<BigDecimal>> totals = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            moves.add(pool.submit(() -> {
                go.await();
                return topUp(sender).get("moved").decimalValue();
            }));
            totals.add(pool.submit(() -> {
                go.await();
                return wallet().get("totalHoldings").decimalValue();
            }));
        }
        go.countDown();
        BigDecimal moved = BigDecimal.ZERO;
        for (Future<BigDecimal> m : moves) moved = moved.add(m.get());
        for (Future<BigDecimal> t : totals) assertMoney("10500", t.get(), "the total while money moved");
        pool.shutdown();
        assertMoney(FEE, moved, "moved by all eight together");
        assertMoney("470.87", balance(sender), "available");
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM transaction_logs WHERE user_id = ?"
                + " AND transaction_type = 'transfer_fee_set_aside'", Integer.class, sender.getId()));
    }

    // ── Helpers ─────────────────────────────────────────────────────────────

    private JsonNode wallet() throws Exception {
        return read("/wallets");
    }

    private JsonNode read(String path) throws Exception {
        var r = mvc.perform(get(path).with(user(sender.getEmail()).roles("USER"))).andReturn();
        assertEquals(200, r.getResponse().getStatus(), path + " " + show(r));
        return json(r);
    }

    private JsonNode topUp(User who) throws Exception {
        var r = ask(who, "/wallets/fee-reserve/top-up", "{}", null);
        assertAccepted(r);
        return json(r);
    }

    private static BigDecimal jar(JsonNode wallet, String name) {
        return wallet.at("/holdings/" + name).decimalValue();
    }

    private static void assertJar(String expected, JsonNode wallet, String name) {
        assertMoney(expected, jar(wallet, name), name);
    }

    private static void assertAddsUp(String total, JsonNode w) {
        assertMoney(total, w.get("totalHoldings").decimalValue(), "the total");
        assertMoney(total, jar(w, "budgets").add(jar(w, "savings")).add(jar(w, "available")).add(jar(w, "fees")),
                "the jars together");
    }

    private BigDecimal feeMoney() {
        return jdbc.queryForObject("SELECT COALESCE((SELECT balance FROM fee_reserves WHERE user_id = ?), 0)",
                BigDecimal.class, sender.getId());
    }

    private void set(String fees, String available) {
        jdbc.update("UPDATE fee_reserves SET balance = ? WHERE user_id = ?", new BigDecimal(fees), sender.getId());
        jdbc.update("UPDATE wallets SET balance = ? WHERE user_id = ?", new BigDecimal(available), sender.getId());
    }

    @org.springframework.beans.factory.annotation.Autowired
    private com.moniewise.moniewise_backend.config.SavingsLifeCycleManager savingsDays;

    private void lifecycle(Long goal) {
        savingsDays.matureGoal(goal);
    }

    private Long pot(String balance, String status) {
        var g = maturedPot(balance);
        jdbc.update("UPDATE savings_goals SET status = ? WHERE id = ?", status, g.getId());
        return g.getId();
    }

    private void scheduledBudget(String total) {
        EnvelopeRequest rent = new EnvelopeRequest();
        rent.setName("Rent");
        rent.setPercentage(new BigDecimal("100"));
        rent.setConditions(new HashMap<>(Map.of("category", "Rent", "type", "emergency")));
        BudgetRequest r = new BudgetRequest();
        r.setName("Next month");
        r.setTotalAmount(new BigDecimal(total));
        r.setStartDate(LocalDate.now().plusDays(5));
        r.setEndDate(LocalDate.now().plusDays(34));
        r.setEnvelopes(List.of(rent));
        r.setTermsAccepted(true);
        budgetService.createBudget(r, sender.getEmail());
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM budgets WHERE user_id = ? AND status = 'SCHEDULED'",
                Integer.class, sender.getId()));
    }
}
