package com.jinjin.memory.application;

import com.jinjin.memory.domain.MemoryLayer;
import com.jinjin.memory.domain.MemoryLink;
import com.jinjin.memory.domain.MemoryLinkType;
import com.jinjin.memory.domain.MemoryNode;
import com.jinjin.memory.domain.MemoryEvent;
import com.jinjin.memory.infrastructure.persistence.MemoryGraphRepository;
import com.jinjin.memory.infrastructure.util.SnowflakeIdGenerator;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class MemoryIndexer {
    private static final List<String> DEFAULT_SCHEMAS = List.of("学习", "工作", "生活", "健康", "财务", "人际");
    private static final Pattern ABOUT_PATTERN = Pattern.compile("关于([^，。,.]{2,16})的");

    private final MemoryGraphRepository repository;
    private final SnowflakeIdGenerator idGenerator;

    public MemoryIndexer(MemoryGraphRepository repository) {
        this.repository = repository;
        this.idGenerator = SnowflakeIdGenerator.defaultGenerator();
    }

    public void index(MemoryEvent record) throws IOException {
        if (record == null) {
            return;
        }
        index(List.of(record));
    }

    public void forgetEvent(String eventId) throws IOException {
        synchronized (this) {
            repository.deleteTraceNode(eventId);
        }
    }

    public interface ProgressListener {
        void onProgress(int done, int total);
    }

    public void rebuild(List<MemoryEvent> records) throws IOException {
        rebuild(records, null);
    }

    public synchronized void rebuild(List<MemoryEvent> records, ProgressListener listener) throws IOException {
        repository.clear();
        int batchSize = 200;
        int total = records.size();
        for (int offset = 0; offset < total; offset += batchSize) {
            int end = Math.min(offset + batchSize, total);
            index(records.subList(offset, end));
            if (listener != null) {
                listener.onProgress(end, total);
            }
        }
    }

    public void index(List<MemoryEvent> records) throws IOException {
        indexMissing(records);
    }

    /**
     * Returns IDs of active events that are missing a TRACE node OR have fewer outgoing DERIVED_FROM links
     * than expected for their concept + entity set (detects partial link corruption such as 1 of 2 links deleted).
     */
    public Set<String> findIncompleteIds(List<MemoryEvent> records) throws IOException {
        if (records == null || records.isEmpty()) {
            return Set.of();
        }
        List<MemoryEvent> active = new ArrayList<>();
        List<String> activeIds = new ArrayList<>();
        for (MemoryEvent record : records) {
            if (record != null && !record.deleted() && record.id() != null && !record.id().isBlank()) {
                active.add(record);
                activeIds.add(record.id());
            }
        }
        if (active.isEmpty()) {
            return Set.of();
        }
        Set<String> existingTraceIds = repository.findExistingTraceIds(activeIds);
        Map<String, Integer> outgoingCounts = repository.countOutgoingDerivedLinks(activeIds);
        Set<String> incomplete = new LinkedHashSet<>();
        for (MemoryEvent record : active) {
            int expected = expectedDerivedLinkCount(record);
            int actual = outgoingCounts.getOrDefault(record.id(), 0);
            if (!existingTraceIds.contains(record.id()) || actual < expected) {
                incomplete.add(record.id());
            }
        }
        return incomplete;
    }

    /**
     * Queries the underlying graph repository for active event IDs suspected of missing or partially damaged
     * graph entries (used by post-watermark maintenance / Major consolidation).
     */
    public List<String> findSuspectIncompleteEventIds(int limit) throws IOException {
        return repository.findSuspectIncompleteGraphEventIds(limit);
    }

    int expectedDerivedLinkCount(MemoryEvent record) {
        String concept = normalizeLabel(conceptLabel(record));
        Set<String> targets = new LinkedHashSet<>();
        targets.add(concept);
        if (record.entities() != null) {
            for (String entity : record.entities()) {
                String normalized = normalizeLabel(entity);
                if (!normalized.equals(concept)) {
                    targets.add(normalized);
                }
            }
        }
        return targets.size();
    }

    /**
     * Idempotently indexes active events that do not yet have BOTH a TRACE node and their full set of
     * outgoing DERIVED_FROM links. Uses targeted batch node lookups (O(k) w.r.t. batch size, avoiding
     * full-graph scans) and commits nodes + links atomically via {@link MemoryGraphRepository#appendNodesAndLinks}.
     * Partial writes or partial edge corruption (e.g. 1 of 2 links deleted) are automatically detected and repaired.
     */
    public synchronized int indexMissing(List<MemoryEvent> records) throws IOException {
        if (records == null || records.isEmpty()) {
            return 0;
        }
        List<MemoryEvent> active = new ArrayList<>();
        List<String> activeIds = new ArrayList<>();
        for (MemoryEvent record : records) {
            if (record != null && !record.deleted() && record.id() != null && !record.id().isBlank()) {
                active.add(record);
                activeIds.add(record.id());
            }
        }
        if (active.isEmpty()) {
            return 0;
        }

        Set<String> existingTraceIds = new LinkedHashSet<>(repository.findExistingTraceIds(activeIds));
        Map<String, Integer> outgoingCounts = repository.countOutgoingDerivedLinks(activeIds);
        List<MemoryEvent> missing = active.stream()
                .filter(record -> !existingTraceIds.contains(record.id())
                        || outgoingCounts.getOrDefault(record.id(), 0) < expectedDerivedLinkCount(record))
                .toList();
        if (missing.isEmpty()) {
            return 0;
        }

        // Targeted lookup of ONLY the needed upper-layer semantic nodes
        Map<MemoryLayer, Set<String>> neededLabelsByLayer = new LinkedHashMap<>();
        for (MemoryEvent record : missing) {
            neededLabelsByLayer.computeIfAbsent(MemoryLayer.SCHEMA, ignored -> new LinkedHashSet<>())
                    .add(normalizeLabel(schemaLabel(record)));
            neededLabelsByLayer.computeIfAbsent(MemoryLayer.THEME, ignored -> new LinkedHashSet<>())
                    .add(normalizeLabel(themeLabel(record)));
            String concept = normalizeLabel(conceptLabel(record));
            Set<String> concepts = neededLabelsByLayer.computeIfAbsent(MemoryLayer.CONCEPT, ignored -> new LinkedHashSet<>());
            concepts.add(concept);
            for (String entity : record.entities()) {
                concepts.add(normalizeLabel(entity));
            }
        }

        Map<String, MemoryNode> nodeCache = new LinkedHashMap<>(
                repository.findNodesByLayerAndLabels(neededLabelsByLayer)
        );
        Set<String> batchLinkKeys = new LinkedHashSet<>();

        List<MemoryNode> newNodes = new ArrayList<>();
        List<MemoryLink> newLinks = new ArrayList<>();
        int indexedCount = 0;
        Set<String> processedInBatch = new LinkedHashSet<>();
        for (MemoryEvent record : missing) {
            if (!processedInBatch.add(record.id())) {
                continue;
            }
            Instant now = Instant.now();
            MemoryNode trace = traceNode(record, now);
            if (existingTraceIds.add(record.id())) {
                newNodes.add(trace);
            }
            indexedCount++;

            MemoryNode schema = ensureNode(nodeCache, newNodes, MemoryLayer.SCHEMA, schemaLabel(record), now);
            MemoryNode theme = ensureNode(nodeCache, newNodes, MemoryLayer.THEME, themeLabel(record), now);
            MemoryNode concept = ensureNode(nodeCache, newNodes, MemoryLayer.CONCEPT, conceptLabel(record), now);

            addLinkIfAbsent(batchLinkKeys, newLinks, theme.id(), schema.id(), MemoryLinkType.PART_OF, 0.9, now);
            addLinkIfAbsent(batchLinkKeys, newLinks, concept.id(), theme.id(), MemoryLinkType.PART_OF, 0.9, now);
            addLinkIfAbsent(batchLinkKeys, newLinks, trace.id(), concept.id(), MemoryLinkType.DERIVED_FROM, 1.0, now);

            for (String entity : record.entities()) {
                if (!entity.equals(concept.label())) {
                    MemoryNode entityConcept = ensureNode(nodeCache, newNodes, MemoryLayer.CONCEPT, entity, now);
                    addLinkIfAbsent(batchLinkKeys, newLinks, concept.id(), entityConcept.id(), MemoryLinkType.RELATED, 0.55, now);
                    addLinkIfAbsent(batchLinkKeys, newLinks, trace.id(), entityConcept.id(), MemoryLinkType.DERIVED_FROM, 0.75, now);
                }
            }
        }

        repository.appendNodesAndLinks(newNodes, newLinks);
        return indexedCount;
    }

    private static String normalizeLabel(String label) {
        return label == null || label.isBlank() ? "未分类" : label.trim();
    }

    private void addLinkIfAbsent(
            Set<String> existingLinkKeys,
            List<MemoryLink> newLinks,
            String fromNodeId,
            String toNodeId,
            MemoryLinkType type,
            double weight,
            Instant now
    ) {
        if (existingLinkKeys.add(linkKey(fromNodeId, toNodeId, type))) {
            newLinks.add(link(fromNodeId, toNodeId, type, weight, now));
        }
    }

    private static String linkKey(String fromNodeId, String toNodeId, MemoryLinkType type) {
        return fromNodeId + "->" + toNodeId + ":" + type.name();
    }

    private MemoryNode ensureNode(
            Map<String, MemoryNode> nodeCache,
            List<MemoryNode> newNodes,
            MemoryLayer layer,
            String label,
            Instant now
    ) {
        String normalizedLabel = label == null || label.isBlank() ? "未分类" : label.trim();
        String key = key(layer, normalizedLabel);
        MemoryNode existing = nodeCache.get(key);
        if (existing != null) {
            return existing;
        }

        MemoryNode node = new MemoryNode(
                idGenerator.nextIdString(),
                layer,
                normalizedLabel,
                normalizedLabel,
                "",
                List.of(normalizedLabel),
                List.of(),
                0.8,
                0,
                now,
                now,
                now,
                1
        );
        nodeCache.put(key, node);
        newNodes.add(node);
        return node;
    }

    private MemoryNode traceNode(MemoryEvent record, Instant now) {
        return new MemoryNode(
                record.id(),
                MemoryLayer.TRACE,
                record.title(),
                record.title(),
                record.content(),
                keywords(record),
                record.entities(),
                1.0,
                0,
                record.learnedAt(),
                now,
                now,
                1
        );
    }

    private List<String> keywords(MemoryEvent record) {
        LinkedHashSet<String> values = new LinkedHashSet<>();
        values.addAll(record.tags());
        values.addAll(record.entities());
        values.add(record.title());
        return List.copyOf(values);
    }

    private String schemaLabel(MemoryEvent record) {
        if (record.schemaLabel() != null && !record.schemaLabel().isBlank()) {
            return record.schemaLabel();
        }
        String content = record.content();
        if (containsAny(content, "老师", "古诗", "学习", "课程", "课堂", "背诵", "读书")) {
            return "学习";
        }
        if (containsAny(content, "部署", "服务器", "数据库", "接口", "合同", "客户", "会议", "项目")) {
            return "工作";
        }
        if (containsAny(content, "运动", "睡眠", "感冒", "用药", "眼睛", "健康")) {
            return "健康";
        }
        if (containsAny(content, "记账", "付款", "报价", "预算", "财务")) {
            return "财务";
        }
        if (containsAny(content, "沟通", "朋友", "同事", "家人")) {
            return "人际";
        }
        return DEFAULT_SCHEMAS.get(2);
    }

    private String themeLabel(MemoryEvent record) {
        if (record.themeLabel() != null && !record.themeLabel().isBlank()) {
            return record.themeLabel();
        }
        if (!record.tags().isEmpty() && !"未分类".equals(record.tags().getFirst())) {
            return record.tags().getFirst();
        }
        String content = record.content();
        if (containsAny(content, "古诗", "登鹳雀楼", "王之涣")) {
            return "古诗";
        }
        if (containsAny(content, "生活常识", "饮水", "睡眠", "运动", "早餐")) {
            return "生活常识";
        }
        return "未分类";
    }

    private String conceptLabel(MemoryEvent record) {
        if (record.conceptLabel() != null && !record.conceptLabel().isBlank()) {
            return record.conceptLabel();
        }
        if (!record.entities().isEmpty()) {
            return record.entities().getFirst();
        }
        String content = record.content();
        if (content.contains("登鹳雀楼")) {
            return "登鹳雀楼";
        }
        Matcher aboutMatcher = ABOUT_PATTERN.matcher(content);
        if (aboutMatcher.find()) {
            return aboutMatcher.group(1).trim();
        }
        String title = record.title();
        int marker = title.indexOf('：');
        if (marker >= 0 && marker + 1 < title.length()) {
            return title.substring(marker + 1).replace("...", "").trim();
        }
        return title.replace("...", "").trim();
    }

    private boolean containsAny(String content, String... words) {
        for (String word : words) {
            if (content.contains(word)) {
                return true;
            }
        }
        return false;
    }

    private MemoryLink link(String fromNodeId, String toNodeId, MemoryLinkType type, double weight, Instant now) {
        return new MemoryLink(
                idGenerator.nextIdString(),
                fromNodeId,
                toNodeId,
                type,
                weight,
                0.85,
                now,
                now
        );
    }

    private String key(MemoryLayer layer, String label) {
        return layer.name() + ":" + label;
    }
}
