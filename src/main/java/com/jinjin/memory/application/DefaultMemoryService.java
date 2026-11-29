package com.jinjin.memory.application;

import com.jinjin.memory.domain.ContextPack;
import com.jinjin.memory.domain.MemoryLayer;
import com.jinjin.memory.domain.MemoryNode;
import com.jinjin.memory.domain.MemoryEvent;
import com.jinjin.memory.domain.MemoryStats;
import com.jinjin.memory.domain.RecallRequest;
import com.jinjin.memory.domain.SearchResult;
import com.jinjin.memory.domain.AssociativeRecallResult;
import com.jinjin.memory.domain.AssociativeMemoryStats;
import com.jinjin.memory.domain.MemoryEventRelation;
import com.jinjin.memory.domain.TimelineEntry;
import com.jinjin.memory.domain.EventType;
import com.jinjin.memory.domain.TemporalPrecision;
import com.jinjin.memory.domain.TemporalRange;
import com.jinjin.memory.domain.LifeSeedResult;
import com.jinjin.memory.domain.BenchmarkQuestion;
import com.jinjin.memory.domain.BenchmarkReport;
import com.jinjin.memory.domain.BenchmarkCategoryResult;
import com.jinjin.memory.infrastructure.associative.AssociativeMemoryEngine;
import com.jinjin.memory.infrastructure.persistence.MemoryGraphRepository;
import com.jinjin.memory.infrastructure.persistence.MemoryRepository;
import com.jinjin.memory.infrastructure.persistence.BenchmarkQuestionWriter;
import com.jinjin.memory.infrastructure.persistence.postgres.PostgresMemoryRepository;
import com.jinjin.memory.infrastructure.temporal.EventTemporalParser;
import com.jinjin.memory.infrastructure.search.ContextPackSelector;
import com.jinjin.memory.infrastructure.search.HierarchicalRecallEngine;
import com.jinjin.memory.infrastructure.search.KeywordIndex;
import com.jinjin.memory.infrastructure.search.SearchEngine;
import com.jinjin.memory.infrastructure.search.SearchMerger;
import com.jinjin.memory.infrastructure.search.RecallQueryNormalizer;
import com.jinjin.memory.infrastructure.search.SearchResultDeduplicator;
import com.jinjin.memory.infrastructure.semantic.EmbedItem;
import com.jinjin.memory.infrastructure.semantic.SemanticEnricher;
import com.jinjin.memory.infrastructure.semantic.SemanticServiceClient;
import com.jinjin.memory.infrastructure.semantic.SemanticUnderstanding;
import com.jinjin.memory.infrastructure.tagging.AutoTagger;
import com.jinjin.memory.infrastructure.util.SnowflakeIdGenerator;
import com.jinjin.memory.infrastructure.util.TitleGenerator;
import com.jinjin.memory.infrastructure.util.TextNormalizer;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.LinkedHashMap;

public class DefaultMemoryService implements MemoryCommandService, MemoryQueryService {
    private static final int EMBED_BATCH_SIZE = 32;
    private static final int SEARCH_CANDIDATE_CAP = 6000;
    private static final int SEARCH_RECENT_FALLBACK = 4000;

    private final MemoryRepository repository;
    private final MemoryGraphRepository graphRepository;
    private final MemoryIndexer indexer;
    private final MemoryTimelineIndexer timelineIndexer;
    private final EventTemporalParser temporalParser;
    private final TopicKeyResolver topicKeyResolver;
    private final BenchmarkQuestionWriter benchmarkQuestionWriter;
    private final SemanticEnricher enricher;
    private final Optional<SemanticServiceClient> semanticClient;
    private final SearchEngine searchEngine;
    private final HierarchicalRecallEngine recallEngine;
    private final AssociativeMemoryEngine associativeMemory;
    private final Path keywordIndexFile;
    private final AutoTagger fallbackTagger = new AutoTagger();
    private final ContextPackSelector contextPackSelector = new ContextPackSelector();
    private final SnowflakeIdGenerator idGenerator;

    private KeywordIndex keywordIndex = new KeywordIndex(Map.of());

    public DefaultMemoryService(
            MemoryRepository repository,
            MemoryGraphRepository graphRepository,
            MemoryIndexer indexer,
            MemoryTimelineIndexer timelineIndexer,
            EventTemporalParser temporalParser,
            TopicKeyResolver topicKeyResolver,
            BenchmarkQuestionWriter benchmarkQuestionWriter,
            SemanticEnricher enricher,
            Optional<SemanticServiceClient> semanticClient,
            SearchEngine searchEngine,
            HierarchicalRecallEngine recallEngine,
            AssociativeMemoryEngine associativeMemory,
            Path keywordIndexFile
    ) throws IOException {
        this.repository = repository;
        this.graphRepository = graphRepository;
        this.indexer = indexer;
        this.timelineIndexer = timelineIndexer;
        this.temporalParser = temporalParser;
        this.topicKeyResolver = topicKeyResolver;
        this.benchmarkQuestionWriter = benchmarkQuestionWriter;
        this.enricher = enricher;
        this.semanticClient = semanticClient;
        this.searchEngine = searchEngine;
        this.recallEngine = recallEngine;
        this.associativeMemory = associativeMemory;
        this.keywordIndexFile = keywordIndexFile;
        this.keywordIndex = KeywordIndex.load(keywordIndexFile);
        this.idGenerator = SnowflakeIdGenerator.defaultGenerator();
    }

    @Override
    public MemoryEvent add(String content) throws IOException {
        String cleaned = content.trim();
        Instant learnedAt = Instant.now();
        MemoryEvent draft = enricher.enrich(
                idGenerator.nextIdString(), cleaned, temporalParser.parse(cleaned, learnedAt), learnedAt
        );
        MemoryEvent record = draft.withTopicKey(topicKeyResolver.resolve(draft));
        Optional<MemoryEvent> previous = repository.findLatestByTopic(record.topicKey());
        repository.append(record);
        timelineIndexer.index(record, previous);
        indexer.index(record);
        recallEngine.invalidate();
        associativeMemory.learn(record);
        return record;
    }

    @Override
    public int seedBasicKnowledge(int count) throws IOException {
        List<MemoryEvent> records = new ArrayList<>(count);
        for (int i = 1; i <= count; i++) {
            records.add(createSeedRecord(BasicKnowledgeGenerator.content(i)));
        }
        repository.appendAll(records);
        indexer.index(records);
        recallEngine.invalidate();
        associativeMemory.learn(records);
        refreshKeywordIndex();
        return records.size();
    }

    @Override
    public LifeSeedResult seedLifeMemories(int count) throws IOException {
        boolean alreadySeeded = repository.load().stream()
                .anyMatch(event -> event.source().startsWith("seed-life"));
        if (alreadySeeded) {
            throw new IllegalStateException("人生数据集已经灌入；为避免重复，本命令不会再次写入。");
        }

        System.out.printf("正在生成国内人生记忆数据集，共 %d 条...%n", count);
        GeneratedLifeDataset dataset = new LifeMemoryDatasetGenerator(idGenerator).generate(count);
        benchmarkQuestionWriter.write(dataset.questions());

        System.out.println("正在写入原始事件...");
        repository.appendAll(dataset.events());

        System.out.println("正在增量构建分层图...");
        indexer.index(dataset.events());
        recallEngine.invalidate();

        System.out.println("正在训练联想记忆网络...");
        associativeMemory.learn(dataset.events());

        System.out.println("正在重建主题时间轴...");
        timelineIndexer.rebuild(list());

        System.out.println("正在刷新关键词索引...");
        refreshKeywordIndex();

        return new LifeSeedResult(
                dataset.events().size(),
                dataset.questions().size(),
                benchmarkQuestionWriter.file().toString()
        );
    }

    @Override
    public int seedCanonicalLifeStory() throws IOException {
        boolean alreadySeeded = repository.load().stream()
                .anyMatch(event -> event.source().equals("seed-life-story"));
        if (alreadySeeded) {
            throw new IllegalStateException("陈明人生主时间线已经写入；本命令不会重复写入。");
        }

        List<MemoryEvent> events = new CanonicalLifeStoryGenerator(idGenerator).generate();
        repository.appendAll(events);
        indexer.index(events);
        recallEngine.invalidate();
        associativeMemory.learn(events);
        timelineIndexer.rebuild(list());
        refreshKeywordIndex();
        return events.size();
    }

    @Override
    public int reindexGraph() throws IOException {
        List<MemoryEvent> records = list();
        int total = records.size();
        System.out.printf("开始重建分层图，共 %d 条记忆...%n", total);
        long started = System.currentTimeMillis();

        indexer.rebuild(records, (done, all) -> {
            if (done == all || done % 1000 == 0) {
                System.out.printf("  建图进度 %d / %d%n", done, all);
            }
        });
        recallEngine.invalidate();

        System.out.println("正在重建主题时间轴...");
        int timelineRelations = timelineIndexer.rebuild(records);

        System.out.println("正在构建关键词倒排索引...");
        keywordIndex = KeywordIndex.build(records);
        keywordIndex.save(keywordIndexFile);

        long elapsed = System.currentTimeMillis() - started;
        System.out.printf(
                "完成：节点 %d，边 %d，时间轴关系 %d，索引词条 %d，耗时 %.1fs%n",
                graphRepository.loadNodes().size(),
                graphRepository.loadLinks().size(),
                timelineRelations,
                keywordIndex.termCount(),
                elapsed / 1000.0
        );
        return records.size();
    }

    @Override
    public int reindexKeywords() throws IOException {
        List<MemoryEvent> records = list();
        System.out.printf("开始重建关键词索引，共 %d 条记忆...%n", records.size());
        long started = System.currentTimeMillis();
        keywordIndex = KeywordIndex.build(records);
        keywordIndex.save(keywordIndexFile);
        System.out.printf("关键词索引完成：词条 %d，耗时 %.1fs%n",
                keywordIndex.termCount(), (System.currentTimeMillis() - started) / 1000.0);
        return records.size();
    }

    @Override
    public int rebuildAssociativeMemory() throws IOException {
        List<MemoryEvent> records = list();
        System.out.printf("开始重建联想记忆网络，共 %d 条记忆...%n", records.size());
        long started = System.currentTimeMillis();
        int learned = associativeMemory.rebuild(records, (done, all) -> {
            if (done == all || done % 10_000 == 0) {
                System.out.printf("  学习进度 %d / %d%n", done, all);
            }
        });
        System.out.printf("联想记忆网络完成，Engram %d，耗时 %.1fs%n", learned, (System.currentTimeMillis() - started) / 1000.0);
        return learned;
    }

    @Override
    public int backfillEmbeddings(int limit, boolean force) throws IOException {
        if (semanticClient.isEmpty()) {
            throw new IllegalStateException("语义侧车未启用，无法补向量。请启动 semantic-service 并勿设置 JINJIN_SEMANTIC_URL=off");
        }
        if (!semanticClient.get().ping()) {
            throw new IllegalStateException("语义侧车无响应，请先启动 semantic-service");
        }

        List<MemoryEvent> targets = list().stream()
                .filter(record -> force || !record.hasEmbedding())
                .limit(limit > 0 ? limit : Long.MAX_VALUE)
                .toList();
        if (targets.isEmpty()) {
            return 0;
        }

        System.out.printf("开始补向量，待处理 %d 条（batch=%d）...%n", targets.size(), EMBED_BATCH_SIZE);
        Map<String, List<Double>> pendingUpdates = new LinkedHashMap<>();

        int updated = 0;
        for (int offset = 0; offset < targets.size(); offset += EMBED_BATCH_SIZE) {
            int end = Math.min(offset + EMBED_BATCH_SIZE, targets.size());
            List<MemoryEvent> batch = targets.subList(offset, end);

            List<String> texts = batch.stream().map(MemoryEvent::content).toList();
            List<String> ids = batch.stream().map(MemoryEvent::id).toList();
            List<EmbedItem> vectors = semanticClient.get().embed(texts, ids).orElse(List.of());
            Map<String, List<Double>> vectorById = vectors.stream()
                    .collect(Collectors.toMap(EmbedItem::id, EmbedItem::embedding, (left, right) -> left));

            for (MemoryEvent record : batch) {
                List<Double> embedding = vectorById.get(record.id());
                if (embedding == null || embedding.isEmpty()) {
                    continue;
                }
                pendingUpdates.put(record.id(), embedding);
                updated++;
            }

            if (end == targets.size() || end % 320 == 0) {
                System.out.printf("  补向量进度 %d / %d%n", end, targets.size());
            }
        }

        repository.updateEmbeddings(pendingUpdates);
        System.out.printf("补向量完成，更新 %d 条。%n", updated);
        return updated;
    }

    @Override
    public boolean deleteByPrefix(String idPrefix) throws IOException {
        Optional<MemoryEvent> target = findByPrefix(idPrefix);
        if (target.isEmpty()) {
            return false;
        }
        return repository.softDelete(target.get().id());
    }

    @Override
    public List<MemoryEvent> list() throws IOException {
        return repository.load().stream()
                .filter(record -> !record.deleted())
                .toList();
    }

    @Override
    public Optional<MemoryEvent> findByPrefix(String idPrefix) throws IOException {
        return repository.findByIdPrefix(idPrefix);
    }

    @Override
    public MemoryStats stats() throws IOException {
        List<MemoryEvent> all = repository.load();
        long active = all.stream().filter(record -> !record.deleted()).count();
        long withEmbedding = all.stream().filter(record -> !record.deleted() && record.hasEmbedding()).count();
        List<MemoryNode> nodes = graphRepository.loadNodes();
        long traces = nodes.stream().filter(node -> node.layer() == MemoryLayer.TRACE).count();
        long concepts = nodes.stream().filter(node -> node.layer() == MemoryLayer.CONCEPT).count();
        long themes = nodes.stream().filter(node -> node.layer() == MemoryLayer.THEME).count();
        long schemas = nodes.stream().filter(node -> node.layer() == MemoryLayer.SCHEMA).count();
        boolean semanticUp = semanticClient.map(SemanticServiceClient::ping).orElse(false);
        AssociativeMemoryStats associativeStats = associativeMemory.stats();

        return new MemoryStats(
                all.size(),
                active,
                all.size() - active,
                withEmbedding,
                nodes.size(),
                graphRepository.loadLinks().size(),
                traces,
                concepts,
                themes,
                schemas,
                !keywordIndex.isEmpty(),
                keywordIndex.termCount(),
                semanticUp,
                associativeStats.units(),
                associativeStats.synapses(),
                associativeStats.engrams()
        );
    }

    @Override
    public List<SearchResult> search(String query, int limit) throws IOException {
        Optional<SemanticUnderstanding> understanding = semanticClient.flatMap(client -> client.understand(query, limit));
        List<MemoryEvent> records = list();
        return searchWithRecords(query, limit, records, understanding);
    }

    @Override
    public ContextPack selectContext(RecallRequest request) throws IOException {
        if (request == null || (request.cue().isBlank() && !request.hasTemporalFilter())) {
            return ContextPack.empty(request == null ? "" : request.cue(),
                    request == null ? RecallRequest.DEFAULT_MAX_TOKENS : request.maxTokens());
        }
        int candidateLimit = Math.max(request.topK() * 6, 30);
        Optional<SemanticUnderstanding> understanding = request.cue().isBlank()
                ? Optional.empty()
                : semanticClient.flatMap(client -> client.understand(request.cue(), candidateLimit));

        if (repository instanceof PostgresMemoryRepository pgRepo) {
            return selectContextFromPostgres(request, pgRepo, candidateLimit, understanding);
        }
        return selectContextInMemory(request, candidateLimit, understanding);
    }

    private ContextPack selectContextFromPostgres(
            RecallRequest request,
            PostgresMemoryRepository pgRepo,
            int candidateLimit,
            Optional<SemanticUnderstanding> understanding
    ) throws IOException {
        Map<String, MemoryEvent> lexicalMap = new LinkedHashMap<>();
        if (!request.cue().isBlank()) {
            for (MemoryEvent event : pgRepo.searchByTrigram(request.cue(), candidateLimit)) {
                lexicalMap.putIfAbsent(event.id(), event);
            }
            String normalizedCue = RecallQueryNormalizer.normalize(request.cue());
            if (!normalizedCue.isBlank() && !normalizedCue.equals(request.cue())) {
                for (MemoryEvent event : pgRepo.searchByTrigram(normalizedCue, candidateLimit)) {
                    lexicalMap.putIfAbsent(event.id(), event);
                }
            }
        }
        List<MemoryEvent> lexicalRanked = new ArrayList<>(lexicalMap.values());

        List<ContextPackSelector.VectorCandidate> vectorRanked = List.of();
        if (understanding.isPresent() && !understanding.get().queryEmbedding().isEmpty()) {
            vectorRanked = pgRepo.searchByVector(understanding.get().queryEmbedding(), candidateLimit).stream()
                    .map(scored -> new ContextPackSelector.VectorCandidate(scored.event(), scored.similarity()))
                    .toList();
        }

        List<MemoryEvent> temporalRanked = List.of();
        if (request.hasTemporalFilter()) {
            Instant from = request.occurredFrom() != null ? request.occurredFrom() : Instant.EPOCH;
            Instant to = request.occurredTo() != null ? request.occurredTo() : Instant.now().plusSeconds(365L * 86400 * 100);
            temporalRanked = pgRepo.findByOccurredRange(from, to, candidateLimit);
        }

        Set<String> topics = new LinkedHashSet<>();
        lexicalRanked.forEach(event -> addIfPresent(topics, event.topicKey()));
        vectorRanked.forEach(item -> addIfPresent(topics, item.event().topicKey()));
        temporalRanked.forEach(event -> addIfPresent(topics, event.topicKey()));

        Map<String, List<MemoryEvent>> topicTimelines = new LinkedHashMap<>();
        for (String topic : topics) {
            topicTimelines.put(topic, pgRepo.findByTopicKey(topic));
        }

        return contextPackSelector.select(request, lexicalRanked, vectorRanked, temporalRanked, topicTimelines);
    }

    private ContextPack selectContextInMemory(
            RecallRequest request,
            int candidateLimit,
            Optional<SemanticUnderstanding> understanding
    ) throws IOException {
        List<MemoryEvent> all = list();
        List<MemoryEvent> lexicalRanked = request.cue().isBlank()
                ? List.of()
                : searchWithRecords(request.cue(), candidateLimit, all, understanding).stream()
                        .map(SearchResult::record)
                        .toList();
        List<MemoryEvent> temporalRanked = request.hasTemporalFilter()
                ? all.stream()
                        .filter(event -> request.occurredFrom() == null || !event.occurredTime().end().isBefore(request.occurredFrom()))
                        .filter(event -> request.occurredTo() == null || !event.occurredTime().start().isAfter(request.occurredTo()))
                        .limit(candidateLimit)
                        .toList()
                : List.of();

        Set<String> topics = new LinkedHashSet<>();
        lexicalRanked.forEach(event -> addIfPresent(topics, event.topicKey()));
        temporalRanked.forEach(event -> addIfPresent(topics, event.topicKey()));

        Map<String, List<MemoryEvent>> topicTimelines = all.stream()
                .filter(event -> topics.contains(event.topicKey()))
                .collect(Collectors.groupingBy(MemoryEvent::topicKey));

        return contextPackSelector.select(request, lexicalRanked, List.of(), temporalRanked, topicTimelines);
    }

    private static void addIfPresent(Set<String> set, String value) {
        if (value != null && !value.isBlank()) {
            set.add(value);
        }
    }

    private List<SearchResult> searchWithRecords(
            String query,
            int limit,
            List<MemoryEvent> records,
            Optional<SemanticUnderstanding> understanding
    ) throws IOException {
        int candidateLimit = Math.max(limit * 2, limit);

        Set<String> candidateIds = new LinkedHashSet<>();
        if (!keywordIndex.isEmpty()) {
            candidateIds.addAll(keywordIndex.candidateIds(query, SEARCH_CANDIDATE_CAP));
            String normalizedQuery = RecallQueryNormalizer.normalize(query);
            if (!normalizedQuery.equals(TextNormalizer.normalize(query))) {
                candidateIds.addAll(keywordIndex.candidateIds(normalizedQuery, SEARCH_CANDIDATE_CAP));
            }
        }

        List<SearchResult> graphHits = List.of();
        if (recallEngine.hasGraph()) {
            graphHits = recallEngine.recall(query, records, candidateLimit, understanding);
            for (SearchResult hit : graphHits) {
                candidateIds.add(hit.record().id());
            }
        }

        List<MemoryEvent> scoped = narrowRecords(records, candidateIds);
        List<SearchResult> keywordHits = searchEngine.search(query, scoped, candidateLimit, understanding);

        List<SearchResult> merged = graphHits.isEmpty()
                ? keywordHits
                : SearchMerger.merge(keywordHits, graphHits, candidateLimit);
        return SearchResultDeduplicator.deduplicate(merged, limit);
    }

    @Override
    public BenchmarkReport benchmarkLife() throws IOException {
        List<BenchmarkQuestion> questions = benchmarkQuestionWriter.read();
        if (questions.isEmpty()) {
            throw new IllegalStateException("未找到人生记忆标准题，请先执行 seed-life 50000。");
        }
        List<MemoryEvent> records = list();
        Map<String, MetricAccumulator> categories = new LinkedHashMap<>();
        MetricAccumulator overall = new MetricAccumulator();
        List<Long> latencies = new ArrayList<>(questions.size());

        int done = 0;
        for (BenchmarkQuestion question : questions) {
            long started = System.nanoTime();
            List<SearchResult> results = searchWithRecords(question.query(), 10, records, Optional.empty());
            long latency = System.nanoTime() - started;
            latencies.add(latency);
            int rank = rankOf(results, question.expectedEventIds());
            overall.add(rank);
            categories.computeIfAbsent(question.category(), ignored -> new MetricAccumulator()).add(rank);
            done++;
            if (done % 100 == 0 || done == questions.size()) {
                System.out.printf("  评测进度 %d / %d%n", done, questions.size());
            }
        }

        List<Long> sortedLatencies = latencies.stream().sorted().toList();
        double averageMs = latencies.stream().mapToLong(Long::longValue).average().orElse(0) / 1_000_000.0;
        int p95Index = Math.max(0, (int) Math.ceil(sortedLatencies.size() * 0.95) - 1);
        double p95Ms = sortedLatencies.get(p95Index) / 1_000_000.0;
        List<BenchmarkCategoryResult> categoryResults = categories.entrySet().stream()
                .map(entry -> entry.getValue().result(entry.getKey()))
                .toList();
        return new BenchmarkReport(
                overall.total, overall.rate(overall.top1), overall.rate(overall.top5),
                overall.rate(overall.top10), overall.mrr / overall.total,
                averageMs, p95Ms, categoryResults
        );
    }

    private int rankOf(List<SearchResult> results, List<String> expectedIds) {
        for (int i = 0; i < results.size(); i++) {
            if (expectedIds.contains(results.get(i).record().id())) {
                return i + 1;
            }
        }
        return 0;
    }

    @Override
    public List<AssociativeRecallResult> recall(String query, int limit) throws IOException {
        List<MemoryEvent> existing = list();
        List<AssociativeRecallResult> results = associativeMemory.recall(query, existing, limit);
        if (!results.isEmpty()) {
            recordRecallEvent(query, results.getFirst(), existing);
        }
        return results;
    }

    private void recordRecallEvent(
            String query,
            AssociativeRecallResult recalled,
            List<MemoryEvent> existing
    ) throws IOException {
        Instant now = Instant.now();
        MemoryEvent source = recalled.record();
        MemoryEvent event = new MemoryEvent(
                idGenerator.nextIdString(),
                source.topicKey(),
                EventType.RECALL,
                "回忆：" + TitleGenerator.title(query),
                "使用线索「" + query + "」回忆到「" + source.title() + "」",
                source.tags(),
                source.entities(),
                source.schemaLabel(),
                source.themeLabel(),
                source.conceptLabel(),
                List.of(),
                TemporalRange.point(now, TemporalPrecision.EXACT, "回忆发生时", 1.0),
                now,
                "recall",
                Math.max(0.0, Math.min(1.0, recalled.score())),
                false
        );
        repository.append(event);
        timelineIndexer.index(event, existing);
        indexer.index(event);
        recallEngine.invalidate();
    }

    @Override
    public List<TimelineEntry> timeline(String query) throws IOException {
        String normalized = TextNormalizer.normalize(query);
        List<MemoryEvent> events = list();
        Set<String> matchedTopics = events.stream()
                .filter(event -> event.topicKey().contains(normalized)
                        || normalized.contains(event.topicKey())
                        || TextNormalizer.normalize(event.content()).contains(normalized))
                .map(MemoryEvent::topicKey)
                .filter(topic -> !topic.isBlank())
                .collect(Collectors.toSet());
        List<MemoryEvent> matched = events.stream()
                .filter(event -> matchedTopics.contains(event.topicKey()))
                .sorted(Comparator.comparing((MemoryEvent event) -> event.occurredTime().start())
                        .thenComparing(MemoryEvent::learnedAt))
                .toList();
        Set<String> matchedIds = matched.stream().map(MemoryEvent::id).collect(Collectors.toSet());
        Map<String, MemoryEventRelation> relationByTarget = timelineIndexer.relations().stream()
                .filter(relation -> matchedIds.contains(relation.fromEventId()) && matchedIds.contains(relation.toEventId()))
                .collect(Collectors.toMap(MemoryEventRelation::toEventId, relation -> relation, (left, right) -> right));
        return matched.stream()
                .map(event -> new TimelineEntry(
                        event,
                        Optional.ofNullable(relationByTarget.get(event.id())).map(MemoryEventRelation::type).orElse(null)
                ))
                .toList();
    }

    private List<MemoryEvent> narrowRecords(List<MemoryEvent> records, Set<String> candidateIds) {
        if (!candidateIds.isEmpty()) {
            return records.stream()
                    .filter(record -> candidateIds.contains(record.id()))
                    .toList();
        }
        return records.stream()
                .sorted(Comparator.comparing(MemoryEvent::learnedAt).reversed())
                .limit(SEARCH_RECENT_FALLBACK)
                .toList();
    }

    private void refreshKeywordIndex() throws IOException {
        keywordIndex = KeywordIndex.build(list());
        keywordIndex.save(keywordIndexFile);
    }

    private MemoryEvent createSeedRecord(String content) {
        Instant now = Instant.now();
        MemoryEvent draft = new MemoryEvent(
                idGenerator.nextIdString(),
                "",
                com.jinjin.memory.domain.EventType.OBSERVATION,
                TitleGenerator.title(content),
                content,
                fallbackTagger.tags(content),
                fallbackTagger.entities(content),
                "",
                "",
                "",
                List.of(),
                temporalParser.parse(content, now),
                now,
                "seed",
                0.8,
                false
        );
        return draft.withTopicKey(topicKeyResolver.resolve(draft));
    }

    private MemoryEvent copyWithEmbedding(MemoryEvent record, List<Double> embedding) {
        return new MemoryEvent(
                record.id(),
                record.topicKey(),
                record.eventType(),
                record.title(),
                record.content(),
                record.tags(),
                record.entities(),
                record.schemaLabel(),
                record.themeLabel(),
                record.conceptLabel(),
                embedding,
                record.occurredTime(),
                record.learnedAt(),
                record.source(),
                record.confidence(),
                record.deleted()
        );
    }

    private MemoryEvent copyDeleted(MemoryEvent record) {
        return new MemoryEvent(
                record.id(),
                record.topicKey(),
                record.eventType(),
                record.title(),
                record.content(),
                record.tags(),
                record.entities(),
                record.schemaLabel(),
                record.themeLabel(),
                record.conceptLabel(),
                record.embedding(),
                record.occurredTime(),
                record.learnedAt(),
                record.source(),
                record.confidence(),
                true
        );
    }

    private static class MetricAccumulator {
        private int total;
        private int top1;
        private int top5;
        private int top10;
        private double mrr;

        private void add(int rank) {
            total++;
            if (rank == 1) top1++;
            if (rank > 0 && rank <= 5) top5++;
            if (rank > 0 && rank <= 10) top10++;
            if (rank > 0) mrr += 1.0 / rank;
        }

        private double rate(int value) {
            return total == 0 ? 0 : (double) value / total;
        }

        private BenchmarkCategoryResult result(String category) {
            return new BenchmarkCategoryResult(
                    category, total, rate(top1), rate(top5), rate(top10), total == 0 ? 0 : mrr / total
            );
        }
    }
}
