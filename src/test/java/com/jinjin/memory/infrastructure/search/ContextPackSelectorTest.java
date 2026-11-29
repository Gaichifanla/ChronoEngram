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

    private static MemoryEvent event(String id, String topic, EventType type, String content, Instant learnedAt) {
        return new MemoryEvent(
                id,
                topic,
                type,
                content,
                content,
                List.of(),
                List.of(),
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
