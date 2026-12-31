package com.jinjin.memory.domain;

import java.util.Locale;

/**
 * Spreading depth policy for sparse associative recall.
 */
public enum RecallMode {
    /** Run 2-hop FAST mode first and auto-escalate to 3-hop DEEP mode when candidate count is thin. */
    AUTO,
    /** Low-latency 2-hop spreading over high-weight synapses only. */
    FAST,
    /** 3-hop deep exploration over wider frontier and lower synapse weight threshold. */
    DEEP;

    public static RecallMode parse(String raw) {
        if (raw == null || raw.isBlank()) {
            return AUTO;
        }
        try {
            return RecallMode.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(
                    "Invalid recall mode '" + raw + "'. Supported values: AUTO, FAST, DEEP"
            );
        }
    }
}
