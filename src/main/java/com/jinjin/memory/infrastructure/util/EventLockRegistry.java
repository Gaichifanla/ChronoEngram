package com.jinjin.memory.infrastructure.util;

/**
 * Process-local striped lock table keyed by eventId so foreground writes, repairs,
 * deletes, and background consolidation coordinate cleanly inside a single JVM.
 * Cross-JVM consistency is enforced in PostgreSQL via row locks and unique constraints.
 */
public final class EventLockRegistry {
    private static final int STRIPES = 256;
    private static final Object[] LOCKS = createLocks();

    private EventLockRegistry() {
    }

    public static Object lockFor(String eventId) {
        if (eventId == null || eventId.isEmpty()) {
            return LOCKS[0];
        }
        return LOCKS[Math.floorMod(eventId.hashCode(), LOCKS.length)];
    }

    private static Object[] createLocks() {
        Object[] locks = new Object[STRIPES];
        for (int i = 0; i < locks.length; i++) {
            locks[i] = new Object();
        }
        return locks;
    }
}
