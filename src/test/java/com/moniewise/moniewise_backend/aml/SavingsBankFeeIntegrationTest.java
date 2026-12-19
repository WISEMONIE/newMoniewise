package com.moniewise.moniewise_backend.aml;

import com.fasterxml.jackson.databind.JsonNode;
import com.moniewise.moniewise_backend.testsupport.FakeBank;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.test.web.servlet.MvcResult;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * Savings sent to a bank pay their own flat fee. The money kept "For fees" may only pay what savings does
 * not bring, which is stamp duty, and never move into the wallet for a fee that is already paid.
 * Skipped unless AML_IT=true; see scripts/run-aml-integration-tests.sh.
 */
@EnabledIfEnvironmentVariable(named = "AML_IT", matches = "true")
class SavingsBankFeeIntegrationTest extends TransferTestBase {

    @Test
    void theFeeComesOutOfTheSavingsAndNowhereElse() throws Exception {
        Way way = pot("15000");
        keptForFees("910");

        assertAccepted(send(way, "5000", newCode()));

        assertMoney("9900", left(way), "the savings pays ₦5,000 and its ₦100 fee");
        assertMoney("910", forFees(), "For fees is not touched");
        assertMoney("100000", balance(sender), "nothing lands in the wallet");
        assertEquals(1, arrived(way).size());
    }

    @Test
    void stampDutyIsStillPaidFromTheMoneyForFees() throws Exception {
        Way way = pot("20000");
        keptForFees("910");

        assertAccepted(send(way, "12000", newCode()));

        assertMoney("7900", left(way), "₦12,000 and the ₦100 fee");
        assertMoney("860", forFees(), "only the ₦50 stamp duty");
        assertMoney("100000", balance(sender), "nothing lands in the wallet");
    }

    /** An empty wallet must not stop a transfer that For fees can complete. */
    @Test
    void stampDutyDoesNotNeedMoneyInTheWallet() throws Exception {
        jdbc.update("UPDATE wallets SET balance = 0 WHERE user_id = ?", sender.getId());
        Way way = pot("20000");
        keptForFees("50");

        assertAccepted(send(way, "12000", newCode()));

        assertMoney("7900", left(way), "₦12,000 and the ₦100 fee");
        assertMoney("0", forFees(), "the ₦50 stamp duty");
        assertMoney("0", balance(sender), "the wallet stays as it was");
    }

    @Test
    void theWalletPaysStampDutyWhenNothingIsKeptForFees() throws Exception {
        Way way = pot("20000");

        assertAccepted(send(way, "12000", newCode()));

        assertMoney("7900", left(way), "₦12,000 and the ₦100 fee");
        assertMoney("99950", balance(sender), "the ₦50 stamp duty");
    }

    @Test
    void aRefusalPutsEveryPartBackWhereItWas() throws Exception {
        envelopeWithMoney("10000"); // a running budget, so For fees is in use
        keptForFees("910");
        Way way = pot("20000");
        BigDecimal wallet = balance(sender);
        bank.mode = FakeBank.Mode.REFUSE;

        assertTrue(send(way, "12000", newCode()).getResponse().getStatus() >= 400);

        assertMoney("20000", left(way), "the savings");
        assertMoney("910", forFees(), "For fees");
        assertMoney(wallet, balance(sender), "the wallet");
    }

    /** From the wallet, For fees pays the whole fee, as before. */
    @Test
    void sendingFromTheWalletStillUsesTheMoneyForFees() throws Exception {
        keptForFees("910");

        assertAccepted(send(ready(From.WALLET_TO_BANK), "5000", newCode()));

        assertMoney("95000", balance(sender), "only what was sent leaves the wallet");
        assertTrue(forFees().compareTo(new BigDecimal("910")) < 0, "the fee came from For fees");
    }

    /** What the app shows before sending is what is then taken, and from where. */
    @ParameterizedTest(name = "{0} kept for fees: duty from {1}")
    @CsvSource({"910, FEE_RESERVE", "50, FEE_RESERVE", "20, FEE_RESERVE_AND_WALLET", "0, WALLET"})
    void theQuoteSaysWhoPaysTheStampDuty(String kept, String from) throws Exception {
        Way way = pot("20000");
        keptForFees(kept);

        JsonNode quote = quote("12000");
        assertMoney("50", quote.path("stampDuty").decimalValue(), "stamp duty");
        assertEquals(from, quote.path("stampDutyFrom").asText());
        assertMoney("12100", quote.path("totalDebit").decimalValue(), "what leaves the savings");

        assertAccepted(send(way, "12000", newCode()));
        assertMoney("7900", left(way), "as quoted");
        BigDecimal fromFees = new BigDecimal(kept).min(new BigDecimal("50"));
        assertMoney(new BigDecimal(kept).subtract(fromFees), forFees(), "For fees");
        assertMoney(new BigDecimal("99950").add(fromFees), balance(sender), "the wallet pays the rest");
    }

    @Test
    void aSmallTransferHasNoStampDuty() throws Exception {
        JsonNode quote = quote("5000");
        assertMoney("0", quote.path("stampDuty").decimalValue(), "stamp duty");
        assertEquals("NONE", quote.path("stampDutyFrom").asText());
    }

    private JsonNode quote(String amount) throws Exception {
        MvcResult r = mvc.perform(get("/savings/quote-bank-transfer").param("amount", amount)
                .with(user(sender.getEmail()).roles("USER"))).andReturn();
        assertAccepted(r);
        return json(r);
    }

    private Way pot(String balance) {
        return new Way(From.SAVINGS_TO_BANK, maturedPot(balance).getId());
    }

    private BigDecimal left(Way way) {
        return jdbc.queryForObject("SELECT current_balance FROM savings_goals WHERE id = ?", BigDecimal.class, way.source());
    }

    private BigDecimal forFees() {
        return jdbc.queryForObject("SELECT balance FROM fee_reserves WHERE user_id = ?", BigDecimal.class, sender.getId());
    }

    private void keptForFees(String amount) {
        jdbc.update("INSERT INTO fee_reserves (user_id, balance, initial_amount, estimated_total_fees, shortfall,"
                + " created_at, updated_at) VALUES (?, ?, 0, 0, 0, now(), now())"
                + " ON CONFLICT (user_id) DO UPDATE SET balance = excluded.balance", sender.getId(), new BigDecimal(amount));
    }
}
