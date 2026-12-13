package com.moniewise.moniewise_backend.aml;

import com.moniewise.moniewise_backend.entity.TransactionLog;
import com.moniewise.moniewise_backend.entity.User;
import com.moniewise.moniewise_backend.enums.TransactionStatus;
import com.moniewise.moniewise_backend.enums.TransactionType;
import com.moniewise.moniewise_backend.service.AccountDeletionService;
import com.moniewise.moniewise_backend.service.SystemConfigService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.MvcResult;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Money that moves inside the app (savings, budgets, envelopes) moves once, however often it is asked
 * for. Every test goes through the app's own addresses and looks at what truly moved.
 * Skipped unless AML_IT=true; see scripts/run-aml-integration-tests.sh.
 */
@EnabledIfEnvironmentVariable(named = "AML_IT", matches = "true")
class MovesInsideTheAppIntegrationTest extends TransferTestBase {

    enum Move {
        NEW_SAVINGS, SAVINGS_TOP_UP, SAVINGS_TO_WALLET,
        NEW_BUDGET, BUDGET_FROM_TEMPLATE, BUDGET_TOP_UP, ENVELOPE_TO_ENVELOPE;

        /** False where the app has its own rule against a second one: one top-up a day, one pot per name. */
        boolean mayBeRepeatedOnPurpose() {
            return this != BUDGET_TOP_UP && this != NEW_SAVINGS;
        }

        boolean makesABudget() {
            return this == NEW_BUDGET || this == BUDGET_FROM_TEMPLATE;
        }

        /** A budget starts at 5,000. */
        String amount() {
            return makesABudget() ? "6000" : "2000";
        }

        String otherAmount() {
            return makesABudget() ? "5500" : "1500";
        }

        String times(int n) {
            return new BigDecimal(amount()).multiply(BigDecimal.valueOf(n)).toPlainString();
        }
    }

    /** A move that can start. {@code from} and {@code to} are ids; {@code before} is what was there already. */
    private record Place(Move move, Long from, Long to, BigDecimal before) {
    }

    @Autowired AccountDeletionService closing;

    @BeforeEach
    void theTermsAreAccepted() {
        jdbc.update("UPDATE users SET tnc_accepted = TRUE WHERE id = ?", sender.getId());
    }

    // ── Asking twice ────────────────────────────────────────────────────────

    @ParameterizedTest
    @EnumSource(Move.class)
    void askedForTwiceItHappensOnce(Move move) throws Exception {
        Place place = ready(move);
        String code = newCode();
        BigDecimal all = canSpend();
        assertAccepted(ask(place, move.amount(), code));

        MvcResult again = ask(place, move.amount(), code);

        assertMoney(move.amount(), moved(place), "moved once");
        assertMoney(all, canSpend(), "nothing appeared or went missing");
        assertEquals(409, again.getResponse().getStatus(), show(again));
        assertEquals("ALREADY_SENT", json(again).path("code").asText());
        assertEquals("SENT", json(again).path("transferStatus").asText(), show(again));
        assertTrue(json(again).path("message").asText().contains("already went through"), show(again));
    }

    @ParameterizedTest
    @EnumSource(Move.class)
    void manyTapsAtTheSameMomentMoveItOnce(Move move) throws Exception {
        Place place = ready(move);
        String code = newCode();
        assertEquals(1, acceptedOf(allAtOnce(place, code)));
        assertMoney(move.amount(), moved(place), "moved once");
    }

    @ParameterizedTest
    @EnumSource(Move.class)
    void manyTapsInAnOlderAppMoveItOnce(Move move) throws Exception {
        Place place = ready(move);
        assertEquals(1, acceptedOf(allAtOnce(place, null)));
        assertMoney(move.amount(), moved(place), "moved once");
    }

    @ParameterizedTest
    @EnumSource(Move.class)
    void doingItAgainOnPurposeStillWorks(Move move) throws Exception {
        if (!move.mayBeRepeatedOnPurpose()) {
            return;
        }
        Place place = ready(move);
        assertAccepted(ask(place, move.amount(), newCode()));
        assertAccepted(ask(place, move.amount(), newCode()));
        assertMoney(move.times(2), moved(place), "both moved");
    }

    // ── App versions from before the codes ──────────────────────────────────

    @ParameterizedTest
    @EnumSource(Move.class)
    void anOlderAppCannotRepeatItRightAway(Move move) throws Exception {
        Place place = ready(move);
        assertAccepted(ask(place, move.amount(), null));

        MvcResult again = ask(place, move.amount(), null);

        assertEquals(409, again.getResponse().getStatus(), show(again));
        assertTrue(json(again).path("message").asText().contains("a moment ago"), show(again));
        assertMoney(move.amount(), moved(place), "moved once");

        if (move.mayBeRepeatedOnPurpose()) {
            makeOlder(sender, "3 minutes");
            assertAccepted(ask(place, move.amount(), null));
            assertMoney(move.times(2), moved(place), "a little later it may go again");
        }
    }

    @ParameterizedTest
    @EnumSource(Move.class)
    void anOlderAppMayMoveAnotherAmountAtOnce(Move move) throws Exception {
        if (!move.mayBeRepeatedOnPurpose()) {
            return;
        }
        Place place = ready(move);
        assertAccepted(ask(place, move.amount(), null));
        assertAccepted(ask(place, move.otherAmount(), null));
        assertMoney(new BigDecimal(move.amount()).add(new BigDecimal(move.otherAmount())), moved(place), "two different moves");
    }

    // ── The code ────────────────────────────────────────────────────────────

    @ParameterizedTest
    @EnumSource(Move.class)
    void aRefusedMoveDoesNotUseUpTheCode(Move move) throws Exception {
        Place place = ready(move);
        String code = newCode();
        BigDecimal all = canSpend();

        MvcResult tooMuch = ask(place, "9000000", code);

        assertEquals(400, tooMuch.getResponse().getStatus(), show(tooMuch));
        assertMoney("0", moved(place), "nothing moved");
        assertMoney(all, canSpend(), "nothing is missing");
        assertEquals("NOT_FOUND", whatHappenedTo(code));
        assertAccepted(ask(place, move.amount(), code));
        assertMoney(move.amount(), moved(place), "the next try with the same code counts");
    }

    @ParameterizedTest
    @EnumSource(Move.class)
    void aUsedCodeCannotCarryAnotherMove(Move move) throws Exception {
        Place place = ready(move);
        String code = newCode();
        assertAccepted(ask(place, move.amount(), code));

        MvcResult other = ask(place, move.otherAmount(), code);

        assertEquals(400, other.getResponse().getStatus(), show(other));
        assertTrue(show(other).contains("not what you started with"), show(other));
        assertMoney(move.amount(), moved(place), "only the first one");
    }

    @Test
    void theCodeOfAMoveCannotSendMoneyOut() throws Exception {
        Place place = ready(Move.SAVINGS_TOP_UP);
        String code = newCode();
        assertAccepted(ask(place, "2000", code));

        MvcResult out = send(ready(From.WALLET_TO_BANK), "2000", code);

        assertEquals(400, out.getResponse().getStatus(), show(out));
        assertTrue(bank.paidTo(bankAccount).isEmpty());
    }

    // ── When the app got no answer ──────────────────────────────────────────

    @ParameterizedTest
    @EnumSource(Move.class)
    void theAppCanAskWhatHappened(Move move) throws Exception {
        Place place = ready(move);
        String code = newCode();
        assertEquals("NOT_FOUND", whatHappenedTo(code));

        assertAccepted(ask(place, move.amount(), code));

        assertEquals("SENT", whatHappenedTo(code));
        assertEquals("SENT", giveUpOn(code), "giving up on one that did arrive changes nothing");
        assertMoney(move.amount(), moved(place), "still moved once");
    }

    @ParameterizedTest
    @EnumSource(Move.class)
    void aMoveTheAppGaveUpOnNeverHappensWhenItArrivesLate(Move move) throws Exception {
        Place place = ready(move);
        String code = newCode();
        assertEquals("STOPPED", giveUpOn(code));

        MvcResult late = ask(place, move.amount(), code);

        assertEquals(409, late.getResponse().getStatus(), show(late));
        assertEquals("STOPPED", json(late).path("transferStatus").asText());
        assertMoney("0", moved(place), "nothing moved");
        assertAccepted(ask(place, move.amount(), newCode()));
        assertMoney(move.amount(), moved(place), "starting again works at once");
    }

    // ── What each move needs of its own ─────────────────────────────────────

    @Test
    void aSecondBudgetNeverCostsASecondFee() throws Exception {
        envelopeWithMoney("5000"); // the first budget is free
        config.set(SystemConfigService.BUDGET_CREATION_FEE, "200", "moves test");
        Place place = ready(Move.NEW_BUDGET);
        BigDecimal all = canSpend();
        String code = newCode();

        assertAccepted(ask(place, "6000", code));
        ask(place, "6000", code);

        assertMoney(all.subtract(new BigDecimal("200")), canSpend(), "one fee");
        eventually("the fee reaches us", () -> !bank.paidTo("7000000000").isEmpty());
        assertEquals(1, bank.paidTo("7000000000").size());
    }

    @Test
    void changingAnEnvelopeAfterALostAnswerMakesNoSecondBudget() throws Exception {
        String code = newCode();
        assertAccepted(ask("/budgets", budget("6000", "Food"), code));

        MvcResult edited = ask("/budgets", budget("6000", "Transport"), code);

        assertEquals("SENT", json(edited).path("transferStatus").asText(), show(edited));
        assertEquals(1, count("SELECT count(*) FROM budgets WHERE user_id = ?"));
    }

    @Test
    void savingsWithoutADepositAreMadeOnceToo() throws Exception {
        Place place = ready(Move.NEW_SAVINGS);
        String code = newCode();
        assertAccepted(ask(place, "0", code));

        MvcResult again = ask(place, "0", code);

        assertEquals("SENT", whatHappenedTo(code));
        assertEquals("SENT", json(again).path("transferStatus").asText(), show(again));
        assertEquals(1, count("SELECT count(*) FROM savings_goals WHERE user_id = ?"));
    }

    @Test
    void takingEverythingOutOfSavingsTwiceSaysItAlreadyWentThrough() throws Exception {
        Place place = ready(Move.SAVINGS_TO_WALLET);
        String code = newCode();
        assertAccepted(ask("/savings/" + place.from() + "/withdraw", "", code));

        MvcResult again = ask("/savings/" + place.from() + "/withdraw", "", code);

        assertEquals("SENT", json(again).path("transferStatus").asText(), show(again));
        assertMoney("10000", moved(place), "the whole pot, once");
    }

    @Test
    void closingTheAccountRightAfterAWithdrawalStillEmptiesTheSavings() throws Exception {
        Place place = ready(Move.SAVINGS_TO_WALLET);
        assertAccepted(ask(place, "2000", null));
        maturedPot("3000");

        closing.deleteAccount(sender.getEmail(), "test", "1234");

        assertMoney("13000", moved(place), "both pots are in the wallet");
    }

    @Test
    void twoPeopleMayUseTheSameCode() throws Exception {
        String code = newCode();
        Place place = ready(Move.SAVINGS_TOP_UP);
        assertAccepted(ask(place, "2000", code));
        User other = customer("Chi", new BigDecimal("50000"));

        MvcResult theirs = ask(other, "/savings", newPot("2000"), code);

        assertAccepted(theirs);
        assertMoney("48000", balance(other), "their own move");
    }

    // ── A refusal says why ──────────────────────────────────────────────────

    // The app takes "server error" for a lost answer and asks what happened, so a plain no must not
    // look like one: the person would never hear the reason.

    @Test
    void anEleventhBudgetIsRefusedWithTheReason() throws Exception {
        for (int i = 1; i <= 10; i++) {
            assertAccepted(ask("/budgets", budget("5000", "Food").replace("December", "Budget " + i), newCode()));
        }

        MvcResult r = ask("/budgets", budget("5000", "Food"), newCode());

        assertEquals(400, r.getResponse().getStatus(), show(r));
        assertTrue(json(r).path("error").asText().contains("maximum of 10"), show(r));
    }

    @Test
    void movingDuringAnAutomaticTransferIsRefusedWithTheReason() throws Exception {
        Place place = ready(Move.ENVELOPE_TO_ENVELOPE);
        logs.save(TransactionLog.builder().userId(sender.getId()).sourceEnvelopeId(place.from())
                .amount(new BigDecimal("-500")).transactionType(TransactionType.ENVELOPE_TO_EXTERNAL)
                .status(TransactionStatus.PROCESSING).reference("AUTO-EXT-1").createdAt(LocalDateTime.now()).build());

        MvcResult r = ask(place, "2000", newCode());

        assertEquals(400, r.getResponse().getStatus(), show(r));
        assertTrue(show(r).contains("400 Auto-transfer is already processing"), show(r));
        assertMoney("0", moved(place), "nothing moved");
    }

    @Test
    void movingToAnEnvelopeThatIsGoneIsRefused() throws Exception {
        Place place = ready(Move.ENVELOPE_TO_ENVELOPE);
        Place gone = new Place(place.move(), place.from(), 999_999_999L, BigDecimal.ZERO);

        MvcResult r = ask(gone, "2000", newCode());

        assertEquals(400, r.getResponse().getStatus(), show(r));
    }

    // ── Money never comes from nothing ──────────────────────────────────────

    /** Requests no app sends, but anybody can write by hand. Each would hold more than the 10,000 paid for it. */
    static List<String> budgetsThatHoldMoreThanWasPaid() {
        return List.of(
                handMade("Big", 49, "1000000") + "," + handMade("Rest", 51, null),
                handMade("Big", 49, "10000") + "," + handMade("Rest", 51, null),
                handMade("Big", 150, null) + "," + handMade("Rest", -50, null));
    }

    @ParameterizedTest
    @MethodSource("budgetsThatHoldMoreThanWasPaid")
    void aBudgetNeverHoldsMoreThanWasPaidForIt(String envelopes) throws Exception {
        BigDecimal all = canSpend();

        MvcResult r = ask("/budgets", "{\"name\":\"B\",\"totalAmount\":10000,\"startDate\":\"" + LocalDate.now()
                + "\",\"endDate\":\"" + LocalDate.now().plusDays(29) + "\",\"termsAccepted\":true,\"envelopes\":["
                + envelopes + "]}", newCode());

        assertMoney(all, canSpend(), "nothing appeared: " + show(r));
        assertEquals(0, count("SELECT count(*) FROM envelopes e JOIN budgets b ON b.id = e.budget_id"
                + " WHERE b.user_id = ? AND e.total_remaining_amount < 0"), "no envelope is below zero");
    }

    @Test
    void aTemplateCannotHoldMoreThanWasPaidEither() throws Exception {
        MvcResult template = ask("/budget-templates", "{\"name\":\"T\",\"envelopes\":["
                + handMade("Big", 150, null) + "," + handMade("Rest", -50, null) + "]}", null);
        Long id = json(template).path("id").asLong();

        MvcResult r = ask(new Place(Move.BUDGET_FROM_TEMPLATE, id, null, BigDecimal.ZERO), "10000", newCode());

        assertEquals(400, r.getResponse().getStatus(), show(r));
        assertEquals(0, count("SELECT count(*) FROM budgets WHERE user_id = ?"));
    }

    @Test
    void nobodyCanAddAnEnvelopeThatWasNeverPaidFor() throws Exception {
        Long budgetId = budgetOf(envelopeWithMoney("5000"));
        BigDecimal all = canSpend();

        MvcResult r = ask("/envelopes", "{\"name\":\"Extra\",\"budgetId\":" + budgetId
                + ",\"exactAmount\":500000,\"conditions\":{\"type\":\"emergency\"}}", null);

        assertNotEquals(2, r.getResponse().getStatus() / 100, show(r));
        assertMoney(all, canSpend(), "nothing appeared");
    }

    private static String handMade(String name, int share, String exact) {
        return "{\"name\":\"" + name + "\",\"percentage\":" + share
                + (exact == null ? "" : ",\"exactAmount\":" + exact)
                + ",\"conditions\":{\"type\":\"daily\",\"limit\":100,\"disbursementTime\":\"00:01\"}}";
    }

    // ── How each move is asked for, exactly as the app does it ───────────────

    private Place ready(Move move) throws Exception {
        Long from = null;
        Long to = null;
        switch (move) {
            case SAVINGS_TOP_UP -> to = json(ask("/savings", newPot("0"), null)).path("id").asLong();
            case SAVINGS_TO_WALLET -> from = maturedPot("10000").getId();
            case BUDGET_FROM_TEMPLATE -> from = json(ask("/budget-templates", "{\"name\":\"Monthly\",\"envelopes\":"
                    + "[{\"name\":\"Food\",\"percentage\":100,\"conditions\":{\"type\":\"emergency\"}}]}", null))
                    .path("id").asLong();
            case BUDGET_TOP_UP -> to = budgetOf(envelopeWithMoney("5000"));
            case ENVELOPE_TO_ENVELOPE -> {
                JsonIds ids = budgetWithTwoEnvelopes();
                from = ids.emergency();
                to = ids.daily();
            }
            default -> { }
        }
        return new Place(move, from, to, inside(move, to));
    }

    private MvcResult ask(Place p, String amount, String code) throws Exception {
        String justTheAmount = "{\"amount\":" + amount + "}";
        return switch (p.move()) {
            case NEW_SAVINGS -> ask("/savings", newPot(amount), code);
            case SAVINGS_TOP_UP -> ask("/savings/" + p.to() + "/fund", justTheAmount, code);
            case SAVINGS_TO_WALLET -> ask("/savings/" + p.from() + "/withdraw", justTheAmount, code);
            case NEW_BUDGET -> ask("/budgets", budget(amount, "Food"), code);
            case BUDGET_FROM_TEMPLATE -> ask("/budget-templates/" + p.from() + "/create-budget",
                    "{\"name\":\"December\",\"totalAmount\":" + amount + ",\"durationDays\":30,\"startDate\":\""
                            + LocalDate.now() + "\",\"endDate\":\"" + LocalDate.now().plusDays(29) + "\"}", code);
            case BUDGET_TOP_UP -> ask("/budgets/" + p.to() + "/topup", justTheAmount, code);
            case ENVELOPE_TO_ENVELOPE -> ask("/envelopes/" + p.from() + "/move", "{\"target_envelope_id\":" + p.to()
                    + ",\"amount\":\"" + amount + "\",\"withdrawalReason\":\"Car repair\"}", code);
        };
    }

    private static String newPot(String deposit) {
        return "{\"name\":\"Wedding\",\"targetAmount\":50000,\"maturityDate\":\"" + LocalDate.now().plusMonths(3)
                + "\",\"initialDeposit\":" + deposit + ",\"category\":\"WEDDING\",\"remindWeek\":true,"
                + "\"remindDayBefore\":true,\"remindMorning\":false,\"termsAccepted\":true}";
    }

    private static String budget(String amount, String envelope) {
        return "{\"name\":\"December\",\"totalAmount\":" + amount + ",\"startDate\":\"" + LocalDate.now()
                + "\",\"endDate\":\"" + LocalDate.now().plusDays(29) + "\",\"termsAccepted\":true,\"envelopes\":[{"
                + "\"name\":\"" + envelope + "\",\"percentage\":100,\"exactAmount\":" + amount
                + ",\"amount\":" + amount + ",\"conditions\":{\"type\":\"emergency\",\"limit\":" + amount + "}}]}";
    }

    private record JsonIds(Long emergency, Long daily) {
    }

    private JsonIds budgetWithTwoEnvelopes() throws Exception {
        assertAccepted(ask("/budgets", "{\"name\":\"Two\",\"totalAmount\":20000,\"startDate\":\"" + LocalDate.now()
                + "\",\"endDate\":\"" + LocalDate.now().plusDays(29) + "\",\"termsAccepted\":true,\"envelopes\":["
                + "{\"name\":\"Just in case\",\"percentage\":50,\"exactAmount\":10000,"
                + "\"conditions\":{\"type\":\"emergency\",\"limit\":10000}},"
                + "{\"name\":\"Food\",\"percentage\":50,\"exactAmount\":10000,\"conditions\":{\"type\":\"daily\","
                + "\"limit\":300,\"disbursementTime\":\"00:01\",\"gracePeriodMinutes\":30}}]}", null));
        return new JsonIds(envelopeCalled("Just in case"), envelopeCalled("Food"));
    }

    private Long envelopeCalled(String name) {
        return jdbc.queryForObject("SELECT max(e.id) FROM envelopes e JOIN budgets b ON b.id = e.budget_id"
                + " WHERE b.user_id = ? AND e.name = ?", Long.class, sender.getId(), name);
    }

    // ── What truly moved ────────────────────────────────────────────────────

    private BigDecimal moved(Place p) {
        return inside(p.move(), p.to()).subtract(p.before());
    }

    /** What is in the place this move brings money to. */
    private BigDecimal inside(Move move, Long to) {
        return switch (move) {
            case NEW_SAVINGS, SAVINGS_TOP_UP ->
                    sum("SELECT sum(current_balance) FROM savings_goals WHERE user_id = ?", sender.getId());
            case SAVINGS_TO_WALLET -> balance(sender);
            case ENVELOPE_TO_ENVELOPE -> sum("SELECT total_remaining_amount FROM envelopes WHERE id = ?", to);
            case NEW_BUDGET, BUDGET_FROM_TEMPLATE, BUDGET_TOP_UP ->
                    sum("SELECT sum(e.total_remaining_amount) FROM envelopes e JOIN budgets b ON b.id = e.budget_id"
                            + " WHERE b.user_id = ?", sender.getId());
        };
    }

    private BigDecimal sum(String sql, Long id) {
        BigDecimal found = jdbc.queryForObject(sql, BigDecimal.class, id);
        return found == null ? BigDecimal.ZERO : found;
    }

    private int count(String sql) {
        return jdbc.queryForObject(sql, Integer.class, sender.getId());
    }

    private String giveUpOn(String code) throws Exception {
        return json(ask("/transfers/" + code + "/close", "", null)).path("transferStatus").asText();
    }

    private List<MvcResult> allAtOnce(Place place, String code) throws Exception {
        int taps = 8;
        ExecutorService fingers = Executors.newFixedThreadPool(taps);
        try {
            CountDownLatch now = new CountDownLatch(1);
            List<Future<MvcResult>> answers = new ArrayList<>();
            for (int i = 0; i < taps; i++) {
                answers.add(fingers.submit(() -> {
                    now.await();
                    return ask(place, place.move().amount(), code);
                }));
            }
            now.countDown();
            List<MvcResult> results = new ArrayList<>();
            for (Future<MvcResult> answer : answers) {
                results.add(answer.get());
            }
            return results;
        } finally {
            fingers.shutdownNow();
        }
    }

    /** How many were accepted. All the others must have been told it was already asked for. */
    private static int acceptedOf(List<MvcResult> results) throws Exception {
        int accepted = 0;
        for (MvcResult r : results) {
            if (r.getResponse().getStatus() / 100 == 2) {
                accepted++;
            } else {
                assertEquals(409, r.getResponse().getStatus(), show(r));
            }
        }
        return accepted;
    }
}
