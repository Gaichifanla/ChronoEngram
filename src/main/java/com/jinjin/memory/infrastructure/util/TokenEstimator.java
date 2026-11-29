package com.jinjin.memory.infrastructure.util;

/**
 * Conservative CJK + ASCII token estimator for context budget packing.
 */
public final class TokenEstimator {
    private static final int METADATA_OVERHEAD_TOKENS = 28;

    private TokenEstimator() {
    }

    public static int estimateTextTokens(String text) {
        if (text == null || text.isBlank()) {
            return 0;
        }
        int cjk = 0;
        int other = 0;
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (Character.UnicodeScript.of(ch) == Character.UnicodeScript.HAN) {
                cjk++;
            } else if (!Character.isWhitespace(ch)) {
                other++;
            }
        }
        // Conservative estimate: ~1.2 tokens per CJK char, ~0.35 tokens per ASCII/other char
        return Math.max(1, (int) Math.ceil(cjk * 1.2 + other * 0.35));
    }

    public static int estimateMemoryEntryTokens(String content, String correctionNote) {
        int base = METADATA_OVERHEAD_TOKENS + estimateTextTokens(content);
        if (correctionNote != null && !correctionNote.isBlank()) {
            base += 12 + estimateTextTokens(correctionNote);
        }
        return base;
    }
}
