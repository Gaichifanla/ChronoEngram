package com.jinjin.memory.infrastructure.persistence;

import com.jinjin.memory.domain.MemoryLayer;
import com.jinjin.memory.domain.MemoryLink;
import com.jinjin.memory.domain.MemoryLinkType;
import com.jinjin.memory.domain.MemoryNode;
import com.jinjin.memory.infrastructure.util.Json;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

public class JsonlMemoryGraphRepository implements MemoryGraphRepository {
    private final Path nodesFile;
    private final Path linksFile;
    private final Object ioLock = new Object();

    public JsonlMemoryGraphRepository(Path graphDir) {
        this.nodesFile = graphDir.resolve("nodes.jsonl");
        this.linksFile = graphDir.resolve("links.jsonl");
    }

    @Override
    public Optional<MemoryNode> findNodeByLayerAndLabel(String layer, String label) throws IOException {
        return loadNodes().stream()
                .filter(node -> node.layer().name().equals(layer) && node.label().equals(label))
                .findFirst();
    }

    @Override
    public void appendNode(MemoryNode node) throws IOException {
        appendNodes(List.of(node));
    }

    @Override
    public void appendNodes(List<MemoryNode> nodes) throws IOException {
        if (nodes == null || nodes.isEmpty()) {
            return;
        }
        synchronized (ioLock) {
            List<MemoryNode> existing = JsonlFileStore.readLines(nodesFile, this::nodeFromJson);
            Set<String> existingIds = new LinkedHashSet<>();
            Set<String> existingLayerLabels = new LinkedHashSet<>();
            for (MemoryNode n : existing) {
                existingIds.add(n.id());
                if (n.layer() != MemoryLayer.TRACE) {
                    existingLayerLabels.add(n.layer().name() + ":" + n.label());
                }
            }
            List<MemoryNode> toAppend = new ArrayList<>();
            for (MemoryNode node : nodes) {
                if (existingIds.contains(node.id())) {
                    continue;
                }
                if (node.layer() != MemoryLayer.TRACE
                        && !existingLayerLabels.add(node.layer().name() + ":" + node.label())) {
                    continue;
                }
                existingIds.add(node.id());
                toAppend.add(node);
            }
            if (!toAppend.isEmpty()) {
                JsonlFileStore.appendLines(nodesFile, toAppend.stream().map(this::toJsonLine).toList());
            }
        }
    }

    @Override
    public void appendLink(MemoryLink link) throws IOException {
        appendLinks(List.of(link));
    }

    @Override
    public void appendLinks(List<MemoryLink> links) throws IOException {
        if (links == null || links.isEmpty()) {
            return;
        }
        synchronized (ioLock) {
            List<MemoryLink> existing = JsonlFileStore.readLines(linksFile, this::linkFromJson);
            Set<String> existingKeys = new LinkedHashSet<>();
            for (MemoryLink l : existing) {
                existingKeys.add(l.fromNodeId() + "->" + l.toNodeId() + ":" + l.type().name());
            }
            List<MemoryLink> toAppend = new ArrayList<>();
            for (MemoryLink link : links) {
                String key = link.fromNodeId() + "->" + link.toNodeId() + ":" + link.type().name();
                if (existingKeys.add(key)) {
                    toAppend.add(link);
                }
            }
            if (!toAppend.isEmpty()) {
                JsonlFileStore.appendLines(linksFile, toAppend.stream().map(this::toJsonLine).toList());
            }
        }
    }

    @Override
    public List<MemoryNode> loadNodes() throws IOException {
        synchronized (ioLock) {
            return JsonlFileStore.readLines(nodesFile, this::nodeFromJson);
        }
    }

    @Override
    public void clear() throws IOException {
        synchronized (ioLock) {
            JsonlFileStore.clear(nodesFile);
            JsonlFileStore.clear(linksFile);
        }
    }

    @Override
    public List<MemoryLink> loadLinks() throws IOException {
        synchronized (ioLock) {
            return JsonlFileStore.readLines(linksFile, this::linkFromJson);
        }
    }

    @Override
    public void deleteTraceNode(String eventId) throws IOException {
        if (eventId == null || eventId.isBlank()) {
            return;
        }
        synchronized (ioLock) {
            List<MemoryNode> existingNodes = JsonlFileStore.readLines(nodesFile, this::nodeFromJson);
            List<MemoryNode> remainingNodes = existingNodes.stream()
                    .filter(node -> !(node.layer() == MemoryLayer.TRACE && eventId.equals(node.id())))
                    .toList();
            if (remainingNodes.size() != existingNodes.size()) {
                JsonlFileStore.writeLines(nodesFile, remainingNodes.stream().map(this::toJsonLine).toList());
            }
            List<MemoryLink> existingLinks = JsonlFileStore.readLines(linksFile, this::linkFromJson);
            List<MemoryLink> remainingLinks = existingLinks.stream()
                    .filter(link -> !eventId.equals(link.fromNodeId()) && !eventId.equals(link.toNodeId()))
                    .toList();
            if (remainingLinks.size() != existingLinks.size()) {
                JsonlFileStore.writeLines(linksFile, remainingLinks.stream().map(this::toJsonLine).toList());
            }
        }
    }

    private String toJsonLine(MemoryNode node) {
        return "{" +
                "\"id\":\"" + Json.escape(node.id()) + "\"," +
                "\"layer\":\"" + node.layer() + "\"," +
                "\"label\":\"" + Json.escape(node.label()) + "\"," +
                "\"summary\":\"" + Json.escape(node.summary()) + "\"," +
                "\"content\":\"" + Json.escape(node.content()) + "\"," +
                "\"keywords\":" + Json.writeArray(node.keywords()) + "," +
                "\"entities\":" + Json.writeArray(node.entities()) + "," +
                "\"confidence\":" + node.confidence() + "," +
                "\"importance\":" + node.importance() + "," +
                "\"createdAt\":\"" + node.createdAt() + "\"," +
                "\"updatedAt\":\"" + node.updatedAt() + "\"," +
                "\"lastActivatedAt\":\"" + node.lastActivatedAt() + "\"," +
                "\"activationCount\":" + node.activationCount() +
                "}";
    }

    private String toJsonLine(MemoryLink link) {
        return "{" +
                "\"id\":\"" + Json.escape(link.id()) + "\"," +
                "\"fromNodeId\":\"" + Json.escape(link.fromNodeId()) + "\"," +
                "\"toNodeId\":\"" + Json.escape(link.toNodeId()) + "\"," +
                "\"type\":\"" + link.type() + "\"," +
                "\"weight\":" + link.weight() + "," +
                "\"confidence\":" + link.confidence() + "," +
                "\"createdAt\":\"" + link.createdAt() + "\"," +
                "\"updatedAt\":\"" + link.updatedAt() + "\"" +
                "}";
    }

    private MemoryNode nodeFromJson(String json) {
        return new MemoryNode(
                Json.readString(json, "id"),
                MemoryLayer.valueOf(Json.readString(json, "layer")),
                Json.readString(json, "label"),
                Json.readString(json, "summary"),
                Json.readString(json, "content"),
                Json.readArray(json, "keywords"),
                Json.readArray(json, "entities"),
                Json.readDouble(json, "confidence", 1.0),
                Json.readInt(json, "importance", 0),
                Instant.parse(Json.readString(json, "createdAt")),
                Instant.parse(Json.readString(json, "updatedAt")),
                Instant.parse(Json.readString(json, "lastActivatedAt")),
                Json.readLong(json, "activationCount", 0)
        );
    }

    private MemoryLink linkFromJson(String json) {
        return new MemoryLink(
                Json.readString(json, "id"),
                Json.readString(json, "fromNodeId"),
                Json.readString(json, "toNodeId"),
                MemoryLinkType.valueOf(Json.readString(json, "type")),
                Json.readDouble(json, "weight", 1.0),
                Json.readDouble(json, "confidence", 1.0),
                Instant.parse(Json.readString(json, "createdAt")),
                Instant.parse(Json.readString(json, "updatedAt"))
        );
    }
}
