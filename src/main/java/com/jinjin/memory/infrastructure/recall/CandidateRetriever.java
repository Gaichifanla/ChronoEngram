package com.jinjin.memory.infrastructure.recall;

import java.io.IOException;
import java.util.List;

/**
 * SPI for pluggable recall channels (e.g. pg_trgm, pgvector HNSW, tstzrange, in-memory fallback).
 */
public interface CandidateRetriever {
    String name();

    RecallChannel channel();

    List<RetrievedCandidate> retrieve(RecallContext context) throws IOException;
}
