package com.jinjin.memory.domain;

/**
 * Unified isolation scope for primary events and all derived indexes (associative, graph, timeline, compaction state).
 *
 * When {@code userId} and {@code agentId} are both {@code "default"}, {@link #derivedNamespace()} equals
 * {@code namespace} for 100% backward compatibility with existing single-tenant datasets.
 * When multiple users or agents share a namespace, {@link #derivedNamespace()} physically isolates every
 * derived index table and watermark per (namespace, userId, agentId) so one user's rebuild or compaction
 * never affects another user's derived indexes.
 */
public record MemoryScope(String namespace, String userId, String agentId) {
    public static final String DEFAULT_VALUE = "default";

    public MemoryScope {
        namespace = normalize(namespace);
        userId = normalize(userId);
        agentId = normalize(agentId);
    }

    public static MemoryScope ofNamespace(String namespace) {
        return new MemoryScope(namespace, DEFAULT_VALUE, DEFAULT_VALUE);
    }

    public String derivedNamespace() {
        if (DEFAULT_VALUE.equals(userId) && DEFAULT_VALUE.equals(agentId)) {
            return namespace;
        }
        return namespace + "::u:" + userId + "::a:" + agentId;
    }

    private static String normalize(String value) {
        return (value == null || value.isBlank()) ? DEFAULT_VALUE : value.trim();
    }
}
