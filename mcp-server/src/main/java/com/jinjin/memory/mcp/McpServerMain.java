package com.jinjin.memory.mcp;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.jinjin.memory.application.MemoryRuntime;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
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

        ObjectMapper mapper = new ObjectMapper();
        mapper.registerModule(new JavaTimeModule());

        try (MemoryRuntime runtime = MemoryRuntime.createDefault()) {
            MemoryMcpTools tools = new MemoryMcpTools(runtime.commandService(), runtime.queryService(), mapper);
            McpProtocolHandler handler = new McpProtocolHandler(tools, mapper);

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
