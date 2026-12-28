package com.jinjin.memory.domain;

import java.time.Instant;

public record Synapse(
        String fromUnitId,
        String toUnitId,
        String relationKind,
        double weight,
        long coActivationCount,
        Instant lastStrengthenedAt
) {
    public static final String RELATION_CO_OCCUR = "CO_OCCUR";
    public static final String RELATION_TEMPORAL = "TEMPORAL";
    public static final String RELATION_CORRECTION = "CORRECTION";

    public Synapse {
        relationKind = (relationKind == null || relationKind.isBlank()) ? RELATION_CO_OCCUR : relationKind;
    }

    public Synapse(String fromUnitId, String toUnitId, double weight, long coActivationCount, Instant lastStrengthenedAt) {
        this(fromUnitId, toUnitId, RELATION_CO_OCCUR, weight, coActivationCount, lastStrengthenedAt);
    }
}
