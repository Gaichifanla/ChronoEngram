package com.jinjin.memory.application;

import com.jinjin.memory.api.MemoryEngine;
import com.jinjin.memory.domain.MemoryEvent;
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
import com.jinjin.memory.infrastructure.recall.CandidateRetriever;
import com.jinjin.memory.infrastructure.recall.HybridRecallPipeline;
import com.jinjin.memory.infrastructure.recall.InMemoryLexicalRetriever;
import com.jinjin.memory.infrastructure.recall.InMemoryTemporalRetriever;
import com.jinjin.memory.infrastructure.recall.PgTemporalRetriever;
import com.jinjin.memory.infrastructure.recall.PgTrigramRetriever;
import com.jinjin.memory.infrastructure.recall.PgVectorRetriever;
import com.jinjin.memory.infrastructure.recall.TopicTimelineLoader;
import com.jinjin.memory.infrastructure.search.ContextPackSelector;
import com.jinjin.memory.infrastructure.search.HierarchicalRecallEngine;
import com.jinjin.memory.infrastructure.search.SearchEngine;
import com.jinjin.memory.infrastructure.semantic.SemanticEnricher;
import com.jinjin.memory.infrastructure.semantic.SemanticServiceClient;
import com.jinjin.memory.infrastructure.temporal.EventTemporalParser;
import com.zaxxer.hikari.HikariDataSource;

import java.io.IOException;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.logging.Logger;
import java.util.stream.Collectors;

/**
 * Embedded runtime bootstrap for ChronoEngram core services.
 * Wires storage backend, pluggable recall channels, and core services without any CLI/MCP coupling.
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
        SearchEngine searchEngine = new SearchEngine();
        MemoryRepository repository;
        MemoryGraphRepository graphRepository;
        MemoryTimelineRepository timelineRepository;
        List<CandidateRetriever> retrievers;
        TopicTimelineLoader timelineLoader;
        HikariDataSource dataSource = null;

        boolean postgresMode = PostgresConfig.isPostgresEnabled();
        boolean associativeEnabled = PostgresConfig.isAssociativeEnabled(postgresMode);

        if (postgresMode) {
            PostgresConfig pgConfig = PostgresConfig.fromEnvironment();
            dataSource = PostgresDataSourceFactory.create(pgConfig);
            PostgresMemoryRepository pgRepo = new PostgresMemoryRepository(dataSource, pgConfig);
            repository = pgRepo;
            graphRepository = new PostgresMemoryGraphRepository(dataSource, pgConfig);
            timelineRepository = new PostgresMemoryTimelineRepository(dataSource, pgConfig);
            retrievers = List.of(
                    new PgTrigramRetriever(pgRepo),
                    new PgVectorRetriever(pgRepo),
                    new PgTemporalRetriever(pgRepo)
            );
            timelineLoader = topics -> {
                Map<String, List<MemoryEvent>> map = new LinkedHashMap<>();
                for (String topic : topics) {
                    map.put(topic, pgRepo.findByTopicKey(topic));
                }
                return map;
            };
            LOGGER.info("存储后端已切换为 PostgreSQL (" + pgConfig.jdbcUrl() + ", namespace=" + pgConfig.namespace() + ")");
        } else {
            repository = new JsonlMemoryRepository(dataDir.resolve("memories.jsonl"));
            graphRepository = new JsonlMemoryGraphRepository(dataDir.resolve("graph"));
            timelineRepository = new JsonlMemoryTimelineRepository(dataDir.resolve("timeline"));
            retrievers = List.of(
                    new InMemoryLexicalRetriever(repository, searchEngine),
                    new InMemoryTemporalRetriever(repository)
            );
            MemoryRepository repoRef = repository;
            timelineLoader = topics -> repoRef.load().stream()
                    .filter(event -> !event.deleted())
                    .filter(event -> topics.contains(event.topicKey()))
                    .collect(Collectors.groupingBy(MemoryEvent::topicKey));
        }

        HybridRecallPipeline recallPipeline = new HybridRecallPipeline(
                retrievers, timelineLoader, new ContextPackSelector()
        );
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
                searchEngine,
                recallEngine,
                associativeMemory,
                recallPipeline,
                postgresMode ? null : dataDir.resolve("keyword-index.jsonl"),
                associativeEnabled
        );
        return new MemoryRuntime(service, dataSource);
    }

    public MemoryEngine engine() {
        return memoryService;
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
