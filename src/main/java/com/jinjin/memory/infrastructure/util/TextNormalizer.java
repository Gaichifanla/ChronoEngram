package com.jinjin.memory.infrastructure.util;

import java.util.HashSet;
import java.util.Set;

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

    /**
     * Character-bigram Jaccard similarity in [0, 1] shared by fuzzy seed lookup and unit scoring.
     */
    public static double bigramJaccard(String left, String right) {
        if (left == null || right == null || left.isEmpty() || right.isEmpty()) {
            return 0.0;
        }
        if (left.length() < 2 || right.length() < 2) {
            return left.equals(right) ? 1.0 : 0.0;
        }
        Set<String> leftSet = new HashSet<>(left.length());
        for (int i = 0; i < left.length() - 1; i++) {
            leftSet.add(left.substring(i, i + 2));
        }
        Set<String> rightSet = new HashSet<>(right.length());
        for (int i = 0; i < right.length() - 1; i++) {
            rightSet.add(right.substring(i, i + 2));
        }
        long inter = 0;
        for (String gram : rightSet) {
            if (leftSet.contains(gram)) {
                inter++;
            }
        }
        long union = leftSet.size() + rightSet.size() - inter;
        return union == 0 ? 0.0 : (double) inter / union;
    }
}
