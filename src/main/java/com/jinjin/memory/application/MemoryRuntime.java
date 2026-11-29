package com.jinjin.memory.application;

import com.jinjin.memory.infrastructure.associative.AssociativeMemoryEngine;
import com.jinjin.memory.infrastructure.associative.SparseUnitEncoder;
import com.jinjin.memory.infrastructure.persistence.BenchmarkQuestionWriter;
import com.jinjin.memory.infrastructure.persistence.JsonlAssociativeMemoryRepository;
import com.jinjin.memory.infrastructure.persistence.JsonlMemoryGraphRepository;
import com.jinjin.memory.infrastructure.persistence.JsonlMemoryRepository;
import com.jinjin.memory.infrastructure.persistence.JsonlMemoryTimelineRepository;
import com.jinjin.memory.infrastructure.persistence.MemoryGraphRepository;
import com.jinjin.memory.infrastructure.persistence.MemoryRepository;
import com.jinjin.memory.infrastructure.persistence.MemoryTimelineRepository;
import com.jinjin.memory.infrastructure.persistence.postgres.PostgresConfig;
import com.jinjin.memory.infrastructure.persistence.postgres.PostgresDataSourceFactory;
import com.jinjin.memory.infrastructure.persistence.postgres.PostgresMemoryGraphRepository;
import com.jinjin.memory.infrastructure.persistence.postgres.PostgresMemoryRepository;
import com.jinjin.memory.infrastructure.persistence.postgres.PostgresMemoryTimelineRepository;
import com.jinjin.memory.infrastructure.search.HierarchicalRecallEngine;
import com.jinjin.memory.infrastructure.search.SearchEngine;
import com.jinjin.memory.infrastructure.semantic.SemanticEnricher;
import com.jinjin.memory.infrastructure.semantic.SemanticServiceClient;
import com.jinjin.memory.infrastructure.temporal.EventTemporalParser;
import com.zaxxer.hikari.HikariDataSource;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Optional;
import java.util.logging.Logger;

/**
 * Embedded runtime bootstrap for ChronoEngram core services.
 * Can be mounted by CLI, MCP server, HTTP API, or any Java host without UI/CLI coupling.
 */
public final class MemoryRuntime implements AutoCloseable {
    private static final Logger LOGGER = Logger.getLogger(MemoryRuntime.class.getName());

    private final DefaultMemoryService memoryService;
    private final HikariDataSource postgresDataSource;

    private MemoryRuntime(DefaultMemoryService memoryService, HikariDataSource postgresDataSource) {
        this.memoryService = memoryService;
        this.postgresDataSource = postgresDataSource;
    }

    public static MemoryRuntime createDefault() throws IOException {
        return create(Path.of("data"));
    }

    public static MemoryRuntime create(Path dataDir) throws IOException {
        MemoryRepository repository;
        MemoryGraphRepository graphRepository;
        MemoryTimelineRepository timelineRepository;
        HikariDataSource dataSource = null;

        if (PostgresConfig.isPostgresEnabled()) {
            PostgresConfig pgConfig = PostgresConfig.fromEnvironment();
            dataSource = PostgresDataSourceFactory.create(pgConfig);
            repository = new PostgresMemoryRepository(dataSource, pgConfig);
            graphRepository = new PostgresMemoryGraphRepository(dataSource, pgConfig);
            timelineRepository = new PostgresMemoryTimelineRepository(dataSource, pgConfig);
            LOGGER.info("存储后端已切换为 PostgreSQL (" + pgConfig.jdbcUrl() + ", namespace=" + pgConfig.namespace() + ")");
        } else {
            repository = new JsonlMemoryRepository(dataDir.resolve("memories.jsonl"));
            graphRepository = new JsonlMemoryGraphRepository(dataDir.resolve("graph"));
            timelineRepository = new JsonlMemoryTimelineRepository(dataDir.resolve("timeline"));
        }

        MemoryIndexer indexer = new MemoryIndexer(graphRepository);
        MemoryTimelineIndexer timelineIndexer = new MemoryTimelineIndexer(timelineRepository);
        Optional<SemanticServiceClient> semanticClient = SemanticServiceClient.fromEnvironment();
        semanticClient.ifPresentOrElse(
                client -> {
                    if (client.ping()) {
                        LOGGER.info("语义侧车已连接");
                    } else {
                        LOGGER.warning("语义侧车未响应，将回退到本地规则标注");
                    }
                },
                () -> LOGGER.info("语义侧车已禁用（JINJIN_SEMANTIC_URL=off）")
        );

        SemanticEnricher enricher = new SemanticEnricher(semanticClient);
        HierarchicalRecallEngine recallEngine = new HierarchicalRecallEngine(graphRepository);
        AssociativeMemoryEngine associativeMemory = new AssociativeMemoryEngine(
                new JsonlAssociativeMemoryRepository(dataDir.resolve("associative")),
                new SparseUnitEncoder()
        );

        DefaultMemoryService service = new DefaultMemoryService(
                repository,
                graphRepository,
                indexer,
                timelineIndexer,
                new EventTemporalParser(),
                new TopicKeyResolver(),
                new BenchmarkQuestionWriter(dataDir.resolve("benchmarks").resolve("life-questions.jsonl")),
                enricher,
                semanticClient,
                new SearchEngine(),
                recallEngine,
                associativeMemory,
                dataDir.resolve("keyword-index.jsonl")
        );
        return new MemoryRuntime(service, dataSource);
    }

    public MemoryCommandService commandService() {
        return memoryService;
    }

    public MemoryQueryService queryService() {
        return memoryService;
    }

    @Override
    public void close() {
        if (postgresDataSource != null && !postgresDataSource.isClosed()) {
            postgresDataSource.close();
        }
    }
}
