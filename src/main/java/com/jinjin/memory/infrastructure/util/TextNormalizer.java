package com.jinjin.memory.infrastructure.util;

import java.util.Locale;

public class TextNormalizer {
    private TextNormalizer() {
    }

    public static String normalize(String text) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        int len = text.length();
        StringBuilder sb = new StringBuilder(len);
        for (int i = 0; i < len; i++) {
            char ch = text.charAt(i);
            if (ch == ' ' || ch == '\t' || ch == '\n' || ch == '\r' || ch == '\f' || ch == '\u000B') {
                continue;
            }
            if (ch >= 'A' && ch <= 'Z') {
                sb.append((char) (ch + ('a' - 'A')));
            } else if (ch == '，') {
                sb.append(',');
            } else if (ch == '。') {
                sb.append('.');
            } else if (ch == '？') {
                sb.append('?');
            } else if (ch == '！') {
                sb.append('!');
            } else if (ch > 127) {
                if (Character.isWhitespace(ch)) {
                    continue;
                }
                sb.append(Character.toLowerCase(ch));
            } else {
                sb.append(ch);
            }
        }
        return sb.toString();
    }
}
