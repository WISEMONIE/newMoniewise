package com.moniewise.moniewise_backend.psp.rubies;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.moniewise.moniewise_backend.MoniewiseBackendApplication;
import com.moniewise.moniewise_backend.psp.TransferCheck;
import com.moniewise.moniewise_backend.psp.TransferOutcomeUnknownException;
import com.moniewise.moniewise_backend.service.SystemConfigService;
import com.moniewise.moniewise_backend.testsupport.FakeBank;
import com.moniewise.moniewise_backend.testsupport.FakeBank.Mode;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.client.RestTemplate;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.ServerSocket;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * What we make of the bank's answers. The bank is a real web server on a local port, so a dropped line
 * is a dropped line. Two kinds of failure matter: "nothing was sent" may be refunded at once, "we don't
 * know" ({@link TransferOutcomeUnknownException}) never.
 */
class RubiesTransferAnswersTest {

    private static final FakeBank bank = new FakeBank();

    @AfterAll
    static void closeTheBank() {
        bank.close();
    }

    @BeforeEach
    void freshBank() {
        bank.reset();
    }

    // ── The answer to "send this" ───────────────────────────────────────────

    @ParameterizedTest
    @EnumSource(value = Mode.class, names = {"ACCEPT", "ACCEPT_AS_PENDING"})
    void anAcceptedTransferGivesTheBanksOwnReference(Mode mode) {
        bank.mode = mode;
        String sessionId = send(impatient(), "WD-1");
        assertEquals(bank.payments.get(0).sessionId(), sessionId);
    }

    @ParameterizedTest
    @EnumSource(value = Mode.class, names = {"PAY_THEN_DROP", "DROP_WITHOUT_PAYING", "PAY_THEN_HANG", "PAY_THEN_502",
            "PAY_THEN_NONSENSE", "PAY_THEN_EMPTY"})
    void withoutAReadableAnswerWeDoNotKnow(Mode mode) {
        bank.mode = mode;
        assertThrows(TransferOutcomeUnknownException.class, () -> send(impatient(), "WD-1"));
        assertEquals(1, bank.sendRequests.size(), "asked once, never again by itself");
    }

    @ParameterizedTest
    @ValueSource(strings = {"96", "97", "68", "25", "26", "94", "01", "77", "ABC", ""})
    void aCodeThatSaysNeitherYesNorNoMeansWeDoNotKnow(String code) {
        bank.mode = Mode.PAY_THEN_ODD_CODE;
        bank.oddCode = code;
        assertThrows(TransferOutcomeUnknownException.class, () -> send(impatient(), "WD-1"));
        assertEquals(1, bank.sendRequests.size());
    }

    @Test
    void anAnswerWithoutAnyCodeMeansWeDoNotKnow() {
        bank.mode = Mode.PAY_THEN_ODD_CODE;
        bank.oddCode = null;
        assertThrows(TransferOutcomeUnknownException.class, () -> send(impatient(), "WD-1"));
    }

    @Test
    void aPlainRefusalIsAFailureWithTheBanksReason() {
        bank.mode = Mode.REFUSE;
        bank.refusal = "Insufficient funds";
        RuntimeException e = nothingSent(impatient());
        assertTrue(e.getMessage().contains("Insufficient funds"), e.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {"07", "14", "22", "57", "61", "91"})
    void otherPlainRefusalsAreFailuresToo(String code) {
        bank.mode = Mode.ODD_CODE_WITHOUT_PAYING;
        bank.oddCode = code;
        nothingSent(impatient());
    }

    @Test
    void aRequestTheBankTurnsAwayIsAFailure() {
        bank.mode = Mode.BAD_REQUEST;
        nothingSent(impatient());
        assertEquals(1, bank.sendRequests.size());
    }

    @Test
    void aBankWeCannotReachNeverGotTheRequest() throws IOException {
        int closedPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            closedPort = socket.getLocalPort();
        }
        RuntimeException e = nothingSent(gateway("http://localhost:" + closedPort, hurried()));
        assertTrue(e.getMessage().contains("nothing was sent"), e.getMessage());
    }

    /**
     * Java's own web client quietly sends a POST a second time when a line that was kept open turns out
     * to be dead. With money that is a double payment, so this uses the app's real client.
     */
    @Test
    void theRealClientNeverSendsTwiceWhenAKeptOpenLineDrops() {
        RubiesGateway real = gateway(bank.url(), new MoniewiseBackendApplication().restTemplate());
        for (int i = 0; i < 5; i++) {
            bank.mode = Mode.ACCEPT;
            send(real, "WD-opens-the-line-" + i);
            bank.mode = Mode.PAY_THEN_DROP;
            String reference = "WD-drops-" + i;
            assertThrows(TransferOutcomeUnknownException.class, () -> send(real, reference));
            assertEquals(1, bank.sendRequests.stream().filter(reference::equals).count());
        }
    }

    // ── The answer to "what happened to this one?" ──────────────────────────

    @Test
    void aPaidTransferIsFoundByEitherReference() {
        String sessionId = send(impatient(), "WD-1");
        for (String reference : new String[]{sessionId, "WD-1"}) {
            TransferCheck answer = impatient().checkTransfer(reference);
            assertEquals(TransferCheck.State.PAID, answer.state(), reference);
            assertTrue(answer.isAbout(reference, new BigDecimal("2000")), reference);
            assertEquals(sessionId, answer.sessionId());
        }
    }

    @Test
    void noRecordIsNotTheSameAsNotPaid() {
        TransferCheck answer = impatient().checkTransfer("WD-never-sent");
        assertEquals(TransferCheck.State.UNCLEAR, answer.state());
        assertFalse(answer.isAbout("WD-never-sent", new BigDecimal("2000")));
    }

    @ParameterizedTest
    @CsvSource({
            "00, PAID", "09, PENDING", "90, PENDING", "99, PENDING",
            "51, NOT_PAID", "07, NOT_PAID", "61, NOT_PAID",
            "22, NO_ANSWER", "91, NO_ANSWER", "96, NO_ANSWER", "97, NO_ANSWER", "68, NO_ANSWER",
            // Refusals of our question. They say nothing about the money.
            "12, UNCLEAR", "30, UNCLEAR", "57, UNCLEAR", "63, UNCLEAR",
            "25, UNCLEAR", "94, UNCLEAR", "77, UNCLEAR"
    })
    void onlyAPlainNoMeansNotPaid(String code, TransferCheck.State expected) {
        bank.statusCode = code;
        assertEquals(expected, impatient().checkTransfer("SESS-1").state());
    }

    @Test
    void aBareOkCarriesNoDetailsOfOurTransfer() {
        bank.statusCode = "00";
        assertFalse(impatient().checkTransfer("WD-1").isAbout("WD-1", new BigDecimal("2000")));
    }

    @Test
    void aBankThatDoesNotAnswerTellsUsNothing() throws IOException {
        int closedPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            closedPort = socket.getLocalPort();
        }
        assertEquals(TransferCheck.State.NO_ANSWER,
                gateway("http://localhost:" + closedPort, hurried()).checkTransfer("SESS-1").state());
    }

    // ── The codes themselves ────────────────────────────────────────────────

    @Test
    void noCodeSaysTwoThingsAtOnce() {
        for (int i = 0; i < 100; i++) {
            String code = String.format("%02d", i);
            assertFalse(RubiesReply.nothingWasSent(code) && RubiesReply.mayHaveGone(code), code);
            assertFalse(RubiesReply.wasNotPaid(code) && RubiesReply.couldNotLook(code), code);
            assertFalse(RubiesReply.wasNotPaid(code) && (RubiesReply.done(code) || RubiesReply.waiting(code)), code);
        }
        assertFalse(RubiesReply.nothingWasSent(null));
        assertFalse(RubiesReply.wasNotPaid(null));
        assertFalse(RubiesReply.done(null));
    }

    // ── helpers ─────────────────────────────────────────────────────────────

    private static String send(RubiesGateway gateway, String reference) {
        return gateway.initiateTransferWithContext("7000000001", "Ada", "058", "GTBank",
                "0123456789", "ADA OKAFOR", new BigDecimal("2000"), reference, "Rent");
    }

    private static RuntimeException nothingSent(RubiesGateway gateway) {
        RuntimeException e = assertThrows(RuntimeException.class, () -> send(gateway, "WD-1"));
        assertFalse(e instanceof TransferOutcomeUnknownException, "nothing left, so this can be refunded: " + e);
        assertTrue(bank.payments.isEmpty());
        return e;
    }

    private static RubiesGateway impatient() {
        return gateway(bank.url(), hurried());
    }

    private static RestTemplate hurried() {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(2_000);
        factory.setReadTimeout(1_000);
        return new RestTemplate(factory);
    }

    private static RubiesGateway gateway(String url, RestTemplate client) {
        SystemConfigService config = mock(SystemConfigService.class);
        when(config.getString(anyString(), any())).thenReturn("dev");
        RubiesGateway gateway = new RubiesGateway(client, client, new ObjectMapper(), config);
        ReflectionTestUtils.setField(gateway, "baseUrl", url);
        ReflectionTestUtils.setField(gateway, "currentApiKey", "not-a-real-key");
        return gateway;
    }
}
