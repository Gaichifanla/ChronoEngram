package com.jinjin.memory.web;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.jinjin.memory.api.MemoryEngine;
import com.jinjin.memory.application.MemoryRuntime;
import com.jinjin.memory.domain.AddMemoryRequest;
import com.jinjin.memory.domain.ContextPack;
import com.jinjin.memory.domain.EventType;
import com.jinjin.memory.domain.MemoryEvent;
import com.jinjin.memory.domain.MemoryEventRelation;
import com.jinjin.memory.domain.MemoryStats;
import com.jinjin.memory.domain.RecallRequest;
import com.jinjin.memory.domain.SelectedMemory;
import com.jinjin.memory.domain.TimelineEntry;
import com.jinjin.memory.infrastructure.persistence.postgres.PostgresConfig;
import com.sun.net.httpserver.HttpExchange;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Clean JSON REST API handler exposing {@link MemoryEngine} to the Web Console.
 */
public final class MemoryHttpHandler {
    private final MemoryRuntime runtime;
    private final ObjectMapper mapper;
    private final String storageMode;

    public MemoryHttpHandler(MemoryRuntime runtime) {
        this.runtime = runtime;
        this.mapper = new ObjectMapper()
                .registerModule(new JavaTimeModule())
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        this.storageMode = PostgresConfig.isPostgresEnabled() ? "PostgreSQL" : "JSONL";
    }

    public void handleStaticIndex(HttpExchange exchange) throws IOException {
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendJson(exchange, 405, Map.of("error", "Method Not Allowed"));
            return;
        }
        String reqPath = exchange.getRequestURI().getPath();
        String resourcePath = (reqPath == null || reqPath.equals("/") || !reqPath.contains("."))
                ? "/static/index.html"
                : "/static" + reqPath;
        if (resourcePath.contains("..")) {
            sendText(exchange, 400, "text/plain; charset=utf-8", "Invalid path");
            return;
        }
        try (InputStream stream = getClass().getResourceAsStream(resourcePath)) {
            if (stream == null) {
                sendText(exchange, 404, "text/plain; charset=utf-8", "Asset not found: " + reqPath);
                return;
            }
            byte[] bytes = stream.readAllBytes();
            exchange.getResponseHeaders().set("Content-Type", contentTypeFor(resourcePath));
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        }
    }

    private static String contentTypeFor(String path) {
        String lower = path.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".html")) return "text/html; charset=utf-8";
        if (lower.endsWith(".js") || lower.endsWith(".mjs")) return "application/javascript; charset=utf-8";
        if (lower.endsWith(".css")) return "text/css; charset=utf-8";
        if (lower.endsWith(".svg")) return "image/svg+xml";
        if (lower.endsWith(".json")) return "application/json; charset=utf-8";
        if (lower.endsWith(".png")) return "image/png";
        if (lower.endsWith(".ico")) return "image/x-icon";
        return "application/octet-stream";
    }

    public void handleApi(HttpExchange exchange) throws IOException {
        String method = exchange.getRequestMethod().toUpperCase(Locale.ROOT);
        String path = exchange.getRequestURI().getPath();
        Map<String, String> query = parseQuery(exchange.getRequestURI().getRawQuery());
        String ns = query.getOrDefault("ns", runtime.defaultNamespace());

        try {
            if ("GET".equals(method) && "/api/namespaces".equals(path)) {
                handleNamespaces(exchange);
                return;
            }
            MemoryEngine engine = runtime.engineForNamespace(ns);
            if ("GET".equals(method) && "/api/stats".equals(path)) {
                handleStats(exchange, engine, ns);
            } else if ("GET".equals(method) && "/api/recent".equals(path)) {
                int limit = parseInt(query.get("limit"), 20);
                handleRecent(exchange, engine, Math.max(1, Math.min(100, limit)));
            } else if ("POST".equals(method) && "/api/memories".equals(path)) {
                handleAdd(exchange, engine);
            } else if ("DELETE".equals(method) && path.startsWith("/api/memories/")) {
                String idPrefix = path.substring("/api/memories/".length()).trim();
                handleDelete(exchange, engine, idPrefix);
            } else if ("POST".equals(method) && "/api/recall".equals(path)) {
                handleRecall(exchange, engine);
            } else if ("GET".equals(method) && "/api/timeline".equals(path)) {
                handleTimeline(exchange, engine, query.getOrDefault("topic", ""));
            } else if ("GET".equals(method) && "/api/explorer".equals(path)) {
                handleExplorer(exchange, engine, query.getOrDefault("topic", ""), parseInt(query.get("limit"), 80));
            } else if ("POST".equals(method) && "/api/console".equals(path)) {
                handleConsole(exchange, engine, ns);
            } else {
                sendJson(exchange, 404, Map.of("error", "Endpoint not found: " + method + " " + path));
            }
        } catch (IllegalArgumentException e) {
            sendJson(exchange, 400, Map.of("error", e.getMessage()));
        } catch (Exception e) {
            sendJson(exchange, 500, Map.of("error", e.getMessage() == null ? e.toString() : e.getMessage()));
        }
    }

    private void handleNamespaces(HttpExchange exchange) throws IOException {
        Map<String, Long> counts = runtime.listNamespaces();
        List<Map<String, Object>> items = counts.entrySet().stream()
                .map(e -> Map.<String, Object>of("name", e.getKey(), "activeCount", e.getValue()))
                .toList();
        sendJson(exchange, 200, Map.of(
                "storageMode", storageMode,
                "defaultNamespace", runtime.defaultNamespace(),
                "namespaces", items
        ));
    }

    private void handleStats(HttpExchange exchange, MemoryEngine engine, String ns) throws IOException {
        MemoryStats stats = engine.stats();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("storageMode", storageMode);
        body.put("namespace", ns);
        body.put("totalEvents", stats.totalRecords());
        body.put("activeEvents", stats.activeRecords());
        body.put("deletedEvents", stats.deletedRecords());
        body.put("withEmbedding", stats.withEmbedding());
        body.put("graphNodes", stats.graphNodes());
        body.put("graphLinks", stats.graphLinks());
        body.put("semanticServiceUp", stats.semanticServiceUp());
        sendJson(exchange, 200, body);
    }

    private void handleRecent(HttpExchange exchange, MemoryEngine engine, int limit) throws IOException {
        List<Map<String, Object>> items = engine.recent(limit).stream()
                .map(MemoryHttpHandler::toEventDto)
                .toList();
        sendJson(exchange, 200, Map.of("count", items.size(), "memories", items));
    }

    private void handleAdd(HttpExchange exchange, MemoryEngine engine) throws IOException {
        AddPayload payload = mapper.readValue(exchange.getRequestBody(), AddPayload.class);
        if (payload == null || payload.content() == null || payload.content().isBlank()) {
            throw new IllegalArgumentException("记忆内容不能为空");
        }
        EventType eventType = null;
        if (payload.eventType() != null && !payload.eventType().isBlank()) {
            eventType = EventType.valueOf(payload.eventType().trim().toUpperCase(Locale.ROOT));
        }
        MemoryEvent saved = engine.add(new AddMemoryRequest(
                payload.content(),
                payload.topic(),
                eventType,
                payload.entities(),
                "web-console"
        ));
        sendJson(exchange, 200, toEventDto(saved));
    }

    private void handleDelete(HttpExchange exchange, MemoryEngine engine, String idPrefix) throws IOException {
        if (idPrefix.isBlank()) {
            throw new IllegalArgumentException("缺少记忆 ID");
        }
        boolean deleted = engine.deleteByPrefix(idPrefix);
        sendJson(exchange, 200, Map.of("eventId", idPrefix, "deleted", deleted));
    }

    private void handleRecall(HttpExchange exchange, MemoryEngine engine) throws IOException {
        RecallPayload payload = mapper.readValue(exchange.getRequestBody(), RecallPayload.class);
        if (payload == null) {
            throw new IllegalArgumentException("请求体不能为空");
        }
        boolean hasCue = payload.cue() != null && !payload.cue().isBlank();
        boolean hasEntities = payload.entities() != null && payload.entities().stream().anyMatch(e -> e != null && !e.isBlank());
        boolean hasTime = (payload.occurredFrom() != null && !payload.occurredFrom().isBlank())
                || (payload.occurredTo() != null && !payload.occurredTo().isBlank());
        if (!hasCue && !hasEntities && !hasTime) {
            throw new IllegalArgumentException("请至少提供召回线索（cue）、实体线索（entities）或时间范围");
        }
        int topK = payload.topK() == null ? RecallRequest.DEFAULT_TOP_K : payload.topK();
        int maxTokens = payload.maxTokens() == null ? RecallRequest.DEFAULT_MAX_TOKENS : payload.maxTokens();
        RecallRequest recallRequest = RecallRequest.builder()
                .cue(payload.cue())
                .topK(topK)
                .maxTokens(maxTokens)
                .mode(com.jinjin.memory.domain.RecallMode.parse(payload.mode()))
                .relationKinds(payload.relationKinds())
                .entityCues(payload.entities())
                .requiredTags(payload.tags())
                .eventTypes(parseEventTypes(payload.eventTypes()))
                .occurredFrom(parseOptionalInstant(payload.occurredFrom(), "occurredFrom"))
                .occurredTo(parseOptionalInstant(payload.occurredTo(), "occurredTo"))
                .sourceFilter(payload.source())
                .minConfidence(payload.minConfidence() == null ? 0.0 : payload.minConfidence())
                .build();

        ContextPack pack = engine.selectContext(recallRequest);

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("cue", pack.cue());
        body.put("mode", recallRequest.mode().name());
        body.put("abstained", pack.abstained());
        body.put("truncated", pack.truncated());
        body.put("totalEstimatedTokens", pack.totalEstimatedTokens());
        body.put("maxTokens", pack.maxTokens());
        body.put("selectedMemories", pack.selectedMemories().stream().map(MemoryHttpHandler::toSelectedDto).toList());
        sendJson(exchange, 200, body);
    }

    private static Set<EventType> parseEventTypes(List<String> raw) {
        if (raw == null || raw.isEmpty()) {
            return Set.of();
        }
        Set<EventType> parsed = new java.util.LinkedHashSet<>();
        for (String item : raw) {
            if (item == null || item.isBlank()) continue;
            parsed.add(EventType.valueOf(item.trim().toUpperCase(Locale.ROOT)));
        }
        return parsed;
    }

    private static java.time.Instant parseOptionalInstant(String raw, String field) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return java.time.Instant.parse(raw.trim());
        } catch (java.time.format.DateTimeParseException e) {
            throw new IllegalArgumentException("无效的 ISO-8601 时间参数 " + field + ": " + raw, e);
        }
    }

    private void handleTimeline(HttpExchange exchange, MemoryEngine engine, String topic) throws IOException {
        if (topic == null || topic.isBlank()) {
            throw new IllegalArgumentException("请输入主题关键词");
        }
        List<Map<String, Object>> entries = engine.timeline(topic.trim()).stream()
                .map(MemoryHttpHandler::toTimelineDto)
                .toList();
        sendJson(exchange, 200, Map.of("topic", topic.trim(), "count", entries.size(), "entries", entries));
    }

    private void handleExplorer(HttpExchange exchange, MemoryEngine engine, String topicFilter, int limit) throws IOException {
        List<MemoryEvent> events = engine.recent(Math.max(1, Math.min(200, limit)));
        String filter = topicFilter == null ? "" : topicFilter.trim().toLowerCase(Locale.ROOT);
        if (!filter.isBlank()) {
            events = events.stream()
                    .filter(e -> e.topicKey().toLowerCase(Locale.ROOT).contains(filter)
                            || e.content().toLowerCase(Locale.ROOT).contains(filter))
                    .toList();
        }

        List<MemoryEvent> ordered = events.stream()
                .sorted(Comparator.comparing((MemoryEvent e) -> e.occurredTime().start())
                        .thenComparing(MemoryEvent::learnedAt))
                .toList();

        Set<String> idSet = new HashSet<>();
        for (MemoryEvent e : ordered) {
            idSet.add(e.id());
        }

        // Directed pointers from stored timeline relations
        List<Map<String, Object>> pointers = new ArrayList<>();
        Map<String, List<Map<String, Object>>> prevMap = new HashMap<>();
        Map<String, List<Map<String, Object>>> nextMap = new HashMap<>();
        Set<String> seenEdges = new HashSet<>();

        for (MemoryEventRelation rel : engine.relations()) {
            if (!idSet.contains(rel.fromEventId()) || !idSet.contains(rel.toEventId())) {
                continue;
            }
            String edgeKey = rel.fromEventId() + "->" + rel.toEventId();
            if (!seenEdges.add(edgeKey)) {
                continue;
            }
            Map<String, Object> edge = Map.of(
                    "from", rel.fromEventId(),
                    "to", rel.toEventId(),
                    "type", rel.type().name(),
                    "topicKey", rel.topicKey(),
                    "confidence", rel.confidence()
            );
            pointers.add(edge);
            nextMap.computeIfAbsent(rel.fromEventId(), k -> new ArrayList<>()).add(edge);
            prevMap.computeIfAbsent(rel.toEventId(), k -> new ArrayList<>()).add(edge);
        }

        // Compute latest correction/update per topic for superseded marking
        Map<String, MemoryEvent> latestRevisionByTopic = new HashMap<>();
        for (MemoryEvent e : ordered) {
            if (e.topicKey() == null || e.topicKey().isBlank()) {
                continue;
            }
            if (e.eventType() == EventType.CORRECTION || e.eventType() == EventType.UPDATE) {
                MemoryEvent cur = latestRevisionByTopic.get(e.topicKey());
                if (cur == null || e.learnedAt().isAfter(cur.learnedAt())) {
                    latestRevisionByTopic.put(e.topicKey(), e);
                }
            }
        }

        // Enriched timeline nodes
        List<Map<String, Object>> timelineNodes = new ArrayList<>();
        Map<String, Map<String, Object>> nodeById = new LinkedHashMap<>();
        for (MemoryEvent e : ordered) {
            Map<String, Object> dto = toEventDto(e);
            dto.put("schemaLabel", e.schemaLabel().isBlank() ? "通用记忆" : e.schemaLabel());
            dto.put("themeLabel", e.themeLabel().isBlank()
                    ? (e.tags().isEmpty() ? "默认分类" : e.tags().getFirst())
                    : e.themeLabel());
            dto.put("prevPointers", prevMap.getOrDefault(e.id(), List.of()));
            dto.put("nextPointers", nextMap.getOrDefault(e.id(), List.of()));

            MemoryEvent latestRev = latestRevisionByTopic.get(e.topicKey());
            boolean superseded = latestRev != null
                    && !latestRev.id().equals(e.id())
                    && latestRev.learnedAt().isAfter(e.learnedAt());
            dto.put("superseded", superseded);
            dto.put("supersededByEventId", superseded ? latestRev.id() : "");
            timelineNodes.add(dto);
            nodeById.put(e.id(), dto);
        }

        // Build hierarchical summary tree grouped cleanly by Topic (no duplicate topic folders across themes)
        Map<String, List<Map<String, Object>>> byTopic = new LinkedHashMap<>();
        for (Map<String, Object> node : timelineNodes) {
            String topic = String.valueOf(node.get("topicKey"));
            if (topic.isBlank()) {
                topic = "未归类事件";
            }
            byTopic.computeIfAbsent(topic, k -> new ArrayList<>()).add(node);
        }

        List<Map<String, Object>> topicChildren = new ArrayList<>();
        for (var topicEntry : byTopic.entrySet()) {
            List<Map<String, Object>> leaves = topicEntry.getValue();
            MemoryEvent rev = latestRevisionByTopic.get(topicEntry.getKey());
            String summary = rev != null
                    ? "最新更正：" + rev.content()
                    : String.valueOf(leaves.getLast().get("content"));
            Map<String, Object> topicNode = new LinkedHashMap<>();
            topicNode.put("level", "TOPIC");
            topicNode.put("label", topicEntry.getKey());
            topicNode.put("summary", summary);
            topicNode.put("hasCorrection", rev != null);
            topicNode.put("count", leaves.size());
            topicNode.put("leaves", leaves);
            topicChildren.add(topicNode);
        }

        Map<String, Object> themeNode = new LinkedHashMap<>();
        themeNode.put("level", "THEME");
        themeNode.put("label", "主题目录");
        themeNode.put("summary", topicChildren.size() + " 个主题分支 · 共 " + timelineNodes.size() + " 条记忆叶子");
        themeNode.put("count", timelineNodes.size());
        themeNode.put("children", topicChildren);

        Map<String, Object> schemaNode = new LinkedHashMap<>();
        schemaNode.put("level", "SCHEMA");
        schemaNode.put("label", "记忆总库");
        schemaNode.put("summary", topicChildren.size() + " 个主题 · 共 " + timelineNodes.size() + " 条记忆");
        schemaNode.put("count", timelineNodes.size());
        schemaNode.put("children", List.of(themeNode));
        List<Map<String, Object>> tree = List.of(schemaNode);

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("topicFilter", topicFilter == null ? "" : topicFilter.trim());
        response.put("nodeCount", timelineNodes.size());
        response.put("pointerCount", pointers.size());
        response.put("timeline", timelineNodes);
        response.put("pointers", pointers);
        response.put("tree", tree);
        sendJson(exchange, 200, response);
    }

    private static Map<String, Object> toEventDto(MemoryEvent e) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("eventId", e.id());
        map.put("topicKey", e.topicKey());
        map.put("eventType", e.eventType().name());
        map.put("title", e.title());
        map.put("content", e.content());
        map.put("tags", e.tags());
        map.put("entities", e.entities());
        map.put("hasEmbedding", e.hasEmbedding());
        map.put("occurredStart", e.occurredTime().start().toString());
        map.put("occurredEnd", e.occurredTime().end().toString());
        map.put("occurredPrecision", e.occurredTime().precision().name());
        map.put("learnedAt", e.learnedAt().toString());
        map.put("source", e.source());
        map.put("confidence", e.confidence());
        return map;
    }

    private static Map<String, Object> toSelectedDto(SelectedMemory m) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("eventId", m.eventId());
        map.put("topicKey", m.topicKey());
        map.put("eventType", m.eventType().name());
        map.put("originalContent", m.originalContent());
        map.put("occurredStart", m.occurredTime().start().toString());
        map.put("learnedAt", m.learnedAt().toString());
        map.put("source", m.source());
        map.put("score", m.score());
        map.put("confidence", m.confidence());
        map.put("matchReason", m.matchReason());
        map.put("recallPath", m.recallPath());
        map.put("estimatedTokens", m.estimatedTokens());
        map.put("superseded", m.isSuperseded());
        map.put("supersededByEventId", m.supersededByEventId());
        map.put("latestCorrectionContent", m.latestCorrectionContent());
        return map;
    }

    private static Map<String, Object> toTimelineDto(TimelineEntry entry) {
        Map<String, Object> map = toEventDto(entry.event());
        map.put("relationToPrevious", entry.relationToPrevious() == null ? "ROOT" : entry.relationToPrevious().name());
        return map;
    }

    private void sendJson(HttpExchange exchange, int status, Object data) throws IOException {
        byte[] bytes = mapper.writeValueAsBytes(data);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private void sendText(HttpExchange exchange, int status, String contentType, String text) throws IOException {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", contentType);
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private static Map<String, String> parseQuery(String rawQuery) {
        Map<String, String> result = new LinkedHashMap<>();
        if (rawQuery == null || rawQuery.isBlank()) {
            return result;
        }
        for (String pair : rawQuery.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0) {
                String k = URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8);
                String v = URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
                result.put(k, v);
            }
        }
        return result;
    }

    private static int parseInt(String raw, int fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record AddPayload(String content, String topic, String eventType, List<String> entities) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record RecallPayload(
            String cue,
            Integer topK,
            Integer maxTokens,
            String mode,
            List<String> relationKinds,
            List<String> entities,
            List<String> tags,
            List<String> eventTypes,
            String occurredFrom,
            String occurredTo,
            String source,
            Double minConfidence
    ) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ConsolePayload(String script) {
    }

    private void handleConsole(HttpExchange exchange, MemoryEngine engine, String ns) throws IOException {
        ConsolePayload payload = mapper.readValue(exchange.getRequestBody(), ConsolePayload.class);
        String script = payload == null || payload.script() == null ? "" : payload.script();
        List<Map<String, Object>> results = new ArrayList<>();
        boolean mutated = false;

        for (String rawLine : script.split("\\R")) {
            String line = rawLine.trim();
            if (line.isEmpty() || line.startsWith("#") || line.startsWith("--")) {
                continue;
            }
            long start = System.nanoTime();
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("command", line);
            try {
                int sp = line.indexOf(' ');
                String cmd = (sp < 0 ? line : line.substring(0, sp)).toLowerCase(Locale.ROOT);
                String arg = sp < 0 ? "" : line.substring(sp + 1).trim();
                String output = executeConsoleCommand(engine, ns, cmd, arg);
                if ("add".equals(cmd) || "delete".equals(cmd) || "del".equals(cmd) || "forget".equals(cmd)) {
                    mutated = true;
                }
                item.put("ok", true);
                item.put("output", output);
            } catch (Exception e) {
                item.put("ok", false);
                item.put("output", "ERROR: " + (e.getMessage() == null ? e.toString() : e.getMessage()));
            }
            double elapsedMs = Math.round((System.nanoTime() - start) / 100_000.0) / 10.0;
            item.put("elapsedMs", elapsedMs);
            results.add(item);
        }

        sendJson(exchange, 200, Map.of("namespace", ns, "mutated", mutated, "results", results));
    }

    private String executeConsoleCommand(MemoryEngine engine, String ns, String cmd, String arg) throws IOException {
        return switch (cmd) {
            case "add" -> {
                if (arg.isBlank()) throw new IllegalArgumentException("用法: add <记忆内容>");
                MemoryEvent saved = engine.add(arg);
                yield String.format("已写入 [%s] id=%s topic=%s%n发生: %s | 得知: %s%n内容: %s",
                        saved.eventType(), saved.id(), saved.topicKey(),
                        saved.displayOccurredTime(), saved.displayLearnedTime(), saved.content());
            }
            case "search", "s", "pack", "p", "recall", "r" -> {
                if (arg.isBlank()) {
                    throw new IllegalArgumentException("用法: " + cmd + " <线索> [--k 5] [--tokens 800] [--mode fast|deep] [--rel CO_OCCUR,TEMPORAL] [--entity E1,E2] [--tag T1] [--type CORRECTION]");
                }
                int topK = RecallRequest.DEFAULT_TOP_K;
                int maxTokens = RecallRequest.DEFAULT_MAX_TOKENS;
                com.jinjin.memory.domain.RecallMode mode = com.jinjin.memory.domain.RecallMode.AUTO;
                Set<String> relationKinds = new java.util.LinkedHashSet<>();
                List<String> entityCues = new ArrayList<>();
                Set<String> requiredTags = new java.util.LinkedHashSet<>();
                Set<EventType> eventTypes = new java.util.LinkedHashSet<>();
                List<String> cueParts = new ArrayList<>();
                String[] parts = arg.split("\\s+");
                for (int i = 0; i < parts.length; i++) {
                    if ("--k".equals(parts[i]) && i + 1 < parts.length) {
                        topK = parseInt(parts[++i], topK);
                    } else if ("--tokens".equals(parts[i]) && i + 1 < parts.length) {
                        maxTokens = parseInt(parts[++i], maxTokens);
                    } else if ("--mode".equals(parts[i]) && i + 1 < parts.length) {
                        mode = com.jinjin.memory.domain.RecallMode.parse(parts[++i]);
                    } else if (("--rel".equals(parts[i]) || "--relation".equals(parts[i])) && i + 1 < parts.length) {
                        for (String p : parts[++i].split(",")) if (!p.isBlank()) relationKinds.add(p.trim());
                    } else if (("--entity".equals(parts[i]) || "--entities".equals(parts[i])) && i + 1 < parts.length) {
                        for (String p : parts[++i].split(",")) if (!p.isBlank()) entityCues.add(p.trim());
                    } else if (("--tag".equals(parts[i]) || "--tags".equals(parts[i])) && i + 1 < parts.length) {
                        for (String p : parts[++i].split(",")) if (!p.isBlank()) requiredTags.add(p.trim());
                    } else if (("--type".equals(parts[i]) || "--types".equals(parts[i])) && i + 1 < parts.length) {
                        for (String p : parts[++i].split(",")) {
                            if (!p.isBlank()) eventTypes.add(EventType.valueOf(p.trim().toUpperCase(Locale.ROOT)));
                        }
                    } else {
                        cueParts.add(parts[i]);
                    }
                }
                RecallRequest req = RecallRequest.builder()
                        .cue(String.join(" ", cueParts))
                        .topK(topK)
                        .maxTokens(maxTokens)
                        .mode(mode)
                        .relationKinds(relationKinds)
                        .entityCues(entityCues)
                        .requiredTags(requiredTags)
                        .eventTypes(eventTypes)
                        .build();
                ContextPack pack = engine.selectContext(req);
                if (pack.abstained() || pack.selectedMemories().isEmpty()) {
                    yield "证据不足，已拒绝召回（abstained=true, 0 tokens）。";
                }
                StringBuilder sb = new StringBuilder();
                sb.append(String.format("ContextPack: 选中 %d 条 | mode=%s | %d/%d tokens | truncated=%s%n",
                        pack.selectedMemories().size(), req.mode(), pack.totalEstimatedTokens(), pack.maxTokens(), pack.truncated()));
                for (int i = 0; i < pack.selectedMemories().size(); i++) {
                    SelectedMemory m = pack.selectedMemories().get(i);
                    sb.append(String.format("%n%d. [%s] (%s) score=%.2f ~%dt%n   %s%n   理由: %s",
                            i + 1, m.eventId(), m.eventType(), m.score(), m.estimatedTokens(), m.originalContent(), m.matchReason()));
                    if (!m.recallPath().isEmpty()) {
                        sb.append(String.format("%n   路径: %s", String.join(" -> ", m.recallPath())));
                    }
                    if (m.isSuperseded()) {
                        sb.append(String.format("%n   ⚠ 已被后续更正 [%s]: %s", m.supersededByEventId(), m.latestCorrectionContent()));
                    }
                }
                yield sb.toString();
            }
            case "timeline", "time" -> {
                if (arg.isBlank()) throw new IllegalArgumentException("用法: timeline <主题>");
                List<TimelineEntry> entries = engine.timeline(arg);
                if (entries.isEmpty()) yield "未找到与「" + arg + "」相关的时间轴事件。";
                StringBuilder sb = new StringBuilder("找到 " + entries.size() + " 个时间轴事件：");
                for (int i = 0; i < entries.size(); i++) {
                    TimelineEntry e = entries.get(i);
                    String rel = e.relationToPrevious() == null ? "ROOT" : e.relationToPrevious().name();
                    sb.append(String.format("%n%d. [%s] %s (%s)%n   %s%n   发生: %s | 得知: %s",
                            i + 1, e.event().id(), e.event().eventType(), rel, e.event().content(),
                            e.event().displayOccurredTime(), e.event().displayLearnedTime()));
                }
                yield sb.toString();
            }
            case "recent", "list" -> {
                int limit = parseInt(arg, 10);
                List<MemoryEvent> list = engine.recent(Math.max(1, Math.min(50, limit)));
                if (list.isEmpty()) yield "当前记忆库 (" + ns + ") 为空。";
                StringBuilder sb = new StringBuilder("最近 " + list.size() + " 条记忆：");
                for (int i = 0; i < list.size(); i++) {
                    MemoryEvent e = list.get(i);
                    sb.append(String.format("%n%d. [%s] (%s) #%s  %s",
                            i + 1, e.id(), e.eventType(), e.topicKey(), e.content()));
                }
                yield sb.toString();
            }
            case "delete", "del", "forget" -> {
                if (arg.isBlank()) throw new IllegalArgumentException("用法: delete <记忆ID前缀>");
                boolean deleted = engine.deleteByPrefix(arg);
                yield deleted ? "已软删除记忆: " + arg : "未找到匹配的活跃记忆: " + arg;
            }
            case "stats" -> {
                MemoryStats s = engine.stats();
                yield String.format("namespace=%s | 活跃=%d, 已删=%d, 含向量=%d, 图节点=%d, 图边=%d, 语义侧车=%s",
                        ns, s.activeRecords(), s.deletedRecords(), s.withEmbedding(),
                        s.graphNodes(), s.graphLinks(), s.semanticServiceUp() ? "在线" : "离线");
            }
            case "help" -> """
                    支持语句（支持多行批量执行，# 或 -- 开头为注释）：
                      add <内容>                                     写入一条记忆事件
                      search <线索> [--k 5] [--mode fast|deep]       ContextPack 召回（支持 --rel/--entity/--tag/--type）
                      timeline <主题>                                查看同主题演进时间轴
                      recent [数量]                                  查看最近记忆（默认 10 条）
                      delete <ID前缀>                                软删除一条记忆（同 forget）
                      stats                                          查看当前库统计
                    """.trim();
            default -> throw new IllegalArgumentException("未知语句: " + cmd + "（输入 help 查看支持的命令）");
        };
    }
}
