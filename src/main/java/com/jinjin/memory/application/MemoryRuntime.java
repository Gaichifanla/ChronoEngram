package com.jinjin.memory.application;

import com.jinjin.memory.api.MemoryEngine;
import com.jinjin.memory.domain.MemoryEvent;
import com.jinjin.memory.infrastructure.associative.AssociativeConsolidator;
import com.jinjin.memory.infrastructure.associative.AssociativeMemoryEngine;
import com.jinjin.memory.infrastructure.associative.ConsolidationScheduler;
import com.jinjin.memory.infrastructure.associative.SparseUnitEncoder;
import com.jinjin.memory.infrastructure.persistence.AssociativeMemoryRepository;
import com.jinjin.memory.infrastructure.persistence.BenchmarkQuestionWriter;
import com.jinjin.memory.infrastructure.persistence.JsonlAssociativeMemoryRepository;
import com.jinjin.memory.infrastructure.persistence.JsonlMemoryGraphRepository;
import com.jinjin.memory.infrastructure.persistence.JsonlMemoryRepository;
import com.jinjin.memory.infrastructure.persistence.JsonlMemoryTimelineRepository;
import com.jinjin.memory.infrastructure.persistence.MemoryGraphRepository;
import com.jinjin.memory.infrastructure.persistence.MemoryRepository;
import com.jinjin.memory.infrastructure.persistence.MemoryTimelineRepository;
import com.jinjin.memory.infrastructure.persistence.postgres.PostgresAssociativeMemoryRepository;
import com.jinjin.memory.infrastructure.persistence.postgres.PostgresConfig;
import com.jinjin.memory.infrastructure.persistence.postgres.PostgresDataSourceFactory;
import com.jinjin.memory.infrastructure.persistence.postgres.PostgresMemoryGraphRepository;
import com.jinjin.memory.infrastructure.persistence.postgres.PostgresMemoryRepository;
import com.jinjin.memory.infrastructure.persistence.postgres.PostgresMemoryTimelineRepository;
import com.jinjin.memory.infrastructure.recall.AssociativeRetriever;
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
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Logger;
import java.util.stream.Collectors;

/**
 * Embedded runtime bootstrap for ChronoEngram core services.
 * Wires lossless storage backend, database-native sparse associative index as primary recall channel,
 * and LSM-style associative consolidation across PostgreSQL and JSONL backends.
 */
public final class MemoryRuntime implements AutoCloseable {
    private static final Logger LOGGER = Logger.getLogger(MemoryRuntime.class.getName());

    private final DefaultMemoryService memoryService;
    private final AssociativeConsolidator defaultConsolidator;
    private final ConsolidationScheduler embeddedScheduler;
    private final HikariDataSource postgresDataSource;
    private final PostgresConfig pgConfig;
    private final Path dataDir;
    private final boolean associativeEnabled;
    private final boolean vectorEnabled;
    private final Map<String, MemoryEngine> enginesByNamespace = new ConcurrentHashMap<>();
    private final Map<String, AssociativeConsolidator> consolidatorsByNamespace = new ConcurrentHashMap<>();

    private MemoryRuntime(
            DefaultMemoryService memoryService,
            AssociativeConsolidator defaultConsolidator,
            ConsolidationScheduler embeddedScheduler,
            HikariDataSource postgresDataSource,
            PostgresConfig pgConfig,
            Path dataDir,
            boolean associativeEnabled,
            boolean vectorEnabled
    ) {
        this.memoryService = memoryService;
        this.defaultConsolidator = defaultConsolidator;
        this.embeddedScheduler = embeddedScheduler;
        this.postgresDataSource = postgresDataSource;
        this.pgConfig = pgConfig;
        this.dataDir = dataDir;
        this.associativeEnabled = associativeEnabled;
        this.vectorEnabled = vectorEnabled;
        String defaultNs = pgConfig != null ? pgConfig.namespace() : "local";
        this.enginesByNamespace.put(defaultNs, memoryService);
        this.consolidatorsByNamespace.put(defaultNs, defaultConsolidator);
    }

    public static MemoryRuntime createDefault() throws IOException {
        return create(Path.of("data"));
    }

    public static MemoryRuntime create(Path dataDir) throws IOException {
        SearchEngine searchEngine = new SearchEngine();
        MemoryRepository repository;
        MemoryGraphRepository graphRepository;
        MemoryTimelineRepository timelineRepository;
        AssociativeMemoryRepository associativeRepository;
        AssociativeMemoryEngine associativeMemory;
        AssociativeConsolidator consolidator;
        List<CandidateRetriever> retrievers = new ArrayList<>();
        TopicTimelineLoader timelineLoader;
        HikariDataSource dataSource = null;

        boolean postgresMode = PostgresConfig.isPostgresEnabled();
        boolean associativeEnabled = PostgresConfig.isAssociativeEnabled(postgresMode);
        boolean vectorEnabled = PostgresConfig.isVectorEnabled();
        PostgresConfig pgConfig = null;

        if (postgresMode) {
            pgConfig = PostgresConfig.fromEnvironment();
            dataSource = PostgresDataSourceFactory.create(pgConfig);
            PostgresMemoryRepository pgRepo = new PostgresMemoryRepository(dataSource, pgConfig);
            repository = pgRepo;
            graphRepository = new PostgresMemoryGraphRepository(dataSource, pgConfig);
            timelineRepository = new PostgresMemoryTimelineRepository(dataSource, pgConfig);
            associativeRepository = new PostgresAssociativeMemoryRepository(dataSource, pgConfig);
            associativeMemory = new AssociativeMemoryEngine(associativeRepository, new SparseUnitEncoder());

            if (associativeEnabled) {
                retrievers.add(new AssociativeRetriever(associativeMemory, pgRepo));
            }
            retrievers.add(new PgTrigramRetriever(pgRepo));
            retrievers.add(new PgTemporalRetriever(pgRepo));
            if (vectorEnabled) {
                retrievers.add(new PgVectorRetriever(pgRepo));
            }
            timelineLoader = topics -> {
                Map<String, List<MemoryEvent>> map = new LinkedHashMap<>();
                for (String topic : topics) {
                    map.put(topic, pgRepo.findByTopicKey(topic));
                }
                return map;
            };
            LOGGER.info("存储后端已切换为 PostgreSQL (" + pgConfig.jdbcUrl()
                    + ", namespace=" + pgConfig.namespace()
                    + ", associative=" + associativeEnabled
                    + ", vector=" + vectorEnabled + ")");
        } else {
            repository = new JsonlMemoryRepository(dataDir.resolve("memories.jsonl"));
            graphRepository = new JsonlMemoryGraphRepository(dataDir.resolve("graph"));
            timelineRepository = new JsonlMemoryTimelineRepository(dataDir.resolve("timeline"));
            associativeRepository = new JsonlAssociativeMemoryRepository(dataDir.resolve("associative"));
            associativeMemory = new AssociativeMemoryEngine(associativeRepository, new SparseUnitEncoder());

            if (associativeEnabled) {
                retrievers.add(new AssociativeRetriever(associativeMemory, repository));
            }
            retrievers.add(new InMemoryLexicalRetriever(repository, searchEngine));
            retrievers.add(new InMemoryTemporalRetriever(repository));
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
        HierarchicalRecallEngine recallEngine = new HierarchicalRecallEngine(graphRepository);
        String consolidatorNamespace = postgresMode ? pgConfig.namespace() : "local";
        consolidator = new AssociativeConsolidator(
                consolidatorNamespace, repository, timelineRepository, associativeRepository, associativeMemory,
                indexer, recallEngine::invalidate
        );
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
                consolidator,
                recallPipeline,
                postgresMode ? null : dataDir.resolve("keyword-index.jsonl"),
                associativeEnabled
        );

        MemoryRuntime runtime = new MemoryRuntime(
                service, consolidator, null, dataSource, pgConfig, dataDir, associativeEnabled, vectorEnabled
        );
        if (associativeEnabled && PostgresConfig.isConsolidationEmbedded()) {
            ConsolidationScheduler scheduler = new ConsolidationScheduler(
                    () -> {
                        List<AssociativeConsolidator> list = new ArrayList<>();
                        for (String ns : runtime.listNamespaces().keySet()) {
                            list.add(runtime.consolidatorForNamespace(ns));
                        }
                        return list.isEmpty() ? List.of(runtime.consolidator()) : list;
                    },
                    PostgresConfig.consolidationIntervalSeconds() * 1000L,
                    PostgresConfig.consolidationMajorEvery()
            );
            scheduler.start();
            return new MemoryRuntime(
                    service, consolidator, scheduler, dataSource, pgConfig, dataDir, associativeEnabled, vectorEnabled
            );
        }
        return runtime;
    }

    public MemoryEngine engine() {
        return memoryService;
    }

    public AssociativeConsolidator consolidator() {
        return defaultConsolidator;
    }

    /**
     * Returns a {@link MemoryEngine} scoped to the requested namespace, reusing the shared PG connection pool.
     */
    public MemoryEngine engineForNamespace(String namespace) throws IOException {
        if (postgresDataSource == null || pgConfig == null || namespace == null || namespace.isBlank()) {
            return memoryService;
        }
        String ns = namespace.trim();
        MemoryEngine cached = enginesByNamespace.get(ns);
        if (cached != null) {
            return cached;
        }
        initScopedNamespace(ns);
        return enginesByNamespace.get(ns);
    }

    public AssociativeConsolidator consolidatorForNamespace(String namespace) throws IOException {
        if (postgresDataSource == null || pgConfig == null || namespace == null || namespace.isBlank()) {
            return defaultConsolidator;
        }
        String ns = namespace.trim();
        AssociativeConsolidator cached = consolidatorsByNamespace.get(ns);
        if (cached != null) {
            return cached;
        }
        initScopedNamespace(ns);
        return consolidatorsByNamespace.get(ns);
    }

    private void initScopedNamespace(String ns) throws IOException {
        PostgresConfig scoped = new PostgresConfig(
                pgConfig.jdbcUrl(), pgConfig.username(), pgConfig.password(),
                ns, pgConfig.userId(), pgConfig.agentId(), pgConfig.maxPoolSize(), false
        );
        PostgresMemoryRepository pgRepo = new PostgresMemoryRepository(postgresDataSource, scoped);
        MemoryGraphRepository graphRepo = new PostgresMemoryGraphRepository(postgresDataSource, scoped);
        MemoryTimelineRepository timelineRepo = new PostgresMemoryTimelineRepository(postgresDataSource, scoped);
        AssociativeMemoryRepository assocRepo = new PostgresAssociativeMemoryRepository(postgresDataSource, scoped);
        AssociativeMemoryEngine assocEngine = new AssociativeMemoryEngine(assocRepo, new SparseUnitEncoder());
        MemoryIndexer scopedIndexer = new MemoryIndexer(graphRepo);
        HierarchicalRecallEngine scopedRecallEngine = new HierarchicalRecallEngine(graphRepo);
        AssociativeConsolidator scopedConsolidator = new AssociativeConsolidator(
                ns, pgRepo, timelineRepo, assocRepo, assocEngine, scopedIndexer, scopedRecallEngine::invalidate
        );

        List<CandidateRetriever> retrievers = new ArrayList<>();
        if (associativeEnabled) {
            retrievers.add(new AssociativeRetriever(assocEngine, pgRepo));
        }
        retrievers.add(new PgTrigramRetriever(pgRepo));
        retrievers.add(new PgTemporalRetriever(pgRepo));
        if (vectorEnabled) {
            retrievers.add(new PgVectorRetriever(pgRepo));
        }

        TopicTimelineLoader timelineLoader = topics -> {
            Map<String, List<MemoryEvent>> map = new LinkedHashMap<>();
            for (String topic : topics) {
                map.put(topic, pgRepo.findByTopicKey(topic));
            }
            return map;
        };
        Optional<SemanticServiceClient> semanticClient = SemanticServiceClient.fromEnvironment();
        DefaultMemoryService scopedService = new DefaultMemoryService(
                pgRepo,
                graphRepo,
                scopedIndexer,
                new MemoryTimelineIndexer(timelineRepo),
                new EventTemporalParser(),
                new TopicKeyResolver(),
                new BenchmarkQuestionWriter(dataDir.resolve("benchmarks").resolve("life-questions.jsonl")),
                new SemanticEnricher(semanticClient),
                semanticClient,
                new SearchEngine(),
                scopedRecallEngine,
                assocEngine,
                scopedConsolidator,
                new HybridRecallPipeline(retrievers, timelineLoader, new ContextPackSelector()),
                null,
                associativeEnabled
        );
        enginesByNamespace.putIfAbsent(ns, scopedService);
        consolidatorsByNamespace.putIfAbsent(ns, scopedConsolidator);
    }

    public Map<String, Long> listNamespaces() throws IOException {
        if (postgresDataSource == null || pgConfig == null) {
            return Map.of("local", (long) memoryService.list().size());
        }
        Map<String, Long> counts = new LinkedHashMap<>(
                new PostgresMemoryRepository(postgresDataSource, pgConfig).countActiveByNamespace()
        );
        counts.putIfAbsent(pgConfig.namespace(), 0L);
        return counts;
    }

    public String defaultNamespace() {
        return pgConfig != null ? pgConfig.namespace() : "local";
    }

    public MemoryCommandService commandService() {
        return memoryService;
    }

    public MemoryQueryService queryService() {
        return memoryService;
    }

    @Override
    public void close() {
        if (embeddedScheduler != null) {
            embeddedScheduler.close();
        }
        for (AssociativeConsolidator consolidator : consolidatorsByNamespace.values()) {
            consolidator.flushPendingTouches();
        }
        if (postgresDataSource != null && !postgresDataSource.isClosed()) {
            postgresDataSource.close();
        }
    }
}
