package com.jinjin.memory.mcp;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.jinjin.memory.application.MemoryRuntime;
import com.jinjin.memory.mcp.core.McpProtocolHandler;
import com.jinjin.memory.mcp.core.McpToolRegistry;
import com.jinjin.memory.mcp.tools.MemoryAddTool;
import com.jinjin.memory.mcp.tools.MemoryRecallTool;
import com.jinjin.memory.mcp.tools.MemoryStatsTool;
import com.jinjin.memory.mcp.tools.MemoryTimelineTool;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;

/**
 * Standalone stdio MCP Server entry point for ChronoEngram.
 * Keeps stdout strictly reserved for JSON-RPC 2.0 frames and redirects any stray System.out to stderr.
 */
public final class McpServerMain {
    private McpServerMain() {
    }

    public static void main(String[] args) throws IOException {
        PrintStream protocolOut = System.out;
        System.setOut(System.err);

        ObjectMapper mapper = new ObjectMapper().registerModule(new JavaTimeModule());

        try (MemoryRuntime runtime = MemoryRuntime.createDefault()) {
            McpToolRegistry registry = new McpToolRegistry().registerAll(List.of(
                    new MemoryAddTool(runtime.commandService()),
                    new MemoryRecallTool(runtime.queryService()),
                    new MemoryTimelineTool(runtime.queryService()),
                    new MemoryStatsTool(runtime.queryService())
            ));
            McpProtocolHandler handler = new McpProtocolHandler(registry, mapper);

            try (BufferedReader reader = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    Optional<String> response = handler.handleMessage(line);
                    if (response.isPresent()) {
                        protocolOut.println(response.get());
                        protocolOut.flush();
                    }
                }
            }
        }
    }
}
