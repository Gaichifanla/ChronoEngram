package com.jinjin.memory.infrastructure.search;

import com.jinjin.memory.domain.ContextPack;
import com.jinjin.memory.domain.EventType;
import com.jinjin.memory.domain.MemoryEvent;
import com.jinjin.memory.domain.RecallRequest;
import com.jinjin.memory.domain.SelectedMemory;
import com.jinjin.memory.domain.TemporalPrecision;
import com.jinjin.memory.domain.TemporalRange;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ContextPackSelectorTest {

    private final ContextPackSelector selector = new ContextPackSelector();

    @Test
    void promotesLatestCorrectionAboveSupersededObservation() {
        MemoryEvent oldObs = event("e1", "张三离职", EventType.OBSERVATION,
                "张三上周一离职，我今天才知道。", Instant.parse("2026-11-29T01:00:00Z"));
        MemoryEvent correction = event("e2", "张三离职", EventType.CORRECTION,
                "更正：张三实际离职日期是2026年11月18日。", Instant.parse("2026-11-29T03:00:00Z"));

        // Even if oldObs ranks higher lexically, correction must be promoted to #1 and oldObs marked superseded.
        ContextPack pack = selector.select(
                RecallRequest.of("张三离职", 5, 1500),
                List.of(oldObs, correction),
                List.of(),
                List.of(),
                Map.of("张三离职", List.of(oldObs, correction))
        );

        assertFalse(pack.abstained());
        assertEquals(2, pack.selectedMemories().size());

        SelectedMemory first = pack.selectedMemories().get(0);
        SelectedMemory second = pack.selectedMemories().get(1);
        assertEquals("e2", first.eventId());
        assertFalse(first.isSuperseded());

        assertEquals("e1", second.eventId());
        assertTrue(second.isSuperseded());
        assertEquals("e2", second.supersededByEventId());
        assertEquals(correction.content(), second.latestCorrectionContent());
    }

    @Test
    void injectsCorrectionEvenWhenOnlyOldEventWasRecalled() {
        MemoryEvent oldObs = event("e1", "张三离职", EventType.OBSERVATION,
                "张三上周一离职，我今天才知道。", Instant.parse("2026-11-29T01:00:00Z"));
        MemoryEvent correction = event("e2", "张三离职", EventType.CORRECTION,
                "更正：日期是2026年11月18日。", Instant.parse("2026-11-29T03:00:00Z"));

        ContextPack pack = selector.select(
                RecallRequest.of("张三离职", 5, 1500),
                List.of(oldObs),
                List.of(),
                List.of(),
                Map.of("张三离职", List.of(oldObs, correction))
        );

        assertEquals("e2", pack.selectedMemories().getFirst().eventId());
        assertTrue(pack.selectedMemories().get(1).isSuperseded());
    }

    @Test
    void enforcesMaxTokenBudgetAndDeduplicates() {
        MemoryEvent m1 = event("e1", "项目上线", EventType.OBSERVATION,
                "支付系统一期项目上线计划定在周五晚上十点执行灰度发布。", Instant.parse("2026-11-29T01:00:00Z"));
        MemoryEvent m1Dup = event("e1-dup", "项目上线", EventType.OBSERVATION,
                "支付系统一期项目上线计划定在周五晚上十点执行灰度发布。", Instant.parse("2026-11-29T01:05:00Z"));
        MemoryEvent m2 = event("e2", "项目上线", EventType.OBSERVATION,
                "支付系统一期项目上线前需要完成全链路压测与回滚预案演练。", Instant.parse("2026-11-29T02:00:00Z"));

        // Tight budget (~90 tokens) allows only 1 entry
        ContextPack pack = selector.select(
                RecallRequest.of("支付系统项目上线", 5, 90),
                List.of(m1, m1Dup, m2),
                List.of(),
                List.of(),
                Map.of()
        );

        assertFalse(pack.abstained());
        assertEquals(1, pack.selectedMemories().size());
        assertTrue(pack.truncated());
        assertTrue(pack.totalEstimatedTokens() <= 90);
    }

    @Test
    void abstainsWhenNoSufficientEvidence() {
        MemoryEvent unrelated = event("e1", "买菜", EventType.OBSERVATION,
                "今天去超市买了苹果和牛奶。", Instant.parse("2026-11-29T01:00:00Z"));

        ContextPack pack = selector.select(
                RecallRequest.of("量子力学薛定谔方程", 5, 1500),
                List.of(unrelated),
                List.of(new ContextPackSelector.VectorCandidate(unrelated, 0.20)),
                List.of(),
                Map.of()
        );

        assertTrue(pack.abstained());
        assertTrue(pack.selectedMemories().isEmpty());
        assertEquals(0, pack.totalEstimatedTokens());
    }

    @Test
    void correctionBoostInOneTopicDoesNotHijackExactMatchInAnotherTopic() {
        MemoryEvent chronoArch = eventWithEntities("e-chrono", "ChronoEngram架构", EventType.OBSERVATION,
                "ChronoEngram项目采用PostgreSQL16和pgvector，MCP做成了独立解耦模块。",
                List.of("ChronoEngram", "PostgreSQL", "pgvector", "MCP"),
                Instant.parse("2026-12-20T01:00:00Z"));
        MemoryEvent orderObs = eventWithEntities("e-order-1", "订单服务迁移", EventType.OBSERVATION,
                "我打算2026年12月20日把订单服务从MySQL迁到PostgreSQL，主要担心双写一致性。",
                List.of("订单服务", "MySQL", "PostgreSQL"),
                Instant.parse("2026-12-20T02:00:00Z"));
        MemoryEvent orderCorr = eventWithEntities("e-order-2", "订单服务迁移", EventType.CORRECTION,
                "订单服务迁移推迟到2027年1月15日，双写方案改为CDC同步。",
                List.of("订单服务", "PostgreSQL", "CDC"),
                Instant.parse("2026-12-20T03:00:00Z"));

        // Even when associative spreading pulls orderObs & orderCorr via shared PostgreSQL,
        // chronoArch (rank #1 associative + rank #1 lexical) must stay #1.
        ContextPack pack = selector.select(
                RecallRequest.of("ChronoEngram数据库和MCP架构", 3, 1500),
                List.of(
                        new ContextPackSelector.AssociativeCandidate(chronoArch, 0.85, "assoc#1", List.of("ChronoEngram", "MCP")),
                        new ContextPackSelector.AssociativeCandidate(orderObs, 0.25, "assoc#2", List.of("PostgreSQL")),
                        new ContextPackSelector.AssociativeCandidate(orderCorr, 0.22, "assoc#3", List.of("PostgreSQL"))
                ),
                List.of(chronoArch),
                List.of(),
                List.of(),
                Map.of("订单服务迁移", List.of(orderObs, orderCorr))
        );

        assertFalse(pack.abstained());
        assertEquals("e-chrono", pack.selectedMemories().getFirst().eventId(),
                "CORRECTION boost on an unrelated topic must not hijack an exact-match rank #1 memory");
    }

    @Test
    void preservesSameContentWithDifferentEntitiesInContextPack() {
        MemoryEvent roomA = eventWithEntities("e-a", "日常巡检", EventType.OBSERVATION,
                "今天完成巡检。", List.of("甲机房"), Instant.parse("2026-12-20T09:00:00Z"));
        MemoryEvent roomB = eventWithEntities("e-b", "日常巡检", EventType.OBSERVATION,
                "今天完成巡检。", List.of("乙机房"), Instant.parse("2026-12-20T09:01:00Z"));

        ContextPack pack = selector.select(
                RecallRequest.of("日常巡检", 5, 1500),
                List.of(roomA, roomB),
                List.of(),
                List.of(),
                Map.of()
        );

        assertEquals(2, pack.selectedMemories().size(),
                "Memories with identical content but distinct entities must both be retained");
    }

    @Test
    void preservesCrossDateIdenticalEventsWithSameEntityWhileDeduplicatingSameDayDuplicates() {
        MemoryEvent dec20 = eventWithEntities("e-dec20", "日常巡检", EventType.OBSERVATION,
                "今天完成巡检。", List.of("甲机房"), Instant.parse("2026-12-20T09:00:00Z"));
        MemoryEvent dec20Dup = eventWithEntities("e-dec20-dup", "日常巡检", EventType.OBSERVATION,
                "今天完成巡检。", List.of("甲机房"), Instant.parse("2026-12-20T09:05:00Z"));
        MemoryEvent dec21 = eventWithEntities("e-dec21", "日常巡检", EventType.OBSERVATION,
                "今天完成巡检。", List.of("甲机房"), Instant.parse("2026-12-21T09:00:00Z"));

        ContextPack pack = selector.select(
                RecallRequest.of("日常巡检", 5, 1500),
                List.of(dec20, dec20Dup, dec21),
                List.of(),
                List.of(),
                Map.of()
        );

        assertFalse(pack.abstained());
        List<String> ids = pack.selectedMemories().stream().map(m -> m.eventId()).toList();
        assertEquals(2, ids.size(), "Cross-date inspections must both be recalled while same-day duplicate collapses");
        assertTrue(ids.contains("e-dec20"));
        assertTrue(ids.contains("e-dec21"));
    }

    private static MemoryEvent event(String id, String topic, EventType type, String content, Instant learnedAt) {
        return eventWithEntities(id, topic, type, content, List.of(), learnedAt);
    }

    private static MemoryEvent eventWithEntities(
            String id,
            String topic,
            EventType type,
            String content,
            List<String> entities,
            Instant learnedAt
    ) {
        return new MemoryEvent(
                id,
                topic,
                type,
                content,
                content,
                List.of(),
                entities,
                "",
                "",
                "",
                List.of(),
                TemporalRange.point(learnedAt, TemporalPrecision.EXACT, "", 0.9),
                learnedAt,
                "user",
                0.9,
                false
        );
    }
}
