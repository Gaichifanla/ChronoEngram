package com.jinjin.memory.infrastructure.associative;

import com.jinjin.memory.domain.EventRelationType;
import com.jinjin.memory.domain.EventType;
import com.jinjin.memory.domain.MemoryEvent;
import com.jinjin.memory.domain.MemoryEventRelation;
import com.jinjin.memory.domain.Synapse;
import com.jinjin.memory.domain.TemporalPrecision;
import com.jinjin.memory.domain.TemporalRange;
import com.jinjin.memory.infrastructure.associative.AssociativeMemoryEngine.RecallMode;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Streaming, O(1)-memory generator for large-scale (up to 10M+ events) 1-year-spanning rich corpora.
 *
 * Key characteristics:
 * - Full 365-day span (2025-01-01 to 2025-12-31) with realistic diurnal rhythm and quarterly arcs.
 * - 8 distinct narrative domains with rich multi-sentence Chinese + English prose, metrics, versions, and quoted concepts.
 * - Realistic Zipfian term frequency distribution: super-Hubs (>30%), medium-frequency domain hot terms (1%-6%),
 *   and a large long tail of people, services, components, and topics.
 * - Planted cross-year (Q1 -> Q4) golden evaluation chains for 2-hop CO_OCCUR, 3-hop DEEP, TEMPORAL evolution,
 *   CORRECTION cross-month overrides, and MULTI_ENTITY joint intersection.
 */
public final class RichYearCorpusGenerator {
    public static final Instant YEAR_START = Instant.parse("2025-01-01T00:00:00Z");
    public static final Instant YEAR_END = Instant.parse("2025-12-31T23:59:59Z");
    public static final long YEAR_SECONDS = ChronoUnit.SECONDS.between(YEAR_START, YEAR_END);

    public static final String HUB_PHRASE_A = "每日站会";
    public static final String HUB_PHRASE_B = "周例会同步";
    public static final String HUB_PHRASE_C = "例行巡检";

    private static final String[] HOT_DOMAIN_TERMS = {
            "Redis", "PostgreSQL", "Kafka", "Kubernetes", "Nginx", "gRPC",
            "Elasticsearch", "ClickHouse", "订单中心", "支付网关", "风控引擎", "推荐排序"
    };

    private static final String[] SURNAMES = {
            "陈", "林", "张", "王", "李", "赵", "周", "吴", "郑", "孙",
            "刘", "黄", "徐", "朱", "胡", "郭", "何", "高", "罗", "梁",
            "宋", "谢", "唐", "韩", "曹", "许", "邓", "萧", "冯", "曾"
    };
    private static final String[] GIVEN_NAMES = {
            "明远", "婉清", "思齐", "宇轩", "嘉禾", "梓涵", "俊杰", "语桐", "浩然", "若曦",
            "知行", "子墨", "景行", "清晏", "星河", "致远", "安澜", "沐阳", "书瑶", "承泽",
            "怀瑾", "云帆", "锦程", "舒畅", "屹然", "彦博", "卓凡", "朗月", "清源", "博文"
    };
    private static final String[] MODULE_PREFIXES = {
            "aurora", "nebula", "atlas", "titan", "zephyr", "orion", "helios", "vega",
            "polaris", "cygnus", "draco", "lyra", "hyperion", "kronos", "aegis", "sentinel"
    };
    private static final String[] MODULE_SUFFIXES = {
            "gateway", "router", "ledger", "scheduler", "worker", "indexer", "broker", "collector",
            "validator", "aggregator", "dispatcher", "compiler", "cache-proxy", "auth-core", "syncer", "monitor"
    };
    private static final String[] REGIONS = {
            "cn-east-1", "cn-north-2", "cn-south-1", "ap-northeast-1", "us-west-2", "eu-central-1"
    };
    private static final String[] ROOT_CAUSES = {
            "连接池上限设置过低导致排队超时", "慢查询缺少复合索引触发全表扫描", "JVM Full GC 停顿引发上游重试风暴",
            "热点 Key 集中打满单分片 CPU", "下游依赖未配置熔断超时引起线程池耗尽", "批量任务与在线流量争抢磁盘 IOPS",
            "消费者重平衡期间出现重复提交", "TLS 证书临近过期导致握手失败率上升", "内存缓存淘汰策略误配引发命中率骤降",
            "灰度配置回滚遗漏旧版路由规则"
    };
    private static final String[] MITIGATIONS = {
            "已紧急扩容副本数并将连接超时收敛至 800ms", "已补建覆盖索引并上线慢查询熔断阈值",
            "已切换至分级限流并启用本地二级缓存兜底", "已完成热点 Key 哈希打散并限制单租户配额",
            "已回滚至稳定基线版本并补充压测门禁", "已将批量归档迁至低峰时段并隔离读写节点",
            "已升级客户端重试退避算法并开启幂等校验", "已自动化轮换证书并接入提前 14 天告警"
    };
    private static final String[] QUARTERS = {"Q1", "Q2", "Q3", "Q4"};
    private static final String[] SCHEMAS = {"工作", "工程", "架构", "运营"};

    public record GoldenQuery(
            String category,
            String query,
            List<String> explicitEntities,
            RecallMode mode,
            Set<String> relationKinds,
            String expectedEventId,
            String forbiddenEventId
    ) {
    }

    public record GoldenBundle(
            List<MemoryEvent> events,
            List<MemoryEventRelation> relations,
            List<GoldenQuery> queries,
            Set<String> hubDistractorIds,
            Instant baselineWatermark
    ) {
    }

    private RichYearCorpusGenerator() {
    }

    /**
     * Streams background events spanning the full 365-day year in bounded batches (constant JVM memory even for 10M+ events).
     */
    public static long streamBackgroundYearEvents(
            long totalBackgroundEvents,
            int batchSize,
            long seed,
            Consumer<List<MemoryEvent>> batchConsumer
    ) {
        int safeBatch = Math.max(100, batchSize);
        Random rng = new Random(seed);
        int ownerPool = (int) Math.min(20_000L, Math.max(300L, totalBackgroundEvents / 200L));
        int servicePool = (int) Math.min(12_000L, Math.max(200L, totalBackgroundEvents / 300L));
        int topicPool = (int) Math.min(15_000L, Math.max(250L, totalBackgroundEvents / 250L));

        List<MemoryEvent> batch = new ArrayList<>(safeBatch);
        long emitted = 0L;
        double stepSec = (double) YEAR_SECONDS / Math.max(1L, totalBackgroundEvents);

        for (long i = 0; i < totalBackgroundEvents; i++) {
            long baseOffset = Math.min(YEAR_SECONDS - 600L, (long) (i * stepSec));
            // Add realistic diurnal jitter within +/- 4 hours while keeping rough year-long progression
            long jitter = (long) (rng.nextGaussian() * 1800.0);
            long clampedOffset = Math.max(0L, Math.min(YEAR_SECONDS - 120L, baseOffset + jitter));
            Instant occurredAt = YEAR_START.plusSeconds(clampedOffset);
            Instant learnedAt = occurredAt.plusSeconds(15 + rng.nextInt(180));

            batch.add(buildRichBackgroundEvent(i, occurredAt, learnedAt, ownerPool, servicePool, topicPool, rng));
            emitted++;
            if (batch.size() >= safeBatch) {
                batchConsumer.accept(batch);
                batch = new ArrayList<>(safeBatch);
            }
        }
        if (!batch.isEmpty()) {
            batchConsumer.accept(batch);
        }
        return emitted;
    }

    /**
     * Generates golden multi-hop chains spanning Q1 -> Q4 (plus hub-only distractors).
     * Notice: occurredAt spans the entire year (Jan..Dec 2025), while learnedAt sits right after
     * baselineWatermark so incremental Minor Consolidation processes all golden TEMPORAL & CORRECTION edges cleanly.
     */
    public static GoldenBundle buildCrossYearGoldenBundle(int chainsPerCategory, Instant baselineWatermark) {
        int chains = Math.max(2, chainsPerCategory);
        List<MemoryEvent> events = new ArrayList<>(chains * 12 + 12);
        List<MemoryEventRelation> relations = new ArrayList<>(chains);
        List<GoldenQuery> queries = new ArrayList<>(chains * 6);
        Set<String> hubDistractorIds = new HashSet<>();

        Instant learnedCursor = baselineWatermark.plusSeconds(10);

        // 1. Hub-only distractor events spread across all 12 months
        for (int d = 0; d < 12; d++) {
            Instant occurred = YEAR_START.plus(d * 30L + 5L, ChronoUnit.DAYS);
            learnedCursor = learnedCursor.plusSeconds(1);
            String id = "yr-hub-distractor-" + d;
            hubDistractorIds.add(id);
            events.add(new MemoryEvent(
                    id,
                    "hub-routine-2025-" + d,
                    EventType.OBSERVATION,
                    "2025年第" + (d + 1) + "月例行同步汇总",
                    "在" + HUB_PHRASE_A + "与" + HUB_PHRASE_B + "中完成了" + HUB_PHRASE_C
                            + "行政排班和常规考勤核对，记录噪声标记 HubNoiseToken" + d + "，无核心业务变更。",
                    List.of(HUB_PHRASE_A, HUB_PHRASE_B, HUB_PHRASE_C),
                    List.of("HubNoiseToken" + d),
                    "工作",
                    "常规同步" + d,
                    "RoutineNoise" + d,
                    List.of(),
                    TemporalRange.point(occurred, TemporalPrecision.EXACT, "2025-" + (d + 1), 0.85),
                    learnedCursor,
                    "benchmark-hub",
                    0.85,
                    false
            ));
        }

        String[] coAIntros = {
                "年初架构分工", "一季度研发接手", "春季系统交接", "季度核心排期", "年度技术认领", "开年专项拆解"
        };
        String[] coBScenarios = {
                "双十一峰值压测复盘", "年终大促容量告警", "年末链路抖动排查", "四季度高并发演练", "年度慢查询治理", "黑五流量突增复盘"
        };
        String[] deepStageA = {"需求立项", "架构草案", "边界定义", "协议选型", "容量预研", "原型验证"};
        String[] deepStageB = {"联调集成", "灰度接入", "压测迁移", "流量镜像", "契约升级", "双写切换"};
        String[] deepStageC = {"全量交付", "年度验收", "生产落地", "稳态运行", "基线达标", "长期固化"};

        String[] deepVerbsA = {"主导立项", "负责起草", "牵头定义", "完成选型", "启动预研", "设计原型"};
        String[] deepVerbsB = {"联调接入", "灰度迁移", "镜像压测", "契约升级", "双写切换", "集成适配"};
        String[] deepVerbsC = {"全量落地", "年度验收", "生产投产", "稳态承接", "基线达标", "长期固化"};

        for (int c = 0; c < chains; c++) {
            // (A) Cross-Year 2-Hop CO_OCCUR chain (Jan 2025 -> Nov 2025, WITH Hub + Zipfian hot term on Event A!)
            String coA = "yr-co-a-" + c;
            String coB = "yr-co-b-" + c;
            String hotTerm = HOT_DOMAIN_TERMS[c % HOT_DOMAIN_TERMS.length];
            Instant janTs = YEAR_START.plus(5L + (c % 20), ChronoUnit.DAYS);
            Instant novTs = YEAR_START.plus(310L + (c % 20), ChronoUnit.DAYS);
            Instant l1 = learnedCursor = learnedCursor.plusSeconds(1);
            Instant l2 = learnedCursor = learnedCursor.plusSeconds(1);
            int p99 = 240 + c * 17;

            events.add(new MemoryEvent(
                    coA,
                    "yr-co-topic-a-" + c,
                    EventType.OBSERVATION,
                    "Q1架构交接-" + c,
                    coAIntros[c % coAIntros.length] + "#" + c + "（" + HUB_PHRASE_A + "）：YrAnchorCo" + c
                            + " 结合 " + hotTerm + " 演进规划，接管「YrBridgeCo" + c + "」模块维护。",
                    List.of(HUB_PHRASE_A, "q1-handover-" + c),
                    List.of("YrAnchorCo" + c, "YrBridgeCo" + c),
                    "工程",
                    "YrCoThemeA" + c,
                    "YrBridgeCo" + c,
                    List.of(),
                    TemporalRange.point(janTs, TemporalPrecision.EXACT, "2025-Q1", 0.95),
                    l1,
                    "benchmark-golden",
                    0.95,
                    false
            ));
            events.add(new MemoryEvent(
                    coB,
                    "yr-co-topic-b-" + c,
                    EventType.ACTION,
                    "Q4故障复盘-" + c,
                    coBScenarios[c % coBScenarios.length] + "#" + c + "：「YrBridgeCo" + c + "」出现 YrTargetCo" + c
                            + "（P99=" + p99 + "ms），随后完成隔离扩容。",
                    List.of("q4-postmortem-" + c),
                    List.of("YrBridgeCo" + c, "YrTargetCo" + c),
                    "工程",
                    "YrCoThemeB" + c,
                    "YrTargetCo" + c,
                    List.of(),
                    TemporalRange.point(novTs, TemporalPrecision.EXACT, "2025-Q4", 0.96),
                    l2,
                    "benchmark-golden",
                    0.96,
                    false
            ));
            queries.add(new GoldenQuery(
                    "CROSS_YEAR_2HOP",
                    "YrAnchorCo" + c,
                    List.of(),
                    RecallMode.FAST,
                    Set.of(),
                    coB,
                    null
            ));

            // (B) Cross-Year 3-Hop DEEP chain (Jan -> Jun -> Dec 2025)
            String dA = "yr-deep-a-" + c;
            String dB = "yr-deep-b-" + c;
            String dC = "yr-deep-c-" + c;
            Instant td1 = YEAR_START.plus(12L + (c % 15), ChronoUnit.DAYS);
            Instant td2 = YEAR_START.plus(165L + (c % 15), ChronoUnit.DAYS);
            Instant td3 = YEAR_START.plus(340L + (c % 15), ChronoUnit.DAYS);
            Instant ld1 = learnedCursor = learnedCursor.plusSeconds(1);
            Instant ld2 = learnedCursor = learnedCursor.plusSeconds(1);
            Instant ld3 = learnedCursor = learnedCursor.plusSeconds(1);

            events.add(new MemoryEvent(
                    dA, "yr-deep-a-" + c, EventType.OBSERVATION, "年初立项-" + c,
                    deepStageA[c % deepStageA.length] + "#" + c + "：YrAnchorDeep" + c + " " + deepVerbsA[c % deepVerbsA.length] + " YrMid1Deep" + c + "。",
                    List.of(), List.of("YrAnchorDeep" + c, "YrMid1Deep" + c),
                    "架构", "YrDeepThemeA" + c, "YrDeepA" + c, List.of(),
                    TemporalRange.point(td1, TemporalPrecision.EXACT, "2025-01", 0.95), ld1, "benchmark-golden", 0.95, false
            ));
            events.add(new MemoryEvent(
                    dB, "yr-deep-b-" + c, EventType.UPDATE, "年中集成-" + c,
                    deepStageB[c % deepStageB.length] + "#" + c + "：YrMid1Deep" + c + " " + deepVerbsB[c % deepVerbsB.length] + " YrMid2Deep" + c + "。",
                    List.of(), List.of("YrMid1Deep" + c, "YrMid2Deep" + c),
                    "架构", "YrDeepThemeB" + c, "YrDeepB" + c, List.of(),
                    TemporalRange.point(td2, TemporalPrecision.EXACT, "2025-06", 0.95), ld2, "benchmark-golden", 0.95, false
            ));
            events.add(new MemoryEvent(
                    dC, "yr-deep-c-" + c, EventType.CONFIRMATION, "年底上线-" + c,
                    deepStageC[c % deepStageC.length] + "#" + c + "：YrMid2Deep" + c + " " + deepVerbsC[c % deepVerbsC.length] + " YrTargetDeep" + c + "。",
                    List.of(), List.of("YrMid2Deep" + c, "YrTargetDeep" + c),
                    "架构", "YrDeepThemeC" + c, "YrDeepC" + c, List.of(),
                    TemporalRange.point(td3, TemporalPrecision.EXACT, "2025-12", 0.96), ld3, "benchmark-golden", 0.96, false
            ));
            queries.add(new GoldenQuery(
                    "CROSS_YEAR_3HOP",
                    "YrAnchorDeep" + c,
                    List.of(),
                    RecallMode.DEEP,
                    Set.of(),
                    dC,
                    null
            ));

            // (C) Cross-Quarter TEMPORAL evolution chain (same topic, disjoint entities Q1 -> Q4)
            String tmQ1 = "yr-temp-q1-" + c;
            String tmQ4 = "yr-temp-q4-" + c;
            String sharedTopic = "yr-temporal-arc-" + c;
            Instant tq1 = YEAR_START.plus(25L + (c % 20), ChronoUnit.DAYS);
            Instant tq4 = YEAR_START.plus(300L + (c % 20), ChronoUnit.DAYS);
            Instant ltq1 = learnedCursor = learnedCursor.plusSeconds(1);
            Instant ltq4 = learnedCursor = learnedCursor.plusSeconds(1);

            events.add(new MemoryEvent(
                    tmQ1, sharedTopic, EventType.OBSERVATION, "Q1初版方案-" + c,
                    "2025年Q1初版方案：采用 YrTempInit" + c + " 完成冷启动验证 YrTempStageOne" + c + "。",
                    List.of(), List.of("YrTempInit" + c, "YrTempStageOne" + c),
                    "架构", "YrTempThemeA" + c, "YrTempAlpha" + c, List.of(),
                    TemporalRange.point(tq1, TemporalPrecision.EXACT, "2025-Q1", 0.94), ltq1, "benchmark-golden", 0.94, false
            ));
            events.add(new MemoryEvent(
                    tmQ4, sharedTopic, EventType.UPDATE, "Q4终版演进-" + c,
                    "2025年Q4终版演进：演进为 YrTempFinal" + c + " 并达到 YrTempOutcome" + c + "。",
                    List.of(), List.of("YrTempFinal" + c, "YrTempOutcome" + c),
                    "架构", "YrTempThemeB" + c, "YrTempOmega" + c, List.of(),
                    TemporalRange.point(tq4, TemporalPrecision.EXACT, "2025-Q4", 0.96), ltq4, "benchmark-golden", 0.96, false
            ));
            queries.add(new GoldenQuery(
                    "TEMPORAL_YEAR_ARC",
                    "YrTempInit" + c,
                    List.of(),
                    RecallMode.FAST,
                    Set.of(Synapse.RELATION_TEMPORAL),
                    tmQ4,
                    null
            ));

            // (D) Cross-Month CORRECTION override chain (Feb 2025 -> Oct 2025, disjoint topics & entities)
            String corrOld = "yr-corr-old-" + c;
            String corrNew = "yr-corr-new-" + c;
            Instant tc1 = YEAR_START.plus(45L + (c % 20), ChronoUnit.DAYS);
            Instant tc2 = YEAR_START.plus(285L + (c % 20), ChronoUnit.DAYS);
            Instant lc1 = learnedCursor = learnedCursor.plusSeconds(1);
            Instant lc2 = learnedCursor = learnedCursor.plusSeconds(1);

            events.add(new MemoryEvent(
                    corrOld, "yr-corr-old-topic-" + c, EventType.OBSERVATION, "2月旧配额约定-" + c,
                    "2025年2月配置评审：YrAnchorCorr" + c + " 默认启用 YrOldSpec" + c + " 限流阈值。",
                    List.of(), List.of("YrAnchorCorr" + c, "YrOldSpec" + c),
                    "工程", "YrCorrThemeOld" + c, "YrCorrOld" + c, List.of(),
                    TemporalRange.point(tc1, TemporalPrecision.EXACT, "2025-02", 0.94), lc1, "benchmark-golden", 0.94, false
            ));
            events.add(new MemoryEvent(
                    corrNew, "yr-corr-new-topic-" + c, EventType.CORRECTION, "10月紧急纠偏-" + c,
                    "2025年10月复盘纠偏：废弃旧参数，强制切换为 YrNewSpec" + c + " 并锁定 YrResolvedVal" + c + "。",
                    List.of("yr-correction-" + c), List.of("YrNewSpec" + c, "YrResolvedVal" + c),
                    "工程", "YrCorrThemeNew" + c, "YrCorrNew" + c, List.of(),
                    TemporalRange.point(tc2, TemporalPrecision.EXACT, "2025-10", 0.98), lc2, "benchmark-golden", 0.98, false
            ));
            relations.add(new MemoryEventRelation(
                    "yr-rel-corr-" + c,
                    "yr-corr-old-topic-" + c,
                    corrOld,
                    corrNew,
                    EventRelationType.CORRECTS,
                    0.98
            ));
            queries.add(new GoldenQuery(
                    "CORRECTION_8MONTH",
                    "YrAnchorCorr" + c,
                    List.of(),
                    RecallMode.FAST,
                    Set.of(Synapse.RELATION_CORRECTION),
                    corrNew,
                    null
            ));
            queries.add(new GoldenQuery(
                    "CORRECTION_ISOLATION",
                    "YrAnchorCorr" + c,
                    List.of(),
                    RecallMode.FAST,
                    Set.of(Synapse.RELATION_CO_OCCUR),
                    corrOld,
                    corrNew
            ));

            // (E) Multi-entity joint intersection across quarters (Q2 + Q3 distractors vs Q4 joint target)
            String mLeft = "yr-multi-l-" + c;
            String mRight = "yr-multi-r-" + c;
            String mJoint = "yr-multi-j-" + c;
            Instant tm1 = YEAR_START.plus(100L + (c % 20), ChronoUnit.DAYS);
            Instant tm2 = YEAR_START.plus(210L + (c % 20), ChronoUnit.DAYS);
            Instant tm3 = YEAR_START.plus(330L + (c % 20), ChronoUnit.DAYS);
            Instant lm1 = learnedCursor = learnedCursor.plusSeconds(1);
            Instant lm2 = learnedCursor = learnedCursor.plusSeconds(1);
            Instant lm3 = learnedCursor = learnedCursor.plusSeconds(1);

            events.add(new MemoryEvent(
                    mLeft, "yr-multi-l-" + c, EventType.OBSERVATION, "Q2单边演练-" + c,
                    "2025年Q2演练：YrJointLeft" + c + " 单独验证模块 YrLeftOnly" + c + "。",
                    List.of(), List.of("YrJointLeft" + c, "YrLeftOnly" + c),
                    "工程", "YrMultiThemeL" + c, "YrMultiL" + c, List.of(),
                    TemporalRange.point(tm1, TemporalPrecision.EXACT, "2025-Q2", 0.92), lm1, "benchmark-golden", 0.92, false
            ));
            events.add(new MemoryEvent(
                    mRight, "yr-multi-r-" + c, EventType.OBSERVATION, "Q3单边演练-" + c,
                    "2025年Q3演练：YrJointRight" + c + " 单独验证模块 YrRightOnly" + c + "。",
                    List.of(), List.of("YrJointRight" + c, "YrRightOnly" + c),
                    "工程", "YrMultiThemeR" + c, "YrMultiR" + c, List.of(),
                    TemporalRange.point(tm2, TemporalPrecision.EXACT, "2025-Q3", 0.92), lm2, "benchmark-golden", 0.92, false
            ));
            events.add(new MemoryEvent(
                    mJoint, "yr-multi-j-" + c, EventType.CONFIRMATION, "Q4联合交付-" + c,
                    "2025年Q4联合交付：YrJointLeft" + c + " 与 YrJointRight" + c + " 联合验收 YrJointTarget" + c + "。",
                    List.of("yr-joint-" + c), List.of("YrJointLeft" + c, "YrJointRight" + c, "YrJointTarget" + c),
                    "工程", "YrMultiThemeJ" + c, "YrMultiJ" + c, List.of(),
                    TemporalRange.point(tm3, TemporalPrecision.EXACT, "2025-Q4", 0.96), lm3, "benchmark-golden", 0.96, false
            ));
            queries.add(new GoldenQuery(
                    "MULTI_ENTITY_YEAR",
                    "",
                    List.of("YrJointLeft" + c, "YrJointRight" + c),
                    RecallMode.FAST,
                    Set.of(),
                    mJoint,
                    null
            ));
        }

        return new GoldenBundle(events, relations, queries, hubDistractorIds, baselineWatermark);
    }

    private static MemoryEvent buildRichBackgroundEvent(
            long seq,
            Instant occurredAt,
            Instant learnedAt,
            int ownerPool,
            int servicePool,
            int topicPool,
            Random rng
    ) {
        ZonedDateTime zdt = occurredAt.atZone(ZoneOffset.UTC);
        int month = zdt.getMonthValue();
        String quarter = QUARTERS[(month - 1) / 3];
        String dateLabel = zdt.getYear() + "-" + (month < 10 ? "0" : "") + month;

        // Zipf-like skewed sampling for owners & services (hot core + wide long tail)
        int ownerIdx = sampleSkewed(rng, ownerPool);
        int serviceIdx = sampleSkewed(rng, servicePool);
        int topicIdx = sampleSkewed(rng, topicPool);

        String owner = SURNAMES[ownerIdx % SURNAMES.length]
                + GIVEN_NAMES[(ownerIdx / SURNAMES.length) % GIVEN_NAMES.length]
                + (ownerIdx >= 900 ? ("_" + ownerIdx) : "");
        String service = MODULE_PREFIXES[serviceIdx % MODULE_PREFIXES.length]
                + "-" + MODULE_SUFFIXES[(serviceIdx / MODULE_PREFIXES.length) % MODULE_SUFFIXES.length]
                + "-" + (serviceIdx % 120);
        String region = REGIONS[rng.nextInt(REGIONS.length)];
        String version = "v" + (1 + rng.nextInt(4)) + "." + rng.nextInt(15) + "." + rng.nextInt(30);
        String ticket = "INC-" + (20250000 + (int) (seq % 900000));
        int p99Ms = 25 + rng.nextInt(680);
        int qps = 500 + rng.nextInt(25000);

        // ~32% events carry Super-Hub phrases (>12% corpus ratio -> guaranteed Hub!)
        boolean injectHub = (seq % 3L == 0L);
        // ~4% per hot term (~48% total events carry a medium-frequency Zipfian hot domain term!)
        String hotTerm = (seq % 2L == 0L) ? HOT_DOMAIN_TERMS[rng.nextInt(HOT_DOMAIN_TERMS.length)] : null;

        int domain = (int) (seq % 8L);
        String title;
        String content;
        String theme;
        String concept;
        EventType eventType;
        List<String> tags = new ArrayList<>(4);
        List<String> entities = new ArrayList<>(4);
        entities.add(owner);
        entities.add(service);
        if (hotTerm != null) {
            entities.add(hotTerm);
        }

        String hubClause = injectHub
                ? "（已在" + HUB_PHRASE_A + "与" + HUB_PHRASE_B + "同步" + HUB_PHRASE_C + "记录）"
                : "";
        if (injectHub) {
            tags.add(HUB_PHRASE_A);
            tags.add(HUB_PHRASE_B);
        }

        switch (domain) {
            case 0 -> {
                String cause = ROOT_CAUSES[rng.nextInt(ROOT_CAUSES.length)];
                String fix = MITIGATIONS[rng.nextInt(MITIGATIONS.length)];
                eventType = EventType.ACTION;
                theme = "线上故障复盘";
                concept = ticket;
                title = dateLabel + " " + service + " 线上告警复盘 " + ticket;
                content = quarter + " 区域 " + region + " 服务「" + service + "」(" + version + ") 触发告警 " + ticket
                        + "，峰值 QPS " + qps + " 时 P99 飙升至 " + p99Ms + "ms。"
                        + owner + " 排查确认" + (hotTerm != null ? "与 " + hotTerm + " 相关，" : "")
                        + "根因为" + cause + "；" + fix + "。" + hubClause;
                tags.add("postmortem");
                tags.add(region);
            }
            case 1 -> {
                eventType = EventType.UPDATE;
                theme = "数据库与存储治理";
                concept = "存储架构-" + (serviceIdx % 300);
                title = service + " 存储索引与分片优化 (" + version + ")";
                content = owner + " 针对 " + service + " 在 " + region + " 的高频写入场景完成存储调优，"
                        + (hotTerm != null ? "围绕 " + hotTerm + " 重建复合索引与冷热分层策略，" : "调整分区归档窗口与连接池隔离，")
                        + "单次查询延迟从 " + (p99Ms + 120) + "ms 降至 " + Math.max(8, p99Ms / 4) + "ms。" + hubClause;
                tags.add("storage-tuning");
                tags.add(quarter.toLowerCase());
            }
            case 2 -> {
                eventType = EventType.CONFIRMATION;
                theme = "版本发布与灰度验收";
                concept = service + "-" + version;
                title = service + " " + version + " 灰度发布验收";
                content = dateLabel + " 版本「" + service + " " + version + "」由 " + owner + " 主导完成 5% -> 30% -> 100% 灰度放量。"
                        + "压测基线稳定在 QPS " + qps + " / P99 " + p99Ms + "ms，"
                        + (hotTerm != null ? hotTerm + " 下游依赖错误率低于 0.01%，" : "")
                        + "回滚脚本与监控红线已归档。" + hubClause;
                tags.add("release");
                tags.add(version);
            }
            case 3 -> {
                eventType = EventType.ACTION;
                theme = "安全审计与合规加固";
                concept = "安全基线-" + (topicIdx % 200);
                title = region + " " + service + " 密钥轮换与权限收敛";
                content = owner + " 在 " + quarter + " 安全专项中完成「" + service + "」的最小权限审计，"
                        + "回收冗余访问凭证并升级 mTLS 双向认证，同步配置 WAF 限流阈值至 " + qps + " req/s"
                        + (hotTerm != null ? "，保护核心 " + hotTerm + " 链路" : "") + "。" + hubClause;
                tags.add("security");
                tags.add("compliance");
            }
            case 4 -> {
                eventType = EventType.OBSERVATION;
                theme = "数据管道与实时计算";
                concept = "数据链路-" + (topicIdx % 400);
                title = service + " 实时消费与指标口径观测";
                content = owner + " 巡检 " + region + " 实时数据链路「" + service + "」，观察到高峰期消费延迟约 " + p99Ms + "ms，"
                        + (hotTerm != null ? "经 " + hotTerm + " 聚合后的小时级指标与离线数仓口径误差小于 0.05%，" : "")
                        + "已记录背压水位线供后续容量评估。" + hubClause;
                tags.add("data-pipeline");
                tags.add(quarter.toLowerCase());
            }
            case 5 -> {
                eventType = EventType.CONFIRMATION;
                theme = "架构评审与RFC决议";
                concept = "RFC-" + (202500 + (topicIdx % 500));
                title = "RFC-" + (202500 + (topicIdx % 500)) + " " + service + " 边界拆分评审";
                content = owner + " 组织跨团队架构评审，围绕「" + service + "」(" + version + ") 的领域边界与 SLA 目标达成一致："
                        + "核心写入链路保持无阻塞增量落盘，异步治理任务迁入后台巩固进程"
                        + (hotTerm != null ? "，与 " + hotTerm + " 保持版本兼容" : "") + "。" + hubClause;
                tags.add("rfc");
                tags.add("architecture");
            }
            case 6 -> {
                int savePct = 12 + rng.nextInt(35);
                eventType = EventType.OBSERVATION;
                theme = "容量规划与成本优化";
                concept = "FinOps-" + quarter + "-" + (serviceIdx % 150);
                title = quarter + " " + service + " 弹性扩容与降本复盘";
                content = owner + " 复盘 " + region + " 集群「" + service + "」近 30 天资源利用率，通过调整 HPA 弹性阈值与冷数据压缩，"
                        + (hotTerm != null ? "降低 " + hotTerm + " 峰值内存冗余 " : "降低计算与存储总成本 ")
                        + savePct + "%，同时保留 2 倍流量突增余量。" + hubClause;
                tags.add("finops");
                tags.add("capacity");
            }
            default -> {
                eventType = (seq % 17L == 0L) ? EventType.CORRECTION : EventType.UPDATE;
                theme = "客户交付与方案变更";
                concept = "交付单-" + (topicIdx % 600);
                title = dateLabel + " " + service + " 私有化交付参数更新";
                content = owner + " 更新客户私有化环境「" + service + "」(" + version + ") 的部署清单与维护窗口，"
                        + (hotTerm != null ? "明确 " + hotTerm + " 集群独立命名空间隔离规范，" : "")
                        + "验收压测达到 QPS " + qps + " 且 P99 稳定在 " + p99Ms + "ms 内。" + hubClause;
                tags.add("delivery");
                tags.add(region);
            }
        }

        return new MemoryEvent(
                "yr-bg-" + seq,
                "yr-topic-" + topicIdx,
                eventType,
                title,
                content,
                tags,
                entities,
                SCHEMAS[(int) (seq % SCHEMAS.length)],
                theme,
                concept,
                List.of(),
                TemporalRange.point(occurredAt, TemporalPrecision.EXACT, dateLabel, 0.90),
                learnedAt,
                "benchmark-year",
                0.90,
                false
        );
    }

    /**
     * Power-law / Zipf-like skewed sampler: small fraction of hot entities/services + wide long tail.
     */
    private static int sampleSkewed(Random rng, int poolSize) {
        double u = rng.nextDouble();
        double skewed = u * u * u; // cubic skew: top 10% items receive ~46% hits, long tail spans full pool
        return Math.min(poolSize - 1, (int) (skewed * poolSize));
    }
}
