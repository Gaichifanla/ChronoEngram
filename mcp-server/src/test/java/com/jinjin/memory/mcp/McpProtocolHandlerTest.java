package com.jinjin.memory.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.jinjin.memory.application.MemoryCommandService;
import com.jinjin.memory.application.MemoryQueryService;
import com.jinjin.memory.domain.AssociativeRecallResult;
import com.jinjin.memory.domain.BenchmarkReport;
import com.jinjin.memory.domain.ContextPack;
import com.jinjin.memory.domain.EventType;
import com.jinjin.memory.domain.LifeSeedResult;
import com.jinjin.memory.domain.MemoryEvent;
import com.jinjin.memory.domain.MemoryStats;
import com.jinjin.memory.domain.RecallRequest;
import com.jinjin.memory.domain.SearchResult;
import com.jinjin.memory.domain.SelectedMemory;
import com.jinjin.memory.domain.TemporalPrecision;
import com.jinjin.memory.domain.TemporalRange;
import com.jinjin.memory.domain.TimelineEntry;
import com.jinjin.memory.mcp.core.McpProtocolHandler;
import com.jinjin.memory.mcp.core.McpToolRegistry;
import com.jinjin.memory.mcp.tools.MemoryAddTool;
import com.jinjin.memory.mcp.tools.MemoryRecallTool;
import com.jinjin.memory.mcp.tools.MemoryStatsTool;
import com.jinjin.memory.mcp.tools.MemoryTimelineTool;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

class McpProtocolHandlerTest {

    private final ObjectMapper mapper = new ObjectMapper().registerModule(new JavaTimeModule());

    private McpProtocolHandler newHandler() {
        McpToolRegistry registry = new McpToolRegistry().registerAll(List.of(
                new MemoryAddTool(stubCommands()),
                new MemoryRecallTool(stubQueries()),
                new MemoryTimelineTool(stubQueries()),
                new MemoryStatsTool(stubQueries())
        ));
        return new McpProtocolHandler(registry, mapper);
    }

    @Test
    void handlesInitializeNotificationAndToolsList() throws Exception {
        McpProtocolHandler handler = newHandler();

        String initResp = handler.handleMessage(
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{}}"
        ).orElseThrow();
        JsonNode initNode = mapper.readTree(initResp);
        assertEquals(McpProtocolHandler.PROTOCOL_VERSION, initNode.path("result").path("protocolVersion").asText());
        assertEquals(McpProtocolHandler.SERVER_NAME, initNode.path("result").path("serverInfo").path("name").asText());

        assertTrue(handler.handleMessage("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}").isEmpty());

        String listResp = handler.handleMessage(
                "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}"
        ).orElseThrow();
        JsonNode tools = mapper.readTree(listResp).path("result").path("tools");
        assertEquals(4, tools.size());
    }

    @Test
    void executesMemoryRecallToolAndReturnsContextPackJson() throws Exception {
        McpProtocolHandler handler = newHandler();

        String callResp = handler.handleMessage(
                "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/call\","
                        + "\"params\":{\"name\":\"memory_recall\",\"arguments\":{\"cue\":\"张三离职\",\"top_k\":3,\"max_tokens\":500}}}"
        ).orElseThrow();

        JsonNode root = mapper.readTree(callResp);
        assertFalse(root.path("result").path("isError").asBoolean());
        String text = root.path("result").path("content").get(0).path("text").asText();
        JsonNode pack = mapper.readTree(text);
        assertEquals("张三离职", pack.path("cue").asText());
        assertFalse(pack.path("abstained").asBoolean());
        assertEquals(1, pack.path("selectedMemories").size());
        assertEquals("e2", pack.path("selectedMemories").get(0).path("eventId").asText());
    }

    @Test
    void enforcesValidationAndRejectsDuplicateRegistration() throws Exception {
        McpProtocolHandler handler = newHandler();

        // Missing required 'content' for memory_add
        String invalidResp = handler.handleMessage(
                "{\"jsonrpc\":\"2.0\",\"id\":4,\"method\":\"tools/call\",\"params\":{\"name\":\"memory_add\",\"arguments\":{}}}"
        ).orElseThrow();
        JsonNode invalidRoot = mapper.readTree(invalidResp);
        assertTrue(invalidRoot.path("result").path("isError").asBoolean());
        assertTrue(invalidRoot.path("result").path("content").get(0).path("text").asText().contains("content"));

        // Duplicate registration must fail fast
        McpToolRegistry registry = new McpToolRegistry().register(new MemoryStatsTool(stubQueries()));
        assertThrows(IllegalStateException.class, () -> registry.register(new MemoryStatsTool(stubQueries())));
    }

    @Test
    void returnsToolErrorForUnknownTool() throws Exception {
        McpProtocolHandler handler = newHandler();
        String callResp = handler.handleMessage(
                "{\"jsonrpc\":\"2.0\",\"id\":5,\"method\":\"tools/call\",\"params\":{\"name\":\"non_existent\"}}"
        ).orElseThrow();
        JsonNode root = mapper.readTree(callResp);
        assertTrue(root.path("result").path("isError").asBoolean());
    }

    private static MemoryCommandService stubCommands() {
        return new MemoryCommandService() {
            @Override
            public MemoryEvent add(String content) {
                Instant now = Instant.parse("2026-11-29T10:00:00Z");
                return new MemoryEvent("e1", "张三离职", EventType.OBSERVATION, content, content,
                        List.of(), List.of("张三"), "", "", "", List.of(),
                        TemporalRange.point(now, TemporalPrecision.EXACT, "", 1.0), now, "user", 1.0, false);
            }

            @Override public boolean deleteByPrefix(String idPrefix) { return false; }
            @Override public int seedBasicKnowledge(int count) { return 0; }
            @Override public LifeSeedResult seedLifeMemories(int count) { return null; }
            @Override public int seedCanonicalLifeStory() { return 0; }
            @Override public int reindexGraph() { return 0; }
            @Override public int reindexKeywords() { return 0; }
            @Override public int rebuildAssociativeMemory() { return 0; }
            @Override public int backfillEmbeddings(int limit, boolean force) { return 0; }
        };
    }

    private static MemoryQueryService stubQueries() {
        return new MemoryQueryService() {
            @Override
            public ContextPack selectContext(RecallRequest request) {
                Instant now = Instant.parse("2026-11-29T10:00:00Z");
                SelectedMemory item = new SelectedMemory(
                        "e2", "张三离职", EventType.CORRECTION,
                        "更正：张三实际离职日期是2026年11月18日。",
                        TemporalRange.point(now, TemporalPrecision.DAY, "2026年11月18日", 1.0),
                        now, "user", 91.5, 1.0, "时间轴最新更正置顶", List.of("张三离职"),
                        "", "", 48
                );
                return new ContextPack(request.cue(), List.of(item), 48, request.maxTokens(), false, false);
            }

            @Override public List<MemoryEvent> list() { return List.of(); }
            @Override public Optional<MemoryEvent> findByPrefix(String idPrefix) { return Optional.empty(); }
            @Override public List<SearchResult> search(String query, int limit) { return List.of(); }
            @Override public List<AssociativeRecallResult> recall(String query, int limit) { return List.of(); }
            @Override public List<TimelineEntry> timeline(String query) { return List.of(); }
            @Override public BenchmarkReport benchmarkLife() { return null; }
            @Override public MemoryStats stats() {
                return new MemoryStats(1, 1, 0, 0, 0, 0, 0, 0, 0, 0, false, 0, false, 0, 0, 0);
            }
        };
    }
}
