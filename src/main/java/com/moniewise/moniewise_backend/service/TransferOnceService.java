package com.moniewise.moniewise_backend.service;

import com.moniewise.moniewise_backend.aml.AmlLockRepository;
import com.moniewise.moniewise_backend.entity.TransferCode;
import com.moniewise.moniewise_backend.enums.TransactionStatus;
import com.moniewise.moniewise_backend.exception.AlreadySentException;
import com.moniewise.moniewise_backend.repository.TransactionLogRepository;
import com.moniewise.moniewise_backend.repository.TransferCodeRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.servlet.HandlerMapping;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.HexFormat;
import java.util.Locale;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * The same transfer is never sent twice, the same airtime or data is never bought twice, and money
 * never moves twice inside the app (savings, budgets, envelopes).
 *
 * <p>{@code @Transactional} cannot do this: it keeps the steps of one request together, but a second
 * request is a new transaction that knows nothing about the first. So the app gives every transfer its
 * own code and repeats that code whenever it asks again. The code is saved in the transaction that
 * takes the money and the database accepts it once, so a repeat is refused even when both requests
 * arrive at the same moment.
 *
 * <p>App versions from before the codes get a simpler rule: the same person sending the same amount
 * from the same place to the same place within {@link #REPEAT_WINDOW} is taken as a repeat.
 *
 * <p>Only requests that come through a web address are checked. Scheduled transfers have their own task
 * record and are never asked for twice by a person.
 */
@Service
public class TransferOnceService {

    private static final Logger logger = LoggerFactory.getLogger(TransferOnceService.class);

    public static final String HEADER = "X-Transfer-Code";

    static final Duration REPEAT_WINDOW = Duration.ofMinutes(2);

    private static final Pattern CODE = Pattern.compile("[A-Za-z0-9-]{8,64}");

    /** Kept apart from the other advisory locks the database uses. */
    private static final long LOCK_NAMESPACE = 0x545843L << 32;

    /** What happened to a transfer, in the words the app uses. */
    public enum State {
        /** We have never seen this code. */
        NOT_FOUND,
        /** The money is held and the bank has not given its final answer. */
        PROCESSING,
        SENT,
        /** It did not go through and the money is back. */
        FAILED,
        /** It was stopped before it reached us. Nothing was sent and nothing will be. */
        STOPPED
    }

    public record Answer(State state, String reference) {
    }

    /**
     * What makes two requests the same transfer.
     *
     * @param kind        such as WALLET_TO_BANK
     * @param source      the envelope, savings pot or budget it is about, null for the wallet
     * @param amount      how much, null when the rest already says it (a data plan, a whole savings pot)
     * @param destination the bank and account, the friend's email or phone, the phone number, or what
     *                    tells a new budget or savings pot apart from another
     */
    public record Intent(String kind, Long source, BigDecimal amount, String destination) {

        String fingerprint() {
            String text = kind + '|' + source + '|'
                    + (amount == null ? "" : amount.stripTrailingZeros().toPlainString()) + '|'
                    + (destination == null ? "" : destination.trim().toLowerCase(Locale.ROOT));
            try {
                return HexFormat.of().formatHex(
                        MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
            } catch (NoSuchAlgorithmException e) {
                throw new IllegalStateException(e);
            }
        }
    }

    /** A code this request has taken. Null-safe to pass around: scheduled transfers have none. */
    public record Claim(Long userId, String code) {
    }

    private final TransferCodeRepository codes;
    private final TransactionLogRepository logs;
    private final AmlLockRepository locks;

    public TransferOnceService(TransferCodeRepository codes, TransactionLogRepository logs, AmlLockRepository locks) {
        this.codes = codes;
        this.logs = logs;
        this.locks = locks;
    }

    /**
     * Refuses a repeat before the PIN, the limits and the balance are looked at, so the person is told
     * what happened to the first one and not that their balance is too low. {@link #claim} is what
     * makes it certain.
     */
    @Transactional(readOnly = true)
    public void refuseRepeat(Long userId, Intent intent) {
        if (!askedOverTheWeb()) {
            return;
        }
        String code = codeOfThisRequest();
        if (code == null) {
            refuseRecentTwin(userId, intent);
        } else {
            codes.findByUserIdAndCode(userId, code).ifPresent(earlier -> refuse(earlier, intent));
        }
    }

    /**
     * Takes the code. Call it inside the transaction that takes the money, before the money is taken:
     * if that transaction fails, the code is free again.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public Claim claim(Long userId, Intent intent) {
        return take(userId, intent, false);
    }

    /**
     * The same for money that moves inside the app. No bank is asked, so the move is finished as soon as
     * the transaction that calls this is saved. Call it before the name, the balance or anything else is
     * checked: after a lost answer the person must hear that it went through, not that the name is taken.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void claimMove(Long userId, Intent intent) {
        take(userId, intent, true);
    }

    private Claim take(Long userId, Intent intent, boolean done) {
        if (!askedOverTheWeb()) {
            return null;
        }
        String code = codeOfThisRequest();
        if (code == null) {
            locks.lock(LOCK_NAMESPACE | (userId & 0xFFFFFFFFL)); // two repeats at once wait for each other
            refuseRecentTwin(userId, intent);
            code = "server-" + UUID.randomUUID();
        }
        if (codes.take(userId, code, intent.fingerprint(), done, LocalDateTime.now()) == 0) {
            refuse(codes.findByUserIdAndCode(userId, code).orElseThrow(), intent);
        }
        return new Claim(userId, code);
    }

    /** Remembers which history row says what happened to this transfer. Same transaction as {@link #claim}. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void link(Claim claim, Long logId) {
        if (claim != null && logId != null) {
            codes.link(claim.userId(), claim.code(), logId);
        }
    }

    /** What happened to the transfer with this code. */
    @Transactional(readOnly = true)
    public Answer find(Long userId, String code) {
        return codes.findByUserIdAndCode(userId, checked(code)).map(this::answer)
                .orElseGet(() -> new Answer(State.NOT_FOUND, null));
    }

    /** The history row of this person's transfer. Empty when there is none. */
    @Transactional(readOnly = true)
    public java.util.Optional<Long> historyId(Long userId, String code) {
        return codes.findByUserIdAndCode(userId, checked(code)).map(TransferCode::getLogId);
    }

    /**
     * The app has waited long enough. If the transfer never reached us, its code is closed, so a request
     * still travelling on a bad line is refused when it arrives. If it did reach us, nothing changes.
     */
    @Transactional
    public Answer close(Long userId, String code) {
        codes.closeUnused(userId, checked(code), LocalDateTime.now());
        return answer(codes.findByUserIdAndCode(userId, code.trim()).orElseThrow());
    }

    private Answer answer(TransferCode c) {
        if (c.isClosed()) {
            return new Answer(State.STOPPED, null);
        }
        if (c.isDone()) {
            return new Answer(State.SENT, null);
        }
        return (c.getLogId() == null ? java.util.Optional.<TransactionLogRepository.Outcome>empty()
                : logs.findOutcomeById(c.getLogId()))
                .map(o -> new Answer(stateOf(o.getStatus()), o.getReference()))
                .orElseGet(() -> new Answer(State.PROCESSING, null));
    }

    private static State stateOf(TransactionStatus status) {
        return switch (status) {
            case COMPLETED, SUCCESS -> State.SENT;
            case FAILED, REVERSED -> State.FAILED;
            case PENDING, PROCESSING -> State.PROCESSING;
        };
    }

    private void refuse(TransferCode earlier, Intent intent) {
        Answer a = answer(earlier);
        if (a.state() != State.STOPPED && !intent.fingerprint().equals(earlier.getDetails())) {
            logger.warn("[TransferOnce] A used code came back with other details: user={} earlier={}",
                    earlier.getUserId(), a.reference());
            throw new IllegalArgumentException(
                    "This is not what you started with. Please go back and start it again.");
        }
        logger.info("[TransferOnce] Repeat refused: user={} state={} ref={}", earlier.getUserId(), a.state(), a.reference());
        throw new AlreadySentException(a.state(), a.reference(), explain(a.state()));
    }

    private void refuseRecentTwin(Long userId, Intent intent) {
        LocalDateTime since = LocalDateTime.now().minus(REPEAT_WINDOW);
        for (TransferCode earlier : codes.findByUserIdAndDetailsAndClosedFalseAndCreatedAtAfterOrderByIdDesc(
                userId, intent.fingerprint(), since)) {
            Answer a = answer(earlier);
            if (a.state() != State.FAILED) {
                logger.info("[TransferOnce] Same transfer within {} refused: user={} state={} ref={}",
                        REPEAT_WINDOW, userId, a.state(), a.reference());
                throw new AlreadySentException(a.state(), a.reference(),
                        "You just did exactly this a moment ago. Please check your history. "
                                + "To do it again, wait " + REPEAT_WINDOW.toMinutes() + " minutes.");
            }
        }
    }

    public static String explain(State state) {
        return switch (state) {
            case SENT -> "This already went through. Please check your history before you do it again.";
            case PROCESSING -> "This is already on its way. Please check your history before you do it again.";
            case FAILED -> "This didn't go through and your money is back. Please start it again.";
            case STOPPED, NOT_FOUND -> "Your money hasn't moved. Please try again.";
        };
    }

    private static String checked(String code) {
        String c = code == null ? "" : code.trim();
        if (!CODE.matcher(c).matches()) {
            throw new IllegalArgumentException("This transfer code is not valid. Please update the app and try again.");
        }
        return c;
    }

    private static String codeOfThisRequest() {
        String code = ((ServletRequestAttributes) RequestContextHolder.currentRequestAttributes())
                .getRequest().getHeader(HEADER);
        return code == null || code.isBlank() ? null : checked(code);
    }

    /** True inside a request that Spring routed to a controller; false for jobs and direct calls. */
    private static boolean askedOverTheWeb() {
        RequestAttributes now = RequestContextHolder.getRequestAttributes();
        return now instanceof ServletRequestAttributes
                && now.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE, RequestAttributes.SCOPE_REQUEST) != null;
    }
}
