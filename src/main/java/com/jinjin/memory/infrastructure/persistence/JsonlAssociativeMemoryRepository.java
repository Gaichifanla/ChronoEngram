package com.jinjin.memory.infrastructure.persistence;

import com.jinjin.memory.domain.AssociativeMemoryStats;
import com.jinjin.memory.domain.MemoryUnit;
import com.jinjin.memory.domain.MemoryUnitType;
import com.jinjin.memory.domain.Synapse;
import com.jinjin.memory.infrastructure.util.Json;
import com.jinjin.memory.infrastructure.util.TextNormalizer;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Append-only JSONL repository backed by in-memory inverted posting and directed adjacency indexes.
 * Eliminates full-file rewrites on incremental add and full-table engram scans on recall.
 */
public class JsonlAssociativeMemoryRepository implements AssociativeMemoryRepository {
    private final Path unitsFile;
    private final Path synapsesFile;
    private final Path postingsFile;
    private final Path legacyEngramsFile;
    private final Path compactionStateFile;

    private boolean loaded;
    private final Map<String, MemoryUnit> unitsById = new LinkedHashMap<>();
    private final Map<String, MemoryUnit> unitsByNormalizedLabel = new LinkedHashMap<>();
    private final Map<String, Synapse> synapsesByKey = new LinkedHashMap<>();
    private final Map<String, Map<String, Synapse>> outgoingByFrom = new HashMap<>();
    private final Map<String, List<Synapse>> sortedOutgoingCache = new HashMap<>();
    private final Map<String, Map<String, EngramPosting>> postingsByUnit = new HashMap<>();
    private final Map<String, Set<String>> unitIdsByEvent = new HashMap<>();

    public JsonlAssociativeMemoryRepository(Path directory) {
        this.unitsFile = directory.resolve("units.jsonl");
        this.synapsesFile = directory.resolve("synapses.jsonl");
        this.postingsFile = directory.resolve("postings.jsonl");
        this.legacyEngramsFile = directory.resolve("engrams.jsonl");
        this.compactionStateFile = directory.resolve("compaction-state.json");
    }

    @Override
    public synchronized long countEngrams() throws IOException {
        ensureLoaded();
        return unitIdsByEvent.size();
    }

    @Override
    public synchronized AssociativeMemoryStats stats() throws IOException {
        ensureLoaded();
        return new AssociativeMemoryStats(unitsById.size(), synapsesByKey.size(), unitIdsByEvent.size());
    }

    @Override
    public synchronized List<MemoryUnit> findUnitsByNormalizedLabels(Collection<String> normalizedLabels) throws IOException {
        ensureLoaded();
        if (normalizedLabels == null || normalizedLabels.isEmpty()) {
            return List.of();
        }
        List<MemoryUnit> found = new ArrayList<>();
        for (String label : normalizedLabels) {
            MemoryUnit unit = unitsByNormalizedLabel.get(label);
            if (unit != null) {
                found.add(unit);
            }
        }
        return found;
    }

    @Override
    public synchronized List<MemoryUnit> searchUnitsByCue(String normalizedCue, Collection<String> queryTerms, int limit) throws IOException {
        ensureLoaded();
        if ((normalizedCue == null || normalizedCue.isBlank()) && (queryTerms == null || queryTerms.isEmpty())) {
            return List.of();
        }
        String cue = normalizedCue == null ? "" : normalizedCue;
        Set<String> termSet = new LinkedHashSet<>();
        if (!cue.isBlank()) {
            termSet.add(cue);
        }
        if (queryTerms != null) {
            for (String term : queryTerms) {
                if (term != null && term.length() >= 2) {
                    termSet.add(term);
                }
            }
        }

        record ScoredUnit(MemoryUnit unit, double score) {
        }
        Map<String, ScoredUnit> matchedById = new LinkedHashMap<>();
        // 1. O(1) exact HashMap lookup for extracted query terms (avoids scanning tens of thousands of units)
        for (String term : termSet) {
            MemoryUnit exact = unitsByNormalizedLabel.get(term);
            if (exact != null) {
                matchedById.put(exact.id(), new ScoredUnit(exact, 2.0 + Math.min(0.5, term.length() * 0.05)));
            }
        }
        // 2. Only fall back to linear substring / fuzzy bigram scan when exact term lookup found no seeds
        if (matchedById.isEmpty() && !cue.isBlank()) {
            for (Map.Entry<String, MemoryUnit> entry : unitsByNormalizedLabel.entrySet()) {
                String normLabel = entry.getKey();
                if (normLabel.length() < 2) {
                    continue;
                }
                MemoryUnit unit = entry.getValue();
                if (cue.contains(normLabel)) {
                    matchedById.put(unit.id(), new ScoredUnit(unit, 1.5 + Math.min(0.5, normLabel.length() * 0.05)));
                } else {
                    double sim = bigramJaccard(cue, normLabel);
                    if (sim >= 0.30) {
                        matchedById.put(unit.id(), new ScoredUnit(unit, sim));
                    }
                }
            }
        }

        return matchedById.values().stream()
                .sorted(Comparator.comparingDouble(ScoredUnit::score).reversed())
                .limit(Math.max(1, limit))
                .map(ScoredUnit::unit)
                .toList();
    }

    @Override
    public synchronized Map<String, MemoryUnit> findUnitsByIds(Collection<String> unitIds) throws IOException {
        ensureLoaded();
        if (unitIds == null || unitIds.isEmpty()) {
            return Map.of();
        }
        Map<String, MemoryUnit> result = new LinkedHashMap<>();
        for (String id : unitIds) {
            MemoryUnit unit = unitsById.get(id);
            if (unit != null) {
                result.put(id, unit);
            }
        }
        return result;
    }

    @Override
    public synchronized List<Synapse> findSynapsesBetween(Collection<String> unitIds, String relationKind) throws IOException {
        ensureLoaded();
        if (unitIds == null || unitIds.size() < 2) {
            return List.of();
        }
        String kind = (relationKind == null || relationKind.isBlank()) ? Synapse.RELATION_CO_OCCUR : relationKind;
        Set<String> idSet = new HashSet<>(unitIds);
        List<Synapse> found = new ArrayList<>();
        for (String fromId : idSet) {
            Map<String, Synapse> outgoing = outgoingByFrom.get(fromId);
            if (outgoing == null) {
                continue;
            }
            for (Synapse synapse : outgoing.values()) {
                if (kind.equals(synapse.relationKind()) && idSet.contains(synapse.toUnitId())) {
                    found.add(synapse);
                }
            }
        }
        return found;
    }

    @Override
    public synchronized List<Synapse> findOutgoingSynapses(
            Collection<String> fromUnitIds,
            Set<String> relationKinds,
            double minWeight,
            int limitPerUnit
    ) throws IOException {
        ensureLoaded();
        if (fromUnitIds == null || fromUnitIds.isEmpty() || limitPerUnit <= 0) {
            return List.of();
        }
        boolean filterRelations = relationKinds != null && !relationKinds.isEmpty();
        List<Synapse> results = new ArrayList<>();
        for (String fromId : fromUnitIds) {
            List<Synapse> sorted = sortedOutgoing(fromId);
            if (sorted.isEmpty()) {
                continue;
            }
            int added = 0;
            for (Synapse synapse : sorted) {
                if (synapse.weight() < minWeight) {
                    break;
                }
                if (filterRelations && !relationKinds.contains(synapse.relationKind())) {
                    continue;
                }
                results.add(synapse);
                if (++added >= limitPerUnit) {
                    break;
                }
            }
        }
        return results;
    }

    private List<Synapse> sortedOutgoing(String fromId) {
        List<Synapse> cached = sortedOutgoingCache.get(fromId);
        if (cached != null) {
            return cached;
        }
        Map<String, Synapse> outgoing = outgoingByFrom.get(fromId);
        if (outgoing == null || outgoing.isEmpty()) {
            return List.of();
        }
        List<Synapse> sorted = new ArrayList<>(outgoing.values());
        sorted.sort(Comparator.comparingDouble(Synapse::weight).reversed());
        sortedOutgoingCache.put(fromId, sorted);
        return sorted;
    }

    @Override
    public synchronized List<ScoredEventId> scoreEngramsByUnits(Map<String, Double> unitActivations, int limit) throws IOException {
        ensureLoaded();
        if (unitActivations == null || unitActivations.isEmpty() || limit <= 0) {
            return List.of();
        }
        Map<String, Double> rawScores = new HashMap<>();
        Map<String, Double> norms = new HashMap<>();
        Map<String, List<Map.Entry<String, Double>>> matchedByEvent = new HashMap<>();

        for (Map.Entry<String, Double> active : unitActivations.entrySet()) {
            Map<String, EngramPosting> postings = postingsByUnit.get(active.getKey());
            if (postings == null || postings.isEmpty()) {
                continue;
            }
            double activation = active.getValue();
            for (EngramPosting posting : postings.values()) {
                double contribution = activation * posting.strength();
                rawScores.merge(posting.eventId(), contribution, Double::sum);
                norms.putIfAbsent(posting.eventId(), posting.engramNorm());
                matchedByEvent.computeIfAbsent(posting.eventId(), ignored -> new ArrayList<>())
                        .add(Map.entry(posting.unitId(), contribution));
            }
        }

        return rawScores.entrySet().stream()
                .map(entry -> {
                    String eventId = entry.getKey();
                    double norm = Math.max(norms.getOrDefault(eventId, 1.0), 0.01);
                    double finalScore = entry.getValue() / norm;
                    List<String> matchedUnits = matchedByEvent.getOrDefault(eventId, List.of()).stream()
                            .sorted(Map.Entry.<String, Double>comparingByValue(Comparator.reverseOrder()))
                            .map(Map.Entry::getKey)
                            .toList();
                    return new ScoredEventId(eventId, finalScore, matchedUnits);
                })
                .sorted(Comparator.comparingDouble(ScoredEventId::score).reversed())
                .limit(limit)
                .toList();
    }

    @Override
    public synchronized void upsertIncremental(
            List<MemoryUnit> units,
            List<Synapse> synapses,
            List<EngramPosting> postings
    ) throws IOException {
        ensureLoaded();
        if (units != null && !units.isEmpty()) {
            for (MemoryUnit unit : units) {
                putUnitInMemory(unit);
            }
            appendLines(unitsFile, units.stream().map(this::toJson).toList());
        }
        if (synapses != null && !synapses.isEmpty()) {
            for (Synapse synapse : synapses) {
                putSynapseInMemory(synapse);
            }
            appendLines(synapsesFile, synapses.stream().map(this::toJson).toList());
        }
        if (postings != null && !postings.isEmpty()) {
            for (EngramPosting posting : postings) {
                putPostingInMemory(posting);
            }
            appendLines(postingsFile, postings.stream().map(this::toJson).toList());
        }
    }

    @Override
    public synchronized void deletePostingsForEvent(String eventId) throws IOException {
        ensureLoaded();
        if (eventId == null || eventId.isBlank()) {
            return;
        }
        removeEventPostingsInMemory(eventId);
        appendLines(postingsFile, List.of("{\"deleted\":true,\"eventId\":\"" + Json.escape(eventId) + "\"}"));
    }

    @Override
    public synchronized void replaceAll(
            List<MemoryUnit> units,
            List<Synapse> synapses,
            List<EngramPosting> postings
    ) throws IOException {
        clearInMemory();
        loaded = true;
        if (units != null) {
            units.forEach(this::putUnitInMemory);
        }
        if (synapses != null) {
            synapses.forEach(this::putSynapseInMemory);
        }
        if (postings != null) {
            postings.forEach(this::putPostingInMemory);
        }
        writeLines(unitsFile, unitsById.values().stream().map(this::toJson).toList());
        writeLines(synapsesFile, synapsesByKey.values().stream().map(this::toJson).toList());
        List<String> postingLines = new ArrayList<>();
        for (Map<String, EngramPosting> byEvent : postingsByUnit.values()) {
            for (EngramPosting posting : byEvent.values()) {
                postingLines.add(toJson(posting));
            }
        }
        writeLines(postingsFile, postingLines);
    }

    @Override
    public synchronized void touchActivatedUnits(Collection<String> unitIds, Instant activatedAt) throws IOException {
        ensureLoaded();
        if (unitIds == null || unitIds.isEmpty()) {
            return;
        }
        List<MemoryUnit> touched = new ArrayList<>();
        for (String id : unitIds) {
            MemoryUnit current = unitsById.get(id);
            if (current == null) {
                continue;
            }
            MemoryUnit updated = new MemoryUnit(
                    current.id(),
                    current.type(),
                    current.label(),
                    current.occurrenceCount(),
                    current.activationCount() + 1,
                    Math.min(0.999, current.stability() + 0.002),
                    current.createdAt(),
                    activatedAt
            );
            putUnitInMemory(updated);
            touched.add(updated);
        }
        if (!touched.isEmpty()) {
            appendLines(unitsFile, touched.stream().map(this::toJson).toList());
        }
    }

    @Override
    public synchronized com.jinjin.memory.domain.CompactionState loadCompactionState() throws IOException {
        if (!Files.exists(compactionStateFile)) {
            return com.jinjin.memory.domain.CompactionState.empty();
        }
        String json = Files.readString(compactionStateFile, StandardCharsets.UTF_8).trim();
        if (json.isBlank()) {
            return com.jinjin.memory.domain.CompactionState.empty();
        }
        String watermark = Json.readString(json, "lastProcessedLearnedAt");
        String lastCompacted = Json.readString(json, "lastCompactedAt");
        String lastMajor = Json.readString(json, "lastMajorAt");
        long runs = Json.readLong(json, "runsCount", 0L);
        return new com.jinjin.memory.domain.CompactionState(
                watermark.isBlank() ? null : Instant.parse(watermark),
                lastCompacted.isBlank() ? null : Instant.parse(lastCompacted),
                lastMajor.isBlank() ? null : Instant.parse(lastMajor),
                runs
        );
    }

    @Override
    public synchronized void saveCompactionState(com.jinjin.memory.domain.CompactionState state) throws IOException {
        ensureParent(compactionStateFile);
        String json = "{"
                + "\"lastProcessedLearnedAt\":\"" + (state.lastProcessedLearnedAt() == null ? "" : state.lastProcessedLearnedAt()) + "\","
                + "\"lastCompactedAt\":\"" + (state.lastCompactedAt() == null ? Instant.now() : state.lastCompactedAt()) + "\","
                + "\"lastMajorAt\":\"" + (state.lastMajorAt() == null ? "" : state.lastMajorAt()) + "\","
                + "\"runsCount\":" + state.runsCount()
                + "}";
        Files.writeString(compactionStateFile, json + System.lineSeparator(), StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
    }

    @Override
    public synchronized List<MemoryUnit> loadAllUnits() throws IOException {
        ensureLoaded();
        return List.copyOf(unitsById.values());
    }

    @Override
    public synchronized List<Synapse> loadAllSynapses() throws IOException {
        ensureLoaded();
        return List.copyOf(synapsesByKey.values());
    }

    @Override
    public synchronized Map<String, List<EngramPosting>> findPostingsByEventIds(Collection<String> eventIds) throws IOException {
        ensureLoaded();
        if (eventIds == null || eventIds.isEmpty()) {
            return Map.of();
        }
        Map<String, List<EngramPosting>> result = new LinkedHashMap<>();
        for (String eventId : eventIds) {
            Set<String> uIds = unitIdsByEvent.get(eventId);
            if (uIds == null || uIds.isEmpty()) {
                continue;
            }
            List<EngramPosting> list = new ArrayList<>(uIds.size());
            for (String uid : uIds) {
                Map<String, EngramPosting> byEvent = postingsByUnit.get(uid);
                if (byEvent != null) {
                    EngramPosting posting = byEvent.get(eventId);
                    if (posting != null) {
                        list.add(posting);
                    }
                }
            }
            list.sort(Comparator.comparingDouble(EngramPosting::strength).reversed());
            if (!list.isEmpty()) {
                result.put(eventId, list);
            }
        }
        return result;
    }

    @Override
    public synchronized int pruneDeletedEventPostings(Set<String> activeEventIds) throws IOException {
        ensureLoaded();
        if (activeEventIds == null) {
            return 0;
        }
        List<String> orphans = new ArrayList<>();
        for (String eventId : unitIdsByEvent.keySet()) {
            if (!activeEventIds.contains(eventId)) {
                orphans.add(eventId);
            }
        }
        int removedPostings = 0;
        for (String orphan : orphans) {
            Set<String> uIds = unitIdsByEvent.get(orphan);
            removedPostings += uIds == null ? 0 : uIds.size();
            removeEventPostingsInMemory(orphan);
        }
        return removedPostings;
    }

    @Override
    public synchronized int pruneHubAndWeakSynapses(Set<String> hubUnitIds, double minWeight, int maxOutgoingPerUnit) throws IOException {
        ensureLoaded();
        Set<String> hubs = hubUnitIds == null ? Set.of() : hubUnitIds;
        int before = synapsesByKey.size();

        List<Synapse> kept = new ArrayList<>();
        Map<String, List<Synapse>> grouped = new HashMap<>();
        for (Synapse synapse : synapsesByKey.values()) {
            if (hubs.contains(synapse.fromUnitId()) || hubs.contains(synapse.toUnitId())) {
                continue;
            }
            if (minWeight > 0.0 && synapse.weight() < minWeight) {
                continue;
            }
            grouped.computeIfAbsent(synapse.fromUnitId() + "|" + synapse.relationKind(), ignored -> new ArrayList<>())
                    .add(synapse);
        }
        for (List<Synapse> edges : grouped.values()) {
            edges.sort(Comparator.comparingDouble(Synapse::weight).reversed()
                    .thenComparing(Comparator.comparingLong(Synapse::coActivationCount).reversed()));
            int cap = maxOutgoingPerUnit > 0 ? Math.min(edges.size(), maxOutgoingPerUnit) : edges.size();
            for (int i = 0; i < cap; i++) {
                kept.add(edges.get(i));
            }
        }

        synapsesByKey.clear();
        outgoingByFrom.clear();
        sortedOutgoingCache.clear();
        for (Synapse synapse : kept) {
            putSynapseInMemory(synapse);
        }
        return Math.max(0, before - synapsesByKey.size());
    }

    @Override
    public synchronized boolean compactStorage() throws IOException {
        ensureLoaded();
        writeLines(unitsFile, unitsById.values().stream().map(this::toJson).toList());
        writeLines(synapsesFile, synapsesByKey.values().stream().map(this::toJson).toList());
        List<String> postingLines = new ArrayList<>();
        for (Map<String, EngramPosting> byEvent : postingsByUnit.values()) {
            for (EngramPosting posting : byEvent.values()) {
                postingLines.add(toJson(posting));
            }
        }
        writeLines(postingsFile, postingLines);
        return true;
    }

    private void ensureLoaded() throws IOException {
        if (loaded) {
            return;
        }
        clearInMemory();
        for (String line : readRawLines(unitsFile)) {
            putUnitInMemory(unitFromJson(line));
        }
        for (String line : readRawLines(synapsesFile)) {
            putSynapseInMemory(synapseFromJson(line));
        }
        if (Files.exists(postingsFile)) {
            for (String line : readRawLines(postingsFile)) {
                if (Json.readBoolean(line, "deleted")) {
                    removeEventPostingsInMemory(Json.readString(line, "eventId"));
                } else {
                    putPostingInMemory(postingFromJson(line));
                }
            }
        } else if (Files.exists(legacyEngramsFile)) {
            // Backward compatibility with legacy engrams.jsonl
            for (String line : readRawLines(legacyEngramsFile)) {
                String eventId = Json.readString(line, "traceId");
                List<String> ids = Json.readArray(line, "unitIds");
                List<Double> strengths = Json.readNumberArray(line, "strengths");
                double normSq = 0.0;
                for (int i = 0; i < ids.size(); i++) {
                    double s = i < strengths.size() ? strengths.get(i) : 1.0;
                    normSq += s * s;
                }
                double norm = Math.sqrt(Math.max(normSq, 1e-4));
                for (int i = 0; i < ids.size(); i++) {
                    double s = i < strengths.size() ? strengths.get(i) : 1.0;
                    putPostingInMemory(new EngramPosting(ids.get(i), eventId, s, norm));
                }
            }
        }
        loaded = true;
    }

    private void clearInMemory() {
        unitsById.clear();
        unitsByNormalizedLabel.clear();
        synapsesByKey.clear();
        outgoingByFrom.clear();
        sortedOutgoingCache.clear();
        postingsByUnit.clear();
        unitIdsByEvent.clear();
    }

    private void putUnitInMemory(MemoryUnit unit) {
        unitsById.put(unit.id(), unit);
        unitsByNormalizedLabel.put(TextNormalizer.normalize(unit.label()), unit);
    }

    private void putSynapseInMemory(Synapse synapse) {
        String key = synapseKey(synapse.fromUnitId(), synapse.toUnitId(), synapse.relationKind());
        synapsesByKey.put(key, synapse);
        outgoingByFrom.computeIfAbsent(synapse.fromUnitId(), ignored -> new LinkedHashMap<>())
                .put(synapse.toUnitId() + "|" + synapse.relationKind(), synapse);
        sortedOutgoingCache.remove(synapse.fromUnitId());
    }

    private void putPostingInMemory(EngramPosting posting) {
        postingsByUnit.computeIfAbsent(posting.unitId(), ignored -> new HashMap<>())
                .put(posting.eventId(), posting);
        unitIdsByEvent.computeIfAbsent(posting.eventId(), ignored -> new HashSet<>())
                .add(posting.unitId());
    }

    private void removeEventPostingsInMemory(String eventId) {
        Set<String> unitIds = unitIdsByEvent.remove(eventId);
        if (unitIds == null) {
            return;
        }
        for (String unitId : unitIds) {
            Map<String, EngramPosting> map = postingsByUnit.get(unitId);
            if (map != null) {
                map.remove(eventId);
            }
        }
    }

    private static String synapseKey(String from, String to, String relationKind) {
        return from + "->" + to + "|" + relationKind;
    }

    private static double bigramJaccard(String left, String right) {
        if (left.length() < 2 || right.length() < 2) {
            return left.equals(right) ? 1.0 : 0.0;
        }
        Set<String> leftSet = new HashSet<>();
        for (int i = 0; i < left.length() - 1; i++) {
            leftSet.add(left.substring(i, i + 2));
        }
        Set<String> rightSet = new HashSet<>();
        for (int i = 0; i < right.length() - 1; i++) {
            rightSet.add(right.substring(i, i + 2));
        }
        long inter = 0;
        for (String gram : rightSet) {
            if (leftSet.contains(gram)) {
                inter++;
            }
        }
        long union = leftSet.size() + rightSet.size() - inter;
        return union == 0 ? 0.0 : (double) inter / union;
    }

    private List<String> readRawLines(Path file) throws IOException {
        if (!Files.exists(file)) {
            return List.of();
        }
        List<String> lines = new ArrayList<>();
        try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (!line.isBlank()) {
                    lines.add(line);
                }
            }
        }
        return lines;
    }

    private void appendLines(Path file, List<String> lines) throws IOException {
        if (lines.isEmpty()) {
            return;
        }
        ensureParent(file);
        try (BufferedWriter writer = Files.newBufferedWriter(
                file,
                StandardCharsets.UTF_8,
                StandardOpenOption.CREATE,
                StandardOpenOption.APPEND
        )) {
            for (String line : lines) {
                writer.write(line);
                writer.newLine();
            }
        }
    }

    private void writeLines(Path file, List<String> lines) throws IOException {
        ensureParent(file);
        try (BufferedWriter writer = Files.newBufferedWriter(
                file,
                StandardCharsets.UTF_8,
                StandardOpenOption.CREATE,
                StandardOpenOption.TRUNCATE_EXISTING
        )) {
            for (String line : lines) {
                writer.write(line);
                writer.newLine();
            }
        }
    }

    private void ensureParent(Path file) throws IOException {
        Path parent = file.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
    }

    private String toJson(MemoryUnit unit) {
        return "{" +
                "\"id\":\"" + Json.escape(unit.id()) + "\"," +
                "\"type\":\"" + unit.type() + "\"," +
                "\"label\":\"" + Json.escape(unit.label()) + "\"," +
                "\"occurrenceCount\":" + unit.occurrenceCount() + "," +
                "\"activationCount\":" + unit.activationCount() + "," +
                "\"stability\":" + unit.stability() + "," +
                "\"createdAt\":\"" + unit.createdAt() + "\"," +
                "\"lastActivatedAt\":\"" + unit.lastActivatedAt() + "\"" +
                "}";
    }

    private String toJson(Synapse synapse) {
        return "{" +
                "\"fromUnitId\":\"" + Json.escape(synapse.fromUnitId()) + "\"," +
                "\"toUnitId\":\"" + Json.escape(synapse.toUnitId()) + "\"," +
                "\"relationKind\":\"" + Json.escape(synapse.relationKind()) + "\"," +
                "\"weight\":" + synapse.weight() + "," +
                "\"coActivationCount\":" + synapse.coActivationCount() + "," +
                "\"lastStrengthenedAt\":\"" + synapse.lastStrengthenedAt() + "\"" +
                "}";
    }

    private String toJson(EngramPosting posting) {
        return "{" +
                "\"unitId\":\"" + Json.escape(posting.unitId()) + "\"," +
                "\"eventId\":\"" + Json.escape(posting.eventId()) + "\"," +
                "\"strength\":" + posting.strength() + "," +
                "\"engramNorm\":" + posting.engramNorm() +
                "}";
    }

    private MemoryUnit unitFromJson(String json) {
        return new MemoryUnit(
                Json.readString(json, "id"),
                MemoryUnitType.valueOf(Json.readString(json, "type")),
                Json.readString(json, "label"),
                Json.readLong(json, "occurrenceCount", 0),
                Json.readLong(json, "activationCount", 0),
                Json.readDouble(json, "stability", 0.5),
                Instant.parse(Json.readString(json, "createdAt")),
                Instant.parse(Json.readString(json, "lastActivatedAt"))
        );
    }

    private Synapse synapseFromJson(String json) {
        String relationKind = Json.readString(json, "relationKind");
        return new Synapse(
                Json.readString(json, "fromUnitId"),
                Json.readString(json, "toUnitId"),
                relationKind.isBlank() ? Synapse.RELATION_CO_OCCUR : relationKind,
                Json.readDouble(json, "weight", 0.1),
                Json.readLong(json, "coActivationCount", 0),
                Instant.parse(Json.readString(json, "lastStrengthenedAt"))
        );
    }

    private EngramPosting postingFromJson(String json) {
        return new EngramPosting(
                Json.readString(json, "unitId"),
                Json.readString(json, "eventId"),
                Json.readDouble(json, "strength", 1.0),
                Json.readDouble(json, "engramNorm", 1.0)
        );
    }
}
