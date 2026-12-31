package com.jinjin.memory.infrastructure.util;

import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * Process-local concurrency coordinator:
 * - Striped per-event locks serialize foreground writes, repairs, deletes, and background consolidation
 *   for the same eventId inside a JVM.
 * - A process-level maintenance ReadWriteLock allows normal adds/deletes/repairs to run concurrently
 *   (readLock) while strictly serializing full index rebuilds (writeLock) against deletes/adds on JSONL.
 * Cross-JVM consistency is enforced in PostgreSQL via row locks and unique constraints.
 */
public final class EventLockRegistry {
    private static final int STRIPES = 256;
    private static final Object[] LOCKS = createLocks();
    private static final ReentrantReadWriteLock MAINTENANCE_LOCK = new ReentrantReadWriteLock();

    private EventLockRegistry() {
    }

    public static Object lockFor(String eventId) {
        if (eventId == null || eventId.isEmpty()) {
            return LOCKS[0];
        }
        return LOCKS[Math.floorMod(eventId.hashCode(), LOCKS.length)];
    }

    public static Lock maintenanceReadLock() {
        return MAINTENANCE_LOCK.readLock();
    }

    public static Lock maintenanceWriteLock() {
        return MAINTENANCE_LOCK.writeLock();
    }

    private static Object[] createLocks() {
        Object[] locks = new Object[STRIPES];
        for (int i = 0; i < locks.length; i++) {
            locks[i] = new Object();
        }
        return locks;
    }
}
