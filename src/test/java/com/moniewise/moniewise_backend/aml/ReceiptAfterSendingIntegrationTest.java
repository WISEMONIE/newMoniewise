package com.moniewise.moniewise_backend.aml;

import com.moniewise.moniewise_backend.testsupport.FakeBank;
import com.moniewise.moniewise_backend.entity.User;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.test.web.servlet.MvcResult;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/** The receipt shared on the spot, right after sending, is the one in the history. */
@EnabledIfEnvironmentVariable(named = "AML_IT", matches = "true")
class ReceiptAfterSendingIntegrationTest extends TransferTestBase {

    @ParameterizedTest
    @EnumSource(From.class)
    void itIsTheSameReceiptAsInTheHistory(From from) throws Exception {
        String code = newCode();
        assertAccepted(send(ready(from), "5000", code));

        MvcResult now = receipt(sender, code, "pdf");
        assertEquals(200, now.getResponse().getStatus(), show(now));
        assertEquals("application/pdf", now.getResponse().getContentType());
        String text = text(now);
        assertTrue(text.contains("5,000.00"), text);
        // A bank has only accepted it so far. Between two wallets it is finished.
        assertTrue(text.contains(from.toFriend() ? "Successful" : "Pending"), text);
        assertTrue(text.contains(nameOf(sender)), text);
        assertFalse(text.contains("MonieWise Account"), text);
        assertFalse(text.contains("@"), text);
        if (from == From.SAVINGS_TO_BANK) {
            assertTrue(text.contains("100.00"), "the flat fee, as shown before sending: " + text);
        }

        Long id = jdbc.queryForObject("SELECT log_id FROM transfer_codes WHERE user_id = ? AND code = ?",
                Long.class, sender.getId(), code);
        MvcResult later = mvc.perform(get("/transactions/" + id + "/receipt").param("format", "pdf")
                .with(user(sender.getEmail()).roles("USER"))).andReturn();
        assertEquals(text(later), text);

        jdbc.update("UPDATE transaction_logs SET status = 'COMPLETED' WHERE id = ?", id);
        assertTrue(text(receipt(sender, code, "pdf")).contains("Successful"), "once the bank has confirmed");

        byte[] png = receipt(sender, code, "png").getResponse().getContentAsByteArray();
        assertArrayEquals(new byte[]{(byte) 0x89, 0x50, 0x4E, 0x47}, java.util.Arrays.copyOf(png, 4));
    }

    @Test
    void itSaysPendingWhileTheBankHasNotConfirmed() throws Exception {
        bank.mode = FakeBank.Mode.ACCEPT_AS_PENDING;
        String code = newCode();
        assertAccepted(send(ready(From.WALLET_TO_BANK), "5000", code));
        String text = text(receipt(sender, code, "pdf"));
        assertTrue(text.contains("Pending"), text);
        assertFalse(text.contains("Successful"), text);
    }

    @Test
    void itSaysFailedWhenTheBankRefused() throws Exception {
        bank.mode = FakeBank.Mode.REFUSE;
        String code = newCode();
        send(ready(From.WALLET_TO_BANK), "5000", code);
        String text = text(receipt(sender, code, "pdf"));
        assertTrue(text.contains("Failed"), text);
        assertFalse(text.contains("Successful"), text);
    }

    @Test
    void nobodyElseCanOpenIt() throws Exception {
        String code = newCode();
        assertAccepted(send(ready(From.WALLET_TO_BANK), "5000", code));
        User stranger = customer("Stranger", new BigDecimal("0"));
        assertEquals(404, receipt(stranger, code, "pdf").getResponse().getStatus());
        assertEquals(404, receipt(sender, newCode(), "pdf").getResponse().getStatus());
        assertEquals(401, mvc.perform(get("/transfers/" + code + "/receipt")).andReturn().getResponse().getStatus());
    }

    @Test
    void anUnknownFormatIsRefused() throws Exception {
        String code = newCode();
        assertAccepted(send(ready(From.WALLET_TO_BANK), "5000", code));
        assertEquals(400, receipt(sender, code, "jpg").getResponse().getStatus());
    }

    private MvcResult receipt(User who, String code, String format) throws Exception {
        return mvc.perform(get("/transfers/" + code + "/receipt").param("format", format)
                .with(user(who.getEmail()).roles("USER"))).andReturn();
    }

    private static String nameOf(User u) {
        return u.getProfileData().get("name").toString();
    }

    private static String text(MvcResult r) throws Exception {
        try (PDDocument document = PDDocument.load(r.getResponse().getContentAsByteArray())) {
            return new PDFTextStripper().getText(document);
        }
    }
}
