package com.jinjin.memory.domain;

import java.time.Instant;

/**
 * Summary report produced by a single Minor or Major associative consolidation pass.
 */
public record ConsolidationReport(
        String namespace,
        boolean major,
        int scannedEvents,
        int backfilledEvents,
        int temporalSynapsesUpserted,
        int correctionSynapsesUpserted,
        int recalibratedSynapses,
        int prunedSynapses,
        int orphanPostingsRemoved,
        boolean storageCompacted,
        Instant newWatermark,
        long elapsedMs
) {
    public String summary() {
        return String.format(
                "[%s] %s 巩固完成：扫描事件 %d（补建索引 %d），织入时序突触 %d，更正突触 %d，重算权重 %d，剪除冗余/Hub突触 %d，清理孤儿倒排 %d，存储压缩=%s，耗时 %dms",
                namespace,
                major ? "Major(全量)" : "Minor(增量)",
                scannedEvents,
                backfilledEvents,
                temporalSynapsesUpserted,
                correctionSynapsesUpserted,
                recalibratedSynapses,
                prunedSynapses,
                orphanPostingsRemoved,
                storageCompacted ? "是" : "否",
                elapsedMs
        );
    }
}
