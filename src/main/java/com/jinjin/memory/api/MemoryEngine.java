package com.jinjin.memory.api;

import com.jinjin.memory.domain.AddMemoryRequest;
import com.jinjin.memory.domain.ContextPack;
import com.jinjin.memory.domain.MemoryEvent;
import com.jinjin.memory.domain.MemoryEventRelation;
import com.jinjin.memory.domain.MemoryStats;
import com.jinjin.memory.domain.RecallRequest;
import com.jinjin.memory.domain.TimelineEntry;

import java.io.IOException;
import java.util.List;
import java.util.Optional;

/**
 * Primary public API facade for ChronoEngram.
 * Contains only core external-memory capabilities (no CLI seeding or benchmark utilities).
 */
public interface MemoryEngine {
    /** Append a new immutable bi-temporal memory event from plain text. */
    default MemoryEvent add(String content) throws IOException {
        return add(AddMemoryRequest.of(content));
    }

    /** Append a new immutable bi-temporal memory event with optional caller-supplied hints. */
    MemoryEvent add(AddMemoryRequest request) throws IOException;

    /** Recall top-K relevant memories under token budget with correction promotion and abstention. */
    ContextPack selectContext(RecallRequest request) throws IOException;

    /** Retrieve the chronological cognitive timeline for a topic or keyword. */
    List<TimelineEntry> timeline(String topic) throws IOException;

    /** Return directed cognitive relations (pointers) between memory events. */
    List<MemoryEventRelation> relations() throws IOException;

    /** List the most recently learned active memories. */
    List<MemoryEvent> recent(int limit) throws IOException;

    /** Find an active memory event by ID prefix. */
    Optional<MemoryEvent> findByPrefix(String idPrefix) throws IOException;

    /** Soft-delete an active memory event by ID prefix. */
    boolean deleteByPrefix(String idPrefix) throws IOException;

    /** Return storage, graph, and index statistics. */
    MemoryStats stats() throws IOException;
}
