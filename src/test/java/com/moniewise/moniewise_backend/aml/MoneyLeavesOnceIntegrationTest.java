package com.moniewise.moniewise_backend.aml;

import com.fasterxml.jackson.databind.JsonNode;
import com.moniewise.moniewise_backend.entity.PayeelordDataPlan;
import com.moniewise.moniewise_backend.entity.TierProfile;
import com.moniewise.moniewise_backend.entity.User;
import com.moniewise.moniewise_backend.psp.payeelord.PayeelordGateway;
import com.moniewise.moniewise_backend.repository.PayeelordDataPlanRepository;
import com.moniewise.moniewise_backend.repository.TierProfileRepository;
import com.moniewise.moniewise_backend.service.TierService;
import com.moniewise.moniewise_backend.testsupport.FakeBank;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.MvcResult;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options;

/**
 * One transfer, one payment, however often it is asked for. The bank is a pretend one that keeps its
 * own books, so these tests count what truly left.
 * Skipped unless AML_IT=true; see scripts/run-aml-integration-tests.sh.
 */
@EnabledIfEnvironmentVariable(named = "AML_IT", matches = "true")
class MoneyLeavesOnceIntegrationTest extends TransferTestBase {

    // ── Asking twice ────────────────────────────────────────────────────────

    @ParameterizedTest
    @EnumSource(From.class)
    void theSameTransferAskedForTwiceIsPaidOnce(From from) throws Exception {
        Way way = ready(from);
        String code = newCode();
        assertAccepted(send(way, "2000", code));
        BigDecimal after = canSpend();

        MvcResult again = send(way, "2000", code);

        assertEquals(1, arrived(way).size());
        assertMoney(after, canSpend(), "the second one costs nothing");
        assertEquals(409, again.getResponse().getStatus(), show(again));
        assertEquals("ALREADY_SENT", json(again).path("code").asText());
        assertTrue(List.of("SENT", "PROCESSING").contains(json(again).path("transferStatus").asText()), show(again));
        assertTrue(json(again).path("message").asText().contains("check your history"), show(again));
    }

    @ParameterizedTest
    @EnumSource(From.class)
    void manyTapsAtTheSameMomentPayOnce(From from) throws Exception {
        Way way = ready(from);
        String code = newCode();
        assertEquals(1, acceptedOf(allAtOnce(way, code)));
        assertEquals(1, arrived(way).size());
    }

    @ParameterizedTest
    @EnumSource(From.class)
    void manyTapsInAnOlderAppPayOnce(From from) throws Exception {
        Way way = ready(from);
        assertEquals(1, acceptedOf(allAtOnce(way, null)));
        assertEquals(1, arrived(way).size());
    }

    private List<MvcResult> allAtOnce(Way way, String code) throws Exception {
        int taps = 8;
        ExecutorService fingers = Executors.newFixedThreadPool(taps);
        try {
            CountDownLatch now = new CountDownLatch(1);
            List<Future<MvcResult>> answers = new ArrayList<>();
            for (int i = 0; i < taps; i++) {
                answers.add(fingers.submit(() -> {
                    now.await();
                    return send(way, "2000", code);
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

    /** How many were accepted. All others must have been told that it was already sent. */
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

    @ParameterizedTest
    @EnumSource(From.class)
    void sendingTheSameAmountAgainOnPurposeStillWorks(From from) throws Exception {
        Way way = ready(from);
        assertAccepted(send(way, "2000", newCode()));
        assertAccepted(send(way, "2000", newCode()));
        assertEquals(2, arrived(way).size());
    }

    // ── App versions from before the codes ──────────────────────────────────

    @ParameterizedTest
    @EnumSource(From.class)
    void anOlderAppCannotRepeatATransferRightAway(From from) throws Exception {
        Way way = ready(from);
        assertAccepted(send(way, "2000", null));

        MvcResult again = send(way, "2000", null);
        assertEquals(409, again.getResponse().getStatus(), show(again));
        assertTrue(json(again).path("message").asText().contains("wait 2 minutes"), show(again));
        assertEquals(1, arrived(way).size());

        assertAccepted(send(way, "1500", null)); // another amount is another transfer
        makeOlder(sender, "3 minutes");
        assertAccepted(send(way, "2000", null)); // and so is the same one a little later
        assertEquals(3, arrived(way).size());
    }

    @Test
    void anOlderAppMayTryAgainAtOnceAfterARefusal() throws Exception {
        Way way = ready(From.WALLET_TO_BANK);
        bank.mode = FakeBank.Mode.REFUSE;
        assertNotEquals(2, send(way, "2000", null).getResponse().getStatus() / 100);
        bank.mode = FakeBank.Mode.ACCEPT;
        assertAccepted(send(way, "2000", null));
        assertEquals(1, arrived(way).size());
    }

    // ── The code itself ─────────────────────────────────────────────────────

    @ParameterizedTest
    @EnumSource(From.class)
    void aWrongPinDoesNotUseUpTheCode(From from) throws Exception {
        Way way = ready(from);
        String code = newCode();
        BigDecimal before = canSpend();
        assertEquals(4, send(way, "2000", code, "9999").getResponse().getStatus() / 100);
        assertMoney(before, canSpend(), "nothing left");
        assertEquals("NOT_FOUND", whatHappenedTo(code));

        assertAccepted(send(way, "2000", code));
        assertEquals(1, arrived(way).size());
    }

    @ParameterizedTest
    @EnumSource(From.class)
    void aUsedCodeCannotCarryAnotherTransfer(From from) throws Exception {
        Way way = ready(from);
        String code = newCode();
        assertAccepted(send(way, "2000", code));
        MvcResult other = send(way, "3000", code);
        assertEquals(400, other.getResponse().getStatus(), show(other));
        assertEquals(1, arrived(way).size());
    }

    @Test
    void aCodeThatIsNotACodeIsRefused() throws Exception {
        Way way = ready(From.WALLET_TO_BANK);
        MvcResult r = send(way, "2000", "x");
        assertEquals(400, r.getResponse().getStatus(), show(r));
        assertTrue(arrived(way).isEmpty());
    }

    /** A browser first asks whether it may send this header. Without a yes nobody can send money in the web app. */
    @Test
    void theWebAppMaySendTheCode() throws Exception {
        for (String path : List.of("/wallets/withdraw", "/wallets/transfer/p2p", "/envelopes/1/transfer-external",
                "/envelopes/transfer/p2p", "/savings/1/transfer/bank", "/savings/1/transfer/p2p",
                "/vas/airtime/purchase", "/vas/data/purchase", "/transfers/some-code/close",
                "/savings", "/savings/1/fund", "/savings/1/withdraw", "/budgets", "/budgets/1/topup",
                "/budget-templates/1/create-budget", "/envelopes/1/move")) {
            MvcResult r = mvc.perform(options(path).header("Origin", "https://web.wisemonie.app")
                    .header("Access-Control-Request-Method", "POST")
                    .header("Access-Control-Request-Headers", "authorization, content-type, x-transfer-code")).andReturn();
            assertEquals(200, r.getResponse().getStatus(), path);
            assertTrue(String.valueOf(r.getResponse().getHeader("Access-Control-Allow-Headers"))
                    .toLowerCase().contains("x-transfer-code"), path);
        }
    }

    @Test
    void twoPeopleMayHaveTheSameCode() throws Exception {
        String code = newCode();
        assertAccepted(send(ready(From.WALLET_TO_BANK), "2000", code));
        User first = sender;
        sender = customer("Chidi", new BigDecimal("50000"));
        assertEquals("NOT_FOUND", whatHappenedTo(code), "nobody sees somebody else's transfer");
        assertAccepted(send(ready(From.WALLET_TO_BANK), "2000", code));
        assertNotEquals(first.getId(), sender.getId());
        assertEquals(2, bank.paidTo(bankAccount).size());
    }

    // ── "What happened to my transfer?" ─────────────────────────────────────

    @ParameterizedTest
    @EnumSource(From.class)
    void theAppCanAskWhatHappened(From from) throws Exception {
        Way way = ready(from);
        String code = newCode();
        assertEquals("NOT_FOUND", whatHappenedTo(code));
        MvcResult r = send(way, "2000", code);
        assertEquals(200, r.getResponse().getStatus(), "the bank said yes: " + show(r));
        assertEquals(from.toFriend() ? "SENT" : "PROCESSING", whatHappenedTo(code));

        makeOlder(sender, "5 minutes");
        followUps.recoverStuckTransfers();
        assertEquals("SENT", whatHappenedTo(code));
    }

    @ParameterizedTest
    @EnumSource(From.class)
    void aRefusedTransferSaysSo(From from) throws Exception {
        Way way = ready(from);
        BigDecimal before = canSpend();
        String code = newCode();
        bank.mode = FakeBank.Mode.REFUSE;
        MvcResult refused = send(way, "2000", code);
        assertNotEquals(2, refused.getResponse().getStatus() / 100, show(refused));
        assertEquals("FAILED", whatHappenedTo(code));
        assertMoney(before, canSpend(), "everything is back");

        bank.mode = FakeBank.Mode.ACCEPT;
        MvcResult again = send(way, "2000", code);
        assertEquals(409, again.getResponse().getStatus(), "a finished code is never used again: " + show(again));
        assertTrue(arrived(way).isEmpty());
    }

    @ParameterizedTest
    @EnumSource(From.class)
    void aTransferTheAppGaveUpOnIsNeverSentWhenItArrivesLate(From from) throws Exception {
        Way way = ready(from);
        BigDecimal before = canSpend();
        String code = newCode();
        assertEquals("STOPPED", json(ask("/transfers/" + code + "/close", "", null)).path("transferStatus").asText());

        MvcResult late = send(way, "2000", code);

        assertEquals(409, late.getResponse().getStatus(), show(late));
        assertEquals("STOPPED", json(late).path("transferStatus").asText());
        assertTrue(bank.sendRequests.isEmpty());
        assertMoney(before, canSpend(), "nothing left");
    }

    @Test
    void givingUpOnATransferThatDidArriveChangesNothing() throws Exception {
        Way way = ready(From.WALLET_TO_BANK);
        String code = newCode();
        assertAccepted(send(way, "2000", code));
        JsonNode closed = json(ask("/transfers/" + code + "/close", "", null));
        assertEquals("PROCESSING", closed.path("transferStatus").asText());
        assertTrue(closed.path("reference").asText().startsWith("WD-"), closed.toString());
        assertEquals("PROCESSING", whatHappenedTo(code));
    }

    // ── Airtime and data ────────────────────────────────────────────────────

    private static final String AIRTIME =
            "{\"network\":\"MTN\",\"mobileNumber\":\"08012345678\",\"amount\":500,\"transactionPin\":\"1234\"}";

    @Test
    void theSameAirtimeIsBoughtOnce() throws Exception {
        String code = newCode();
        assertAccepted(ask("/vas/airtime/purchase", AIRTIME, code));
        BigDecimal after = canSpend();
        MvcResult again = ask("/vas/airtime/purchase", AIRTIME, code);
        assertEquals(409, again.getResponse().getStatus(), show(again));
        assertMoney(after, canSpend(), "paid once");
        eventually("the purchase", () -> !mockingDetails(airtimeSeller).getInvocations().stream()
                .filter(i -> i.getMethod().getName().equals("purchaseAirtime")).toList().isEmpty());
        verify(airtimeSeller, times(1)).purchaseAirtime(anyString(), anyString(), any());
        assertEquals("PROCESSING", whatHappenedTo(code));
    }

    @Test
    void anOlderAppCannotBuyTheSameAirtimeTwiceInARow() throws Exception {
        assertAccepted(ask("/vas/airtime/purchase", AIRTIME, null));
        assertEquals(409, ask("/vas/airtime/purchase", AIRTIME, null).getResponse().getStatus());
    }

    @Autowired private PayeelordDataPlanRepository plans;

    @Test
    void theSameDataIsBoughtOnce() throws Exception {
        PayeelordDataPlan plan = new PayeelordDataPlan();
        plan.setNetworkId("1");
        plan.setDataId("T" + System.nanoTime() % 1_000_000_000L);
        plan.setNetworkName("MTN");
        plan.setPlanType("SME");
        plan.setPlanName("1GB monthly");
        plan.setCostPrice(new BigDecimal("300"));
        plans.saveAndFlush(plan);
        String body = "{\"dataId\":\"" + plan.getDataId() + "\",\"mobileNumber\":\"08012345678\",\"transactionPin\":\"1234\"}";
        String code = newCode();

        assertAccepted(ask("/vas/data/purchase", body, code));
        BigDecimal after = canSpend();
        MvcResult again = ask("/vas/data/purchase", body, code);

        assertEquals(409, again.getResponse().getStatus(), show(again));
        assertMoney(after, canSpend(), "paid once");
    }

    @Test
    void airtimeThatCannotBeDeliveredComesBackEvenWhenItsBudgetWasDeleted() throws Exception {
        Long envelope = envelopeWithMoney("10000");
        BigDecimal before = canSpend();
        CountDownLatch budgetGone = new CountDownLatch(1);
        when(airtimeSeller.purchaseAirtime(anyString(), anyString(), any())).thenAnswer(call -> {
            budgetGone.await();
            return JSON.readValue("{\"status\":\"failed\",\"message\":\"Network is down\"}",
                    com.moniewise.moniewise_backend.psp.payeelord.dto.PayeelordAirtimePurchaseResponse.class);
        });
        assertAccepted(ask("/vas/airtime/purchase",
                AIRTIME.replace("}", ",\"envelopeId\":" + envelope + "}"), newCode()));
        budgetService.deleteBudget(budgetOf(envelope), sender.getEmail());
        budgetGone.countDown();
        eventually("the refund", () -> before.compareTo(canSpend()) == 0);
        assertMoney(before, balance(sender), "all of it is in the wallet, where the customer can reach it");
    }

    @Test
    void aLostAnswerFromTheAirtimeSellerIsNeverRefundedBlindly() throws Exception {
        when(airtimeSeller.purchaseAirtime(anyString(), anyString(), any()))
                .thenThrow(new PayeelordGateway.PayeelordAmbiguousResponseException("timeout"));
        String code = newCode();
        BigDecimal before = canSpend();
        assertAccepted(ask("/vas/airtime/purchase", AIRTIME, code));
        eventually("the answer", () -> jdbc.queryForObject("SELECT count(*) FROM transaction_logs WHERE user_id = ?"
                + " AND description LIKE '%Pending reconciliation'", Integer.class, sender.getId()) == 1);
        assertTrue(canSpend().compareTo(before) < 0);
        assertEquals("PROCESSING", whatHappenedTo(code));
    }

    // ── The older withdrawal address ────────────────────────────────────────

    @Autowired private TierService tiers;
    @Autowired private TierProfileRepository tierProfiles;

    @Test
    void theOlderWithdrawalAddressFollowsTheSameRules() throws Exception {
        if (tierProfiles.findByTierCode("ONCE").isEmpty()) {
            TierProfile t = new TierProfile();
            t.setTierCode("ONCE");
            t.setDailyLimit(new BigDecimal("1000000"));
            t.setMonthlyLimit(new BigDecimal("1000000"));
            t.setMaxTransactionAmount(new BigDecimal("1000000"));
            tierProfiles.saveAndFlush(t);
        }
        tiers.assignTier(sender.getId(), "ONCE");
        jdbc.update("INSERT INTO kyc_profiles (user_id, bvn, bvn_verified, kyc_status, risk_level, created_at)"
                + " VALUES (?, ?, true, 'VERIFIED', 'LOW', now())", sender.getId(), "22" + sender.getPhone().substring(2));
        String body = "{\"amount\":2000,\"transactionPin\":\"1234\",\"bankCode\":\"058\",\"bankName\":\"GTBank\","
                + "\"accountNumber\":\"" + bankAccount + "\",\"accountName\":\"ADA OKAFOR\"}";
        String code = newCode();

        assertAccepted(ask("/transactions/withdraw", body, code));
        assertEquals(1, bank.paidTo(bankAccount).size());
        assertEquals("COMPLETED", requestStatus());
        assertEquals(409, ask("/transactions/withdraw", body, code).getResponse().getStatus());
        assertEquals(1, bank.paidTo(bankAccount).size());

        bank.mode = FakeBank.Mode.REFUSE;
        BigDecimal before = canSpend();
        assertNotEquals(2, ask("/transactions/withdraw", body, newCode()).getResponse().getStatus() / 100);
        assertEquals("FAILED", requestStatus());
        assertMoney(before, canSpend(), "refused, so everything is back");
    }

    private String requestStatus() {
        return jdbc.queryForObject("SELECT status FROM transaction_requests WHERE user_id = ? ORDER BY id DESC LIMIT 1",
                String.class, sender.getId());
    }
}
