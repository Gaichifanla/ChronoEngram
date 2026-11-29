package com.jinjin.memory.web;

import com.jinjin.memory.application.MemoryRuntime;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.concurrent.Executors;
import java.util.logging.Logger;

/**
 * Standalone lightweight HTTP Web Console for ChronoEngram.
 * Zero external web framework dependencies; mounts {@link MemoryRuntime} cleanly.
 */
public final class WebConsoleMain {
    private static final Logger LOGGER = Logger.getLogger(WebConsoleMain.class.getName());
    private static final int DEFAULT_PORT = 8720;

    private WebConsoleMain() {
    }

    public static void main(String[] args) throws IOException {
        String host = System.getenv().getOrDefault("CHRONO_WEB_HOST", "127.0.0.1");
        int port = parsePort(System.getenv("CHRONO_WEB_PORT"), DEFAULT_PORT);

        MemoryRuntime runtime = MemoryRuntime.createDefault();
        MemoryHttpHandler handler = new MemoryHttpHandler(runtime.engine());

        HttpServer server = HttpServer.create(new InetSocketAddress(host, port), 0);
        server.createContext("/api/", handler::handleApi);
        server.createContext("/", handler::handleStaticIndex);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());

        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            server.stop(1);
            runtime.close();
        }));

        server.start();
        LOGGER.info("ChronoEngram Web Console 已启动: http://" + host + ":" + port);
    }

    private static int parsePort(String raw, int fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }
}
