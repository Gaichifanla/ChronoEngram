package com.jinjin.memory.infrastructure.recall;

import com.jinjin.memory.domain.RecallRequest;
import com.jinjin.memory.infrastructure.semantic.SemanticUnderstanding;

import java.util.Optional;

public record RecallContext(
        RecallRequest request,
        int candidateLimit,
        Optional<SemanticUnderstanding> understanding
) {
}
