package com.moniewise.moniewise_backend.testsupport;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * A pretend Rubies on a local port. It keeps its own books, so a test can ask
 * the only question that matters: how much money really left?
 *
 * <p>It can pay and then drop the line before answering, which is what a bad
 * network or a slow bank looks like to our server. It also pays the same
 * reference twice if asked twice, because nothing in Rubies' documents
 * promises that it would refuse.
 */
public final class FakeBank implements AutoCloseable {

    public enum Mode {
        /** Pays and answers "00". */
        ACCEPT,
        /** Pays and answers "09", still working on it. */
        ACCEPT_AS_PENDING,
        /** Does not pay and answers "51" with {@link #refusal}. */
        REFUSE,
        /** Pays, then closes the connection without a word. */
        PAY_THEN_DROP,
        /** Closes the connection without paying. */
        DROP_WITHOUT_PAYING,
        /** Pays, then takes longer to answer than anybody waits. */
        PAY_THEN_HANG,
        /** Pays, then answers with the code in {@link #oddCode}. */
        PAY_THEN_ODD_CODE,
        /** Does not pay, and answers with the code in {@link #oddCode}. */
        ODD_CODE_WITHOUT_PAYING,
        /** Pays, then answers HTTP 502 with a web page, as a proxy does. */
        PAY_THEN_502,
        /** Pays, then answers 200 with a page instead of JSON. */
        PAY_THEN_NONSENSE,
        /** Pays, then answers 200 with an empty body. */
        PAY_THEN_EMPTY,
        /** Says the request itself is wrong (HTTP 400), and does not pay. */
        BAD_REQUEST
    }

    public record Payment(String reference, String sessionId, String fromAccount, String toBank,
                          String toAccount, BigDecimal amount, LocalDateTime at) {
    }

    private static final ObjectMapper JSON = new ObjectMapper();

    private final HttpServer server;
    private final AtomicLong sessions = new AtomicLong(System.nanoTime() % 1_000_000_000L);

    /** Money that really moved. */
    public final List<Payment> payments = new CopyOnWriteArrayList<>();
    /** Every send request that reached the bank, paid or not. */
    public final List<String> sendRequests = new CopyOnWriteArrayList<>();
    /** Every "what happened to this one?" question. */
    public final List<String> statusQuestions = new CopyOnWriteArrayList<>();

    /** How the next sends are treated, except our own fee sweeps ("REV-"). */
    public volatile Mode mode = Mode.ACCEPT;
    /** How fee sweeps to our own account are treated. */
    public volatile Mode feeMode = Mode.ACCEPT;
    /** What {@link Mode#REFUSE} gives as its reason. */
    public volatile String refusal = "Insufficient funds";
    /** The code {@link Mode#PAY_THEN_ODD_CODE} answers with. */
    public volatile String oddCode = "96";
    /** When set, every status question gets this code and nothing else. */
    public volatile String statusCode;
    /** Whether the bank can find a transfer by the reference we sent. */
    public volatile boolean findsOurReference = true;
    /** Called while a send is being handled, before the answer goes out. */
    public volatile Consumer<String> whileSending = ref -> { };

    public FakeBank() {
        try {
            server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        server.setExecutor(Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "fake-bank");
            t.setDaemon(true);
            return t;
        }));
        server.createContext("/", this::handle);
        server.start();
    }

    public String url() {
        return "http://localhost:" + server.getAddress().getPort();
    }

    public void reset() {
        payments.clear();
        sendRequests.clear();
        statusQuestions.clear();
        mode = Mode.ACCEPT;
        feeMode = Mode.ACCEPT;
        refusal = "Insufficient funds";
        oddCode = "96";
        statusCode = null;
        findsOurReference = true;
        whileSending = ref -> { };
    }

    /** The message Rubies sends when money leaves ("DR") or reaches ("CR") an account. */
    public static String message(String drCr, String code, String reference, String sessionId, String creditAccount,
                                 BigDecimal amount, String narration) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("drCr", drCr);
        m.put("responseCode", code);
        m.put("paymentReference", reference);
        m.put("sessionId", sessionId);
        m.put("creditAccount", creditAccount);
        m.put("amount", amount.toPlainString());
        m.put("narration", narration);
        try {
            return JSON.writeValueAsString(m);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /** What really reached this account. */
    public List<Payment> paidTo(String account) {
        return payments.stream().filter(p -> account.equals(p.toAccount())).toList();
    }

    @Override
    public void close() {
        server.stop(0);
    }

    private void handle(HttpExchange x) throws IOException {
        try {
            String path = x.getRequestURI().getPath();
            byte[] raw = x.getRequestBody().readAllBytes();
            JsonNode body = raw.length == 0 ? JSON.createObjectNode() : JSON.readTree(raw);
            if (path.endsWith("/fund-transfer")) {
                send(x, body);
            } else if (path.endsWith("/tsq")) {
                status(x, body);
            } else if (path.endsWith("/name-enquiry")) {
                answer(x, 200, Map.of("responseCode", "00", "responseMessage", "ok", "accountName", "ADA OKAFOR"));
            } else if (path.endsWith("/balance-enquiry")) {
                answer(x, 200, Map.of("responseCode", "00", "data", Map.of("availableBalance", "0")));
            } else {
                answer(x, 404, Map.of("responseCode", "404", "responseMessage", "not found"));
            }
        } catch (RuntimeException e) {
            e.printStackTrace();
            answer(x, 500, Map.of("responseCode", "96", "responseMessage", String.valueOf(e.getMessage())));
        }
    }

    private void send(HttpExchange x, JsonNode b) throws IOException {
        String reference = b.path("reference").asText();
        sendRequests.add(reference);
        whileSending.accept(reference);
        Mode now = reference.startsWith("REV-") ? feeMode : mode;
        switch (now) {
            case REFUSE -> answer(x, 200, Map.of("responseCode", "51", "responseMessage", refusal));
            case BAD_REQUEST -> answer(x, 400, Map.of("responseCode", "400", "responseMessage", "Validation failed"));
            case DROP_WITHOUT_PAYING -> x.close();
            case ODD_CODE_WITHOUT_PAYING -> answer(x, 200, odd());
            default -> {
                Payment p = new Payment(reference, "SESS" + sessions.incrementAndGet(),
                        b.path("debitAccountNumber").asText(), b.path("bankCode").asText(),
                        b.path("creditAccountNumber").asText(), new BigDecimal(b.path("amount").asText()),
                        LocalDateTime.now());
                payments.add(p);
                answerAfterPaying(x, now, p);
            }
        }
    }

    private void answerAfterPaying(HttpExchange x, Mode now, Payment p) throws IOException {
        switch (now) {
            case PAY_THEN_DROP -> x.close();
            case PAY_THEN_HANG -> {
                try {
                    Thread.sleep(60_000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                x.close();
            }
            case PAY_THEN_502 -> raw(x, 502, "text/html", "<html>Bad gateway</html>");
            case PAY_THEN_NONSENSE -> raw(x, 200, "text/html", "<html>Please wait</html>");
            case PAY_THEN_EMPTY -> raw(x, 200, "application/json", "");
            case PAY_THEN_ODD_CODE -> answer(x, 200, odd());
            default -> answer(x, 200, Map.of(
                    "responseCode", now == Mode.ACCEPT_AS_PENDING ? "09" : "00",
                    "responseMessage", "ok",
                    "sessionId", p.sessionId(),
                    "reference", p.reference(),
                    "amount", p.amount().toPlainString()));
        }
    }

    private Map<String, Object> odd() {
        Map<String, Object> m = new LinkedHashMap<>();
        if (oddCode != null) {
            m.put("responseCode", oddCode);
        }
        m.put("responseMessage", "something went wrong");
        return m;
    }

    private void status(HttpExchange x, JsonNode b) throws IOException {
        String asked = b.path("reference").asText();
        statusQuestions.add(asked);
        if (statusCode != null) {
            answer(x, 200, Map.of("responseCode", statusCode, "responseMessage", "code " + statusCode));
            return;
        }
        Payment p = payments.stream()
                .filter(y -> y.sessionId().equals(asked) || (findsOurReference && y.reference().equals(asked)))
                .findFirst().orElse(null);
        if (p == null) {
            answer(x, 200, Map.of("responseCode", "25", "responseMessage", "Unable to locate record"));
            return;
        }
        answer(x, 200, Map.of("responseCode", "00", "responseMessage", "ok", "transactionStatus", "SUCCESS",
                "paymentReference", p.reference(), "sessionId", p.sessionId(), "amount", p.amount().toPlainString()));
    }

    private static void answer(HttpExchange x, int http, Map<String, ?> body) throws IOException {
        raw(x, http, "application/json", JSON.writeValueAsString(body));
    }

    private static void raw(HttpExchange x, int http, String type, String text) throws IOException {
        byte[] out = text.getBytes(StandardCharsets.UTF_8);
        x.getResponseHeaders().set("Content-Type", type);
        x.sendResponseHeaders(http, out.length == 0 ? -1 : out.length);
        if (out.length > 0) {
            x.getResponseBody().write(out);
        }
        x.close();
    }
}
