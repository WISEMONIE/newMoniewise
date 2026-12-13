package com.moniewise.moniewise_backend.utils;

/** Keeps a text inside the width of its database column. */
public final class ShortText {

    private ShortText() {
    }

    /** The text, cut to {@code max} characters with a "…" when it is longer. */
    public static String fit(String text, int max) {
        if (text == null || text.length() <= max) {
            return text;
        }
        int end = max - 1;
        if (end > 0 && Character.isHighSurrogate(text.charAt(end - 1))) {
            end--; // never keep half of an emoji
        }
        return text.substring(0, end) + "…";
    }
}
