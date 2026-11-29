package com.jinjin.memory;

import com.jinjin.memory.application.DefaultMemoryService;
import com.jinjin.memory.application.MemoryIndexer;
import com.jinjin.memory.application.MemoryTimelineIndexer;
import com.jinjin.memory.application.TopicKeyResolver;
import com.jinjin.memory.application.MemoryCommandService;
import com.jinjin.memory.application.MemoryQueryService;
import com.jinjin.memory.cli.TerminalLoop;
import com.jinjin.memory.cli.TerminalRenderer;
import com.jinjin.memory.cli.command.DefaultCommandDispatcher;
import com.jinjin.memory.cli.command.DefaultCommandParser;
import com.jinjin.memory.cli.command.DefaultCommandValidator;
import com.jinjin.memory.cli.command.ParsedCommand;
import com.jinjin.memory.cli.command.ValidationResult;
import com.jinjin.memory.cli.command.executor.AddMemoryCommandExecutor;
import com.jinjin.memory.cli.command.executor.DeleteMemoryCommandExecutor;
import com.jinjin.memory.cli.command.executor.HelpCommandExecutor;
import com.jinjin.memory.cli.command.executor.ListMemoryCommandExecutor;
import com.jinjin.memory.cli.command.executor.PackContextCommandExecutor;
import com.jinjin.memory.cli.command.executor.SearchMemoryCommandExecutor;
import com.jinjin.memory.cli.command.executor.SeedBasicKnowledgeCommandExecutor;
import com.jinjin.memory.cli.command.executor.ShowMemoryCommandExecutor;
import com.jinjin.memory.cli.command.executor.EmbedCommandExecutor;
import com.jinjin.memory.cli.command.executor.ReindexGraphCommandExecutor;
import com.jinjin.memory.cli.command.executor.StatsCommandExecutor;
import com.jinjin.memory.cli.command.executor.RecallMemoryCommandExecutor;
import com.jinjin.memory.cli.command.executor.RebuildAssociativeCommandExecutor;
import com.jinjin.memory.cli.command.executor.TimelineCommandExecutor;
import com.jinjin.memory.cli.command.executor.SeedLifeMemoryCommandExecutor;
import com.jinjin.memory.cli.command.executor.SeedCanonicalLifeStoryCommandExecutor;
import com.jinjin.memory.cli.command.executor.ReindexKeywordsCommandExecutor;
import com.jinjin.memory.cli.command.executor.BenchmarkLifeCommandExecutor;
import com.jinjin.memory.infrastructure.associative.AssociativeMemoryEngine;
import com.jinjin.memory.infrastructure.associative.SparseUnitEncoder;
import com.jinjin.memory.infrastructure.persistence.JsonlAssociativeMemoryRepository;
import com.jinjin.memory.infrastructure.persistence.JsonlMemoryGraphRepository;
import com.jinjin.memory.infrastructure.persistence.JsonlMemoryRepository;
import com.jinjin.memory.infrastructure.persistence.JsonlMemoryTimelineRepository;
import com.jinjin.memory.infrastructure.persistence.MemoryGraphRepository;
import com.jinjin.memory.infrastructure.persistence.MemoryRepository;
import com.jinjin.memory.infrastructure.persistence.MemoryTimelineRepository;
import com.jinjin.memory.infrastructure.persistence.BenchmarkQuestionWriter;
import com.jinjin.memory.infrastructure.persistence.postgres.PostgresConfig;
import com.jinjin.memory.infrastructure.persistence.postgres.PostgresDataSourceFactory;
import com.jinjin.memory.infrastructure.persistence.postgres.PostgresMemoryGraphRepository;
import com.jinjin.memory.infrastructure.persistence.postgres.PostgresMemoryRepository;
import com.jinjin.memory.infrastructure.persistence.postgres.PostgresMemoryTimelineRepository;
import com.zaxxer.hikari.HikariDataSource;
import com.jinjin.memory.infrastructure.search.HierarchicalRecallEngine;
import com.jinjin.memory.infrastructure.search.SearchEngine;
import com.jinjin.memory.infrastructure.semantic.SemanticEnricher;
import com.jinjin.memory.infrastructure.semantic.SemanticServiceClient;
import com.jinjin.memory.infrastructure.temporal.EventTemporalParser;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.logging.Logger;

public class Main {
    private static final Logger LOGGER = Logger.getLogger(Main.class.getName());
    private static final Path DATA_FILE = Path.of("data", "memories.jsonl");
    private static final Path GRAPH_DIR = Path.of("data", "graph");
    private static final Path KEYWORD_INDEX_FILE = Path.of("data", "keyword-index.jsonl");
    private static final Path ASSOCIATIVE_DIR = Path.of("data", "associative");
    private static final Path TIMELINE_DIR = Path.of("data", "timeline");
    private static final Path LIFE_BENCHMARK_FILE = Path.of("data", "benchmarks", "life-questions.jsonl");

    public static void main(String[] args) throws IOException {
        AppComponents components = buildComponents();

        if (args.length > 0) {
            runOnce(args, components);
            return;
        }

        new TerminalLoop(
                components.parser(),
                components.validator(),
                components.dispatcher(),
                components.renderer()
        ).run();
    }

    private static void runOnce(String[] args, AppComponents components) {
        ParsedCommand command = components.parser().parse(String.join(" ", args));
        ValidationResult validation = components.validator().validate(command);
        if (!validation.valid()) {
            components.renderer().render(validation.toCommandResult());
            return;
        }
        components.renderer().render(components.dispatcher().dispatch(command));
    }

    private static AppComponents buildComponents() {
        MemoryRepository repository;
        MemoryGraphRepository graphRepository;
        MemoryTimelineRepository timelineRepository;

        if (PostgresConfig.isPostgresEnabled()) {
            PostgresConfig pgConfig = PostgresConfig.fromEnvironment();
            try {
                HikariDataSource dataSource = PostgresDataSourceFactory.create(pgConfig);
                Runtime.getRuntime().addShutdownHook(new Thread(dataSource::close));
                repository = new PostgresMemoryRepository(dataSource, pgConfig);
                graphRepository = new PostgresMemoryGraphRepository(dataSource, pgConfig);
                timelineRepository = new PostgresMemoryTimelineRepository(dataSource, pgConfig);
                LOGGER.info("存储后端已切换为 PostgreSQL (" + pgConfig.jdbcUrl() + ", namespace=" + pgConfig.namespace() + ")");
            } catch (IOException e) {
                throw new IllegalStateException("初始化 PostgreSQL 存储失败，请检查数据库连接与配置", e);
            }
        } else {
            repository = new JsonlMemoryRepository(DATA_FILE);
            graphRepository = new JsonlMemoryGraphRepository(GRAPH_DIR);
            timelineRepository = new JsonlMemoryTimelineRepository(TIMELINE_DIR);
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
                new JsonlAssociativeMemoryRepository(ASSOCIATIVE_DIR),
                new SparseUnitEncoder()
        );
        DefaultMemoryService memoryService;
        try {
            memoryService = new DefaultMemoryService(
                    repository,
                    graphRepository,
                    indexer,
                    timelineIndexer,
                    new EventTemporalParser(),
                    new TopicKeyResolver(),
                    new BenchmarkQuestionWriter(LIFE_BENCHMARK_FILE),
                    enricher,
                    semanticClient,
                    new SearchEngine(),
                    recallEngine,
                    associativeMemory,
                    KEYWORD_INDEX_FILE
            );
        } catch (IOException e) {
            throw new IllegalStateException("无法加载关键词索引", e);
        }
        MemoryCommandService commandService = memoryService;
        MemoryQueryService queryService = memoryService;

        DefaultCommandParser parser = new DefaultCommandParser();
        DefaultCommandValidator validator = new DefaultCommandValidator();
        TerminalRenderer renderer = new TerminalRenderer();
        DefaultCommandDispatcher dispatcher = new DefaultCommandDispatcher(List.of(
                new AddMemoryCommandExecutor(commandService),
                new SearchMemoryCommandExecutor(queryService),
                new PackContextCommandExecutor(queryService),
                new RecallMemoryCommandExecutor(queryService),
                new TimelineCommandExecutor(queryService),
                new ListMemoryCommandExecutor(queryService),
                new ShowMemoryCommandExecutor(queryService),
                new DeleteMemoryCommandExecutor(commandService),
                new SeedBasicKnowledgeCommandExecutor(commandService),
                new SeedLifeMemoryCommandExecutor(commandService),
                new SeedCanonicalLifeStoryCommandExecutor(commandService),
                new ReindexGraphCommandExecutor(commandService),
                new ReindexKeywordsCommandExecutor(commandService),
                new RebuildAssociativeCommandExecutor(commandService),
                new EmbedCommandExecutor(commandService),
                new StatsCommandExecutor(queryService),
                new BenchmarkLifeCommandExecutor(queryService),
                new HelpCommandExecutor()
        ));

        return new AppComponents(parser, validator, dispatcher, renderer);
    }
}
