package com.jinjin.memory.infrastructure.persistence;

import com.jinjin.memory.domain.MemoryLayer;
import com.jinjin.memory.domain.MemoryLink;
import com.jinjin.memory.domain.MemoryNode;

import java.io.IOException;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

public interface MemoryGraphRepository {
    Optional<MemoryNode> findNodeByLayerAndLabel(String layer, String label) throws IOException;

    void appendNode(MemoryNode node) throws IOException;

    void appendNodes(List<MemoryNode> nodes) throws IOException;

    void appendLink(MemoryLink link) throws IOException;

    void appendLinks(List<MemoryLink> links) throws IOException;

    List<MemoryNode> loadNodes() throws IOException;

    List<MemoryLink> loadLinks() throws IOException;

    void clear() throws IOException;

    default Set<String> findExistingTraceIds(Collection<String> eventIds) throws IOException {
        if (eventIds == null || eventIds.isEmpty()) {
            return Set.of();
        }
        Set<String> wanted = new LinkedHashSet<>(eventIds);
        Set<String> found = new LinkedHashSet<>();
        for (MemoryNode node : loadNodes()) {
            if (node.layer() == MemoryLayer.TRACE && wanted.contains(node.id())) {
                found.add(node.id());
            }
        }
        return found;
    }

    default void deleteTraceNode(String eventId) throws IOException {
    }
}
