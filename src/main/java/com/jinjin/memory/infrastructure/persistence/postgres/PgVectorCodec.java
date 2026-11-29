package com.jinjin.memory.infrastructure.persistence.postgres;

import java.util.ArrayList;
import java.util.List;

/**
 * Encodes and decodes pgvector literal strings (e.g. "[0.1,0.2,0.3]").
 */
public final class PgVectorCodec {
    private PgVectorCodec() {
    }

    public static String encode(List<Double> vector) {
        if (vector == null || vector.isEmpty()) {
            return null;
        }
        StringBuilder builder = new StringBuilder(vector.size() * 8 + 2);
        builder.append('[');
        for (int i = 0; i < vector.size(); i++) {
            if (i > 0) {
                builder.append(',');
            }
            Double value = vector.get(i);
            if (value == null || value.isNaN() || value.isInfinite()) {
                builder.append("0.0");
            } else {
                builder.append(value);
            }
        }
        builder.append(']');
        return builder.toString();
    }

    public static List<Double> decode(String literal) {
        if (literal == null) {
            return List.of();
        }
        String trimmed = literal.trim();
        if (trimmed.length() < 2 || trimmed.charAt(0) != '[' || trimmed.charAt(trimmed.length() - 1) != ']') {
            return List.of();
        }
        String body = trimmed.substring(1, trimmed.length() - 1).trim();
        if (body.isEmpty()) {
            return List.of();
        }
        String[] parts = body.split(",");
        List<Double> values = new ArrayList<>(parts.length);
        for (String part : parts) {
            String token = part.trim();
            if (!token.isEmpty()) {
                values.add(Double.parseDouble(token));
            }
        }
        return List.copyOf(values);
    }
}
