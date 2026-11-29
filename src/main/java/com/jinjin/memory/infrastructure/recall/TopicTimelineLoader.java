package com.jinjin.memory.infrastructure.recall;

import com.jinjin.memory.domain.MemoryEvent;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Loads all events belonging to a set of topicKeys so the recall pipeline can detect superseding corrections.
 */
@FunctionalInterface
public interface TopicTimelineLoader {
    Map<String, List<MemoryEvent>> loadTimelines(Set<String> topicKeys) throws IOException;
}
