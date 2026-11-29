package com.jinjin.memory.application;

import com.jinjin.memory.domain.EventRelationType;
import com.jinjin.memory.domain.EventType;
import com.jinjin.memory.domain.MemoryEvent;
import com.jinjin.memory.domain.MemoryEventRelation;
import com.jinjin.memory.domain.TemporalPrecision;
import com.jinjin.memory.domain.TemporalRange;
import com.jinjin.memory.infrastructure.persistence.MemoryTimelineRepository;
import com.jinjin.memory.infrastructure.temporal.EventTemporalParser;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

class TemporalAndTimelineTest {

    @Test
    void temporalParserSeparatesOccurredTimeFromLearnedTime() {
        ZoneId shanghai = ZoneId.of("Asia/Shanghai");
        EventTemporalParser parser = new EventTemporalParser(shanghai);
        // 2026-11-29 is Sunday -> last Monday is 2026-11-16
        Instant learnedAt = LocalDate.of(2026, 11, 29).atTime(15, 0).atZone(shanghai).toInstant();

        TemporalRange range = parser.parse("张三上周一离职，我今天才知道。", learnedAt);
        assertEquals(TemporalPrecision.DAY, range.precision());
        assertEquals("上周一", range.originalExpression());
        assertEquals(LocalDate.of(2026, 11, 16), range.start().atZone(shanghai).toLocalDate());
    }

    @Test
    void topicKeyResolverUnifiesObservationConfirmationAndCorrection() {
        TopicKeyResolver resolver = new TopicKeyResolver();
        MemoryEvent first = sampleEvent("1", EventType.OBSERVATION, "张三上周一离职，我今天才知道。", Instant.parse("2026-11-29T01:00:00Z"));
        MemoryEvent confirm = sampleEvent("2", EventType.CONFIRMATION, "HR今天确认张三已经离职。", Instant.parse("2026-11-29T02:00:00Z"));
        MemoryEvent correct = sampleEvent("3", EventType.CORRECTION, "更正：张三实际离职日期是2026年11月18日。", Instant.parse("2026-11-29T03:00:00Z"));

        String key1 = resolver.resolve(first);
        String key2 = resolver.resolve(confirm);
        String key3 = resolver.resolve(correct);

        assertEquals("张三离职", key1);
        assertEquals(key1, key2);
        assertEquals(key1, key3);
    }

    @Test
    void timelineIndexerChainsIncrementalCorrections() throws IOException {
        List<MemoryEventRelation> stored = new ArrayList<>();
        MemoryTimelineRepository inMemoryRepo = new MemoryTimelineRepository() {
            @Override
            public List<MemoryEventRelation> loadRelations() {
                return List.copyOf(stored);
            }

            @Override
            public void append(MemoryEventRelation relation) {
                stored.add(relation);
            }

            @Override
            public void replaceAll(List<MemoryEventRelation> relations) {
                stored.clear();
                stored.addAll(relations);
            }
        };

        MemoryTimelineIndexer indexer = new MemoryTimelineIndexer(inMemoryRepo);
        MemoryEvent obs = sampleEvent("1", EventType.OBSERVATION, "张三离职", Instant.parse("2026-11-29T01:00:00Z")).withTopicKey("张三离职");
        MemoryEvent corr = sampleEvent("2", EventType.CORRECTION, "更正张三离职时间", Instant.parse("2026-11-29T02:00:00Z")).withTopicKey("张三离职");

        indexer.index(obs, Optional.empty());
        assertTrue(stored.isEmpty());

        indexer.index(corr, Optional.of(obs));
        assertEquals(1, stored.size());
        assertEquals("1", stored.getFirst().fromEventId());
        assertEquals("2", stored.getFirst().toEventId());
        assertEquals(EventRelationType.CORRECTS, stored.getFirst().type());
    }

    private static MemoryEvent sampleEvent(String id, EventType type, String content, Instant learnedAt) {
        return new MemoryEvent(
                id,
                "",
                type,
                content,
                content,
                List.of(),
                List.of("张三"),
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
