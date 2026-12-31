package com.jinjin.memory;

import com.jinjin.memory.infrastructure.associative.AssociativeBenchmarkRunner;
import com.jinjin.memory.infrastructure.associative.AssociativeBenchmarkRunner.BenchmarkConfig;
import com.jinjin.memory.infrastructure.associative.AssociativeBenchmarkRunner.BenchmarkReport;
import com.jinjin.memory.infrastructure.persistence.JsonlAssociativeMemoryRepository;
import com.jinjin.memory.infrastructure.persistence.JsonlMemoryRepository;
import com.jinjin.memory.infrastructure.persistence.JsonlMemoryTimelineRepository;
import com.jinjin.memory.infrastructure.persistence.postgres.PostgresAssociativeMemoryRepository;
import com.jinjin.memory.infrastructure.persistence.postgres.PostgresConfig;
import com.jinjin.memory.infrastructure.persistence.postgres.PostgresDataSourceFactory;
import com.jinjin.memory.infrastructure.persistence.postgres.PostgresMemoryRepository;
import com.jinjin.memory.infrastructure.persistence.postgres.PostgresMemoryTimelineRepository;
import com.zaxxer.hikari.HikariDataSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Map;
import java.util.stream.Stream;

/**
 * Standalone benchmark CLI for stress-testing ChronoEngram's sparse associative engine at scale.
 *
 * Usage:
 *   --events <n>           Number of events to generate (default: 100000)
 *   --backend <jsonl|pg>   Storage backend to benchmark (default: jsonl)
 *   --no-major             Skip Major Compaction phase
 *   --keep-data            Keep temporary benchmark directory / PostgreSQL namespace after run
 */
public final class AssociativeBenchmarkMain {
    private AssociativeBenchmarkMain() {
    }

    public static void main(String[] args) throws IOException {
        int events = 100_000;
        String backend = "jsonl";
        boolean runMajor = true;
        boolean keepData = false;

        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--events" -> {
                    if (i + 1 < args.length) {
                        events = Math.max(100, Integer.parseInt(args[++i]));
                    }
                }
                case "--backend" -> {
                    if (i + 1 < args.length) {
                        backend = args[++i].trim().toLowerCase();
                    }
                }
                case "--no-major" -> runMajor = false;
                case "--keep-data" -> keepData = true;
                default -> {
                    // ignore unknown args
                }
            }
        }

        BenchmarkConfig base = BenchmarkConfig.defaultScale(events);
        BenchmarkConfig config = new BenchmarkConfig(
                base.totalEvents(),
                base.chainsPerCategory(),
                base.incrementalWrites(),
                base.queryRepeats(),
                runMajor,
                base.seed()
        );

        AssociativeBenchmarkRunner runner = new AssociativeBenchmarkRunner();
        if ("pg".equals(backend) || "postgres".equals(backend) || "postgresql".equals(backend)) {
            runPostgresBenchmark(runner, config, keepData);
        } else {
            runJsonlBenchmark(runner, config, keepData);
        }
    }

    private static void runJsonlBenchmark(
            AssociativeBenchmarkRunner runner,
            BenchmarkConfig config,
            boolean keepData
    ) throws IOException {
        Path tempDir = Files.createTempDirectory("chrono-engram-bench-");
        try {
            JsonlMemoryRepository memoryRepo = new JsonlMemoryRepository(tempDir.resolve("memory.jsonl"));
            JsonlMemoryTimelineRepository timelineRepo = new JsonlMemoryTimelineRepository(tempDir.resolve("timeline"));
            JsonlAssociativeMemoryRepository assocRepo = new JsonlAssociativeMemoryRepository(tempDir.resolve("associative"));

            BenchmarkReport report = runner.run(
                    "JSONL (Inverted Index + Sorted Outgoing Cache)",
                    "bench-jsonl",
                    memoryRepo,
                    timelineRepo,
                    assocRepo,
                    config
            );
            System.out.println(report.formatMarkdown());
            System.out.printf("Storage dir: %s (total disk: %.2f MB)%n", tempDir, dirSizeMb(tempDir));
        } finally {
            if (!keepData) {
                deleteRecursively(tempDir);
            }
        }
    }

    private static void runPostgresBenchmark(
            AssociativeBenchmarkRunner runner,
            BenchmarkConfig config,
            boolean keepData
    ) throws IOException {
        String benchNamespace = "bench_" + System.currentTimeMillis();
        PostgresConfig base = PostgresConfig.fromEnvironment();
        PostgresConfig pgConfig = new PostgresConfig(
                base.jdbcUrl(),
                base.username(),
                base.password(),
                benchNamespace,
                base.userId(),
                base.agentId(),
                base.maxPoolSize(),
                base.autoInitSchema()
        );

        try (HikariDataSource ds = PostgresDataSourceFactory.create(pgConfig)) {
            PostgresMemoryRepository memoryRepo = new PostgresMemoryRepository(ds, pgConfig);
            PostgresMemoryTimelineRepository timelineRepo = new PostgresMemoryTimelineRepository(ds, pgConfig);
            PostgresAssociativeMemoryRepository assocRepo = new PostgresAssociativeMemoryRepository(ds, pgConfig);

            try {
                BenchmarkReport report = runner.run(
                        "PostgreSQL 16 (Single-Round-Trip Recursive CTE)",
                        benchNamespace,
                        memoryRepo,
                        timelineRepo,
                        assocRepo,
                        config
                );
                System.out.println(report.formatMarkdown());
            } finally {
                if (!keepData) {
                    cleanupPostgresNamespace(ds, benchNamespace);
                }
            }
        }
    }

    private static void cleanupPostgresNamespace(HikariDataSource ds, String namespace) {
        String[] tables = {
                "assoc_engram_postings",
                "assoc_synapses",
                "assoc_units",
                "assoc_compaction_state",
                "memory_event_relations",
                "memory_events"
        };
        try (Connection conn = ds.getConnection()) {
            for (String table : tables) {
                try (PreparedStatement ps = conn.prepareStatement("DELETE FROM " + table + " WHERE namespace = ?")) {
                    ps.setString(1, namespace);
                    ps.executeUpdate();
                } catch (SQLException ignored) {
                    // table may not exist or already empty
                }
            }
        } catch (SQLException ignored) {
            // best-effort cleanup
        }
    }

    private static double dirSizeMb(Path dir) throws IOException {
        try (Stream<Path> walk = Files.walk(dir)) {
            long bytes = walk.filter(Files::isRegularFile)
                    .mapToLong(p -> {
                        try {
                            return Files.size(p);
                        } catch (IOException e) {
                            return 0L;
                        }
                    })
                    .sum();
            return bytes / (1024.0 * 1024.0);
        }
    }

    private static void deleteRecursively(Path dir) {
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException ignored) {
                }
            });
        } catch (IOException ignored) {
        }
    }
}
