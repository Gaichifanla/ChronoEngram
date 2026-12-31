package com.jinjin.memory.infrastructure.persistence;

import com.jinjin.memory.domain.MemoryLayer;
import com.jinjin.memory.domain.MemoryLink;
import com.jinjin.memory.domain.MemoryNode;

import java.io.IOException;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

public interface MemoryGraphRepository {
    Optional<MemoryNode> findNodeByLayerAndLabel(String layer, String label) throws IOException;

    void appendNode(MemoryNode node) throws IOException;

    void appendNodes(List<MemoryNode> nodes) throws IOException;

    void appendLink(MemoryLink link) throws IOException;

    void appendLinks(List<MemoryLink> links) throws IOException;

    /**
     * Atomically writes graph nodes and links (single transaction on SQL backends).
     */
    default void appendNodesAndLinks(List<MemoryNode> nodes, List<MemoryLink> links) throws IOException {
        appendNodes(nodes);
        appendLinks(links);
    }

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

    /**
     * Returns TRACE event IDs that are completely indexed (both TRACE node AND at least one outgoing link exist).
     * Partial writes where nodes landed but links failed are NOT reported as complete so recovery heals them.
     */
    default Set<String> findCompleteTraceIds(Collection<String> eventIds) throws IOException {
        if (eventIds == null || eventIds.isEmpty()) {
            return Set.of();
        }
        Set<String> existingTraces = findExistingTraceIds(eventIds);
        if (existingTraces.isEmpty()) {
            return Set.of();
        }
        Set<String> complete = new LinkedHashSet<>();
        for (MemoryLink link : loadLinks()) {
            if (existingTraces.contains(link.fromNodeId())) {
                complete.add(link.fromNodeId());
            }
        }
        return complete;
    }

    /**
     * Targeted batch lookup for non-TRACE nodes keyed by "LAYER:label" to avoid full-graph scans on write.
     */
    default Map<String, MemoryNode> findNodesByLayerAndLabels(Map<MemoryLayer, Set<String>> labelsByLayer) throws IOException {
        if (labelsByLayer == null || labelsByLayer.isEmpty()) {
            return Map.of();
        }
        Map<String, MemoryNode> result = new LinkedHashMap<>();
        for (MemoryNode node : loadNodes()) {
            Set<String> labels = labelsByLayer.get(node.layer());
            if (labels != null && labels.contains(node.label())) {
                result.putIfAbsent(node.layer().name() + ":" + node.label(), node);
            }
        }
        return result;
    }

    default void deleteTraceNode(String eventId) throws IOException {
    }
}
