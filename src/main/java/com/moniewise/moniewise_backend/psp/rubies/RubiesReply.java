package com.moniewise.moniewise_backend.psp.rubies;

import java.util.Set;

/**
 * What a Rubies response code tells us about a transfer.
 *
 * <p>The rule that keeps money safe: a transfer is "not paid" only when the code
 * plainly says so. Every other code, including one we have never seen and a
 * missing one, means we don't know. Not knowing holds the money and asks again;
 * it never refunds and never sends a second time.
 *
 * <p>Rubies documents only "00" (done) and "09"/"90"/"99" (pending). The rest are
 * the usual Nigerian instant-payment codes.
 */
final class RubiesReply {

    private static final String DONE = "00";
    private static final Set<String> WAITING = Set.of("09", "90", "99");

    /**
     * Refusals about the transfer itself: do not honour, dormant account, invalid account,
     * name mismatch, invalid amount, unknown bank, suspected fraud, no funds, limits.
     * They mean "not paid" both when we send and when we ask later.
     */
    private static final Set<String> REFUSED = Set.of(
            "05", "06", "07", "08", "13", "16", "34", "51", "52", "53", "61", "62", "65");

    /**
     * The bank did not take this request: bad sender, bad format, login expired, not permitted,
     * receiving bank not available. As the answer to a send, nothing went out. As the answer to
     * "what happened to that transfer?", it is about our question and says nothing about the money.
     */
    private static final Set<String> NOT_TAKEN = Set.of(
            "03", "12", "14", "17", "18", "21", "22", "30", "57", "58", "63", "91", "92");

    /** As the answer to a question: the bank could not look it up just now. Ask again later. */
    private static final Set<String> TRY_AGAIN = Set.of("22", "68", "91", "92", "96", "97");

    /**
     * Codes that leave a doubt even when the HTTP status says the request was wrong:
     * done, pending, status unknown, duplicate, no record, late answer, system trouble.
     */
    private static final Set<String> MAY_HAVE_GONE = Set.of(
            "00", "01", "09", "25", "26", "68", "90", "94", "96", "97", "99");

    private RubiesReply() {
    }

    static boolean done(String code) {
        return DONE.equals(code);
    }

    static boolean waiting(String code) {
        return code != null && WAITING.contains(code);
    }

    /** True when this code, as the answer to a send, means no money left. */
    static boolean nothingWasSent(String code) {
        return code != null && (REFUSED.contains(code) || NOT_TAKEN.contains(code));
    }

    /** True when this code, as the answer to a status question, means no money left. */
    static boolean wasNotPaid(String code) {
        return code != null && REFUSED.contains(code);
    }

    /** True when this code, as the answer to a status question, means the bank could not look. */
    static boolean couldNotLook(String code) {
        return code == null || code.isBlank() || TRY_AGAIN.contains(code);
    }

    static boolean mayHaveGone(String code) {
        return code != null && MAY_HAVE_GONE.contains(code);
    }
}
