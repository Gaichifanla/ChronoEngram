# 稀疏联想记忆引擎架构与演进

本文档记录 ChronoEngram 当前生产架构的核心设计：以**无损持久化数据库**为底座、以**稀疏联想扩散**为主导检索通道，并配合 **LSM-Tree 风格后台巩固** 实现百万到千万级规模下的低延迟、可解释长期记忆检索。

---

## 1. 设计目标与核心原则

与依赖 LLM 覆写摘要的记忆框架或受限于容量的经典人脑联想模型（Hopfield / SDM）不同，ChronoEngram 的目标是结合**联想记忆的多跳发散能力**与**数据库的无损海量存储特性**：

1. **无损存储（Lossless）**：原始 `MemoryEvent` 不可变追加，所有稀疏倒排（Unit → Event）完整持久化，永不因高频或容量上限主动丢失事件。
2. **读写解耦（LSM-Style）**：前台写路径相对历史语料规模 $N$ 为 $O(1)$ 增量落库（不扫描历史表），单条事件局部共现构边复杂度为 $O(k^2)$，并受 `SparseUnitEncoder.MAX_UNITS_PER_EVENT = 16` 硬封顶（单条最多产生 $16 \times 15 = 240$ 条局部有向边）；主事件表 `memory_events` 作为唯一事实源先持久落盘，派生索引写入支持故障隔离、补偿重试及后台水位线补建；读路径激活计数走无锁内存聚合异步刷盘。
3. **稀疏联想主导**：用开放域稀疏单元 + 有向 PMI×IDF 突触 + 倒排索引替代余弦向量主通道，余弦向量降级为默认关闭的可选弱辅助。
4. **防高频串台（Hub Isolation）**：高频泛词自动升级为 Super-Hub，仅禁止其作为扩散桥梁，保留其倒排归属。
5. **可解释与可控焦**：每条召回输出显式激活路径，并开放 `FAST/DEEP` 深度、`relation_kinds` 视角与多实体线索原语。

---

## 2. 数据库原生存储模型（PostgreSQL 16 + JSONL）

核心表定义位于 `src/main/resources/db/V2__associative_schema.sql`，所有表均以 `namespace` 作为最左索引键实现多租户/多 Agent 隔离：

| 表名 | 职责 | 关键索引与设计 |
|---|---|---|
| `memory_events` | 不可变双时间原始事件表 | `occurred_range` GiST、`pg_trgm` GIN、`learned_at` 水位线索引 |
| `assoc_units` | 稀疏语义单元词表（`ENTITY / CONCEPT / FEATURE / THEME / SCHEMA`） | `(namespace, normalized_label)` 唯一 B-Tree + `pg_trgm` GIN 兜底；维护 `doc_freq`、`activation_count`、`stability`、`degree` |
| `assoc_synapses` | 有向突触图（`CO_OCCUR` / `TEMPORAL` / `CORRECTION`） | `idx_assoc_synapses_spread (namespace, from_unit_id, weight DESC)` 支撑有界 Top-M 扩散 |
| `assoc_engram_postings` | 无损倒排表（Unit → Event + 特征强度 + `engram_norm`） | `idx_assoc_postings_lookup (namespace, unit_id, strength DESC, created_at DESC)` 支撑有界 `LATERAL` 倒排聚合 |
| `assoc_compaction_state` | LSM 巩固水位线与 $O(1)$ `engram_count` 计数器 | 避免千万级规模下 `COUNT(*)` 扫描倒排表 |

本地零依赖模式由 `JsonlAssociativeMemoryRepository` 通过 `JsonlFileStore` 以追加日志 + 内存倒排与邻接缓存实现同构语义。

---

## 3. 写入路径：零正则稀疏编码与增量落库

每次 `learn(MemoryEvent)` 只处理当前单条事件：

1. **开放域稀疏编码（`SparseUnitEncoder`）**：
   - 使用零正则 $O(N)$ `TextNormalizer` 与字符扫描抽取至多 16 个高信息量单元：显式实体/主题/概念、引号与书名号专有短语、英文/驼峰/代码标识符、中文复合名词短语（保留“每日站会”“周例会同步”“未来规划”“要点汇总”等完整词边界）。
2. **增量更新词频与倒排**：
   - 批量查询已存在单元，更新 `doc_freq`、按优先级提升词性（`ENTITY < CONCEPT < FEATURE < THEME < SCHEMA`）并写入 `assoc_engram_postings`。
3. **局部非 Hub 共现突触**：
   - 仅在当前事件的非 Hub 单元间更新有向 `CO_OCCUR` 边，不扫描历史表。

---

## 4. 评分模型与防串台机制（`AssociativeScoring`）

全局所有打分、Hub 判定、词性传导率与出度封顶逻辑统一收口在 `AssociativeScoring`（同时与 PostgreSQL SQL 表达式保持同源常量）：

- **平滑 IDF 稀有度**：
  $$\text{idf}(df, N) = \text{clamp}_{[0.15, 1.0]}\left(\frac{\ln(1 + (N+1)/(df+1))}{\ln(1 + (N+2)/2)}\right)$$
- **有向突触权重（条件概率 × 目标稀有度）**：
  $$w(A \to B) = \text{clamp}_{[0.02, 0.99]}\left(\frac{\text{co}(A, B)}{\max(1, df_A) + 0.8} \cdot (0.25 + 0.75 \cdot \text{idf}(df_B, N))\right)$$
  稀有专有名词指向另一节点时权重高；泛词指向专有名词时因分母 $df_A$ 大而被自然压低。
- **词性传导衰减（Type Conductivity）**：
  `ENTITY = 1.0`、`CONCEPT = 0.95`、`FEATURE = 0.45`、`THEME = 0.40`、`SCHEMA = 0.0`。
- **Super-Hub 自动隔离**：
  - `SCHEMA` 类型恒视为 Hub；
  - 当语料数 $N \ge 30$、单元文档频次 $df \ge 20$ 且占比 $df / N > 12\%$ 时自动判定为 Hub，禁止参与边扩散，同时保留完整倒排。

---

## 5. 召回路径：单条递归 CTE 扩散与无锁热点刷新

1. **一次种子解析与 `AUTO` 复用**：
   - `resolveSeeds` 先对显式 `entities` 与提取的查询词做 B-Tree 精确命中，无命中再回退 `pg_trgm` 模糊匹配，并按 IDF 赋予初始激活度。
   - `AUTO` 模式下若 `FAST`（2 跳）召回不足 `topK`，升级至 `DEEP`（3 跳）时直接复用已解析的 `ResolvedSeeds`，避免重复查询词表。
2. **PostgreSQL 16 单次往返扩散（`SpreadQuery`）**：
   - `PostgresAssociativeMemoryRepository.spreadAndScoreBySeeds(SpreadQuery)` 通过单条 `WITH RECURSIVE + CROSS JOIN LATERAL` SQL 完成：
     - 多跳扩散（防 2 跳回弹 `e.to_unit_id <> sp.prev_unit_id`）；
     - 源端与目标端双侧 Hub 抑制；
     - 每词出边有界 `LATERAL LIMIT` + 竞争抑制 `activated LIMIT`；
     - 有界倒排聚合（`postingCapPerUnit = 400 / 800`）与 `NOT ev.deleted` 过滤。
   - 查询复杂度被锁死在常数窗口 $O(\text{activeUnitLimit} \times \text{postingCapPerUnit})$。
3. **无锁异步激活统计**：
   - 召回命中后仅在 `ConcurrentHashMap<String, LongAdder>` 累加激活次数，由后台守护线程按批次排序后执行无死锁批量 `UPDATE`（JVM 关闭时由 `MemoryRuntime.close()` 自动刷盘）。
4. **融合与上下文裁剪（`ContextPackSelector`）**：
   - 稀疏联想作为主导通道（高 RRF 权重），结合词法、时间轴最新更正置顶与 `max_tokens` 预算裁剪输出可解释 `ContextPack`，证据不足时自动拒答（abstain）。

---

## 6. LSM-Tree 风格后台联想巩固（`AssociativeConsolidator`）

前台写入只负责本地共现，跨事件关系与全局图治理交给独立进程 `./run-consolidator.sh`（或内嵌 `ConsolidationScheduler`）：

- **Minor Consolidation（增量水位线）**：
  - 优先触发前台热重试钩子（如已绑定）；
  - 按 `last_processed_learned_at` 水位线分批拉取新事件；
  - 幂等补建缺失的稀疏联想倒排、时间轴关系与分层图（`TRACE` / `CONCEPT` / `THEME` / `SCHEMA`）节点及边；
  - 沿同主题时间轴编织跨事件 `TEMPORAL` 突触，沿 `CORRECTS / UPDATES / CONFIRMS` 关系编织 `CORRECTION` 突触。
- **Major Consolidation（全量压实）**：
  - 在 PostgreSQL 上通过 `consolidateSmart(true)` 走 **零 JVM 堆内** 路径（`consolidateMajorInPlace`）：
    1. 清理已软删事件的孤儿倒排；
    2. SQL 端直接筛选 Hub 单元 ID（不加载全量词表）；
    3. 集合式 SQL 原地重算全图有向 PMI×IDF 权重；
    4. 删除 Hub 关联边、低于阈值的弱边，并按窗口函数将每词每类出度裁剪至 Top-64；
    5. 同步 `assoc_units.degree` 与 `assoc_compaction_state.engram_count`。

### 6.1 写入一致性与故障恢复三大不变式

主表 `memory_events` 是唯一持久真源，时间轴、分层图与稀疏联想均为可重建派生索引，统一按 `MemoryScope(namespace, userId, agentId)` 作用域隔离（单用户默认 `default/default` 保持原 `namespace` 兼容，多用户共用 `namespace` 时派生索引与水位线完全按 `scope.derivedNamespace()` 物理隔离），在单进程与多进程下均遵循三条硬约束：

1. **跨实例原子幂等与部分损坏自愈**：
   - 稀疏联想在 PostgreSQL 侧通过 `assoc_indexed_events (namespace, event_id, expected_posting_count)` 唯一认领表配合 `INSERT ... ON CONFLICT DO NOTHING RETURNING` 在单事务内原子竞争索引权，并在同一事务内执行 `doc_freq = doc_freq + 1`、`co_count = co_count + 1` 与 `engram_count` 更新；`hasEngram` 与后台巩固均校验真实倒排条数 `>= expected_posting_count`，无论全量还是部分倒排损坏（如 3 条删 1 条）都能自动补齐且**绝不重复累加词频与统计量**。
   - 时间轴按 `uq_memory_event_relations_edge (namespace, from_event_id, to_event_id, relation_type)` 唯一约束去重。
   - 分层图将节点与边合并至单事务提交，非 `TRACE` 语义节点（`SCHEMA`/`THEME`/`CONCEPT`）通过部分唯一索引 `uq_memory_graph_semantic_node` + `RETURNING id` 做跨进程规范 ID 映射，图边按 `uq_memory_graph_links_edge` 去重，并按事件期望 `DERIVED_FROM` 出边数精准检测并修复全部或部分出边损坏。
   - 数据库迁移由 `chrono_schema_migrations` 版本表 + PostgreSQL Advisory Lock 管理（`V1`–`V5`），旧库升级时按顺序先清理重复关系与重复语义节点再建唯一约束，后续启动仅检查版本表不重复扫大表。
2. **并发遗忘不可逆与统计等价**：
   - 单进程 / JSONL 层由 `EventLockRegistry` 提供按 `eventId` 分段锁与进程级维护读写锁（`maintenanceReadLock` / `maintenanceWriteLock`），`add` / `deleteByPrefix` 持读锁并发执行，`rebuildAssociativeMemory` / `reindexGraph` 持写锁串行化，彻底消除 JSONL 重建复活已删除事件。
   - 跨进程 PostgreSQL 层所有派生索引增量写入、后台巩固以及**全量重建 `replaceAll()`** 都在事务内对当前 `MemoryScope` 下的 `memory_events` 执行 `SELECT ... FOR SHARE` 行锁校验；若重建期间有事件被软删，`replaceAll()` 在事务内直接从剩余有效倒排重新计算 `doc_freq`、`co_count`、`weight` 与 Hub 过滤，使最终索引与干净重建结果严格一致。
3. **派生索引全可重建**：内存待补偿队列仅为有界热重试缓冲（上限 `4096`）；全量重建后的并发新增追平仅执行单次 $O(N)$ 差集扫描（避免逐条回查导致的 $O(N^2)$ 开销）；任意派生索引发生完整或部分损坏均可从 `memory_events` 无损恢复。

---

## 7. 通用查询原语与统一代码抽象

- **查询原语**：`RecallRequest` → `AssociativeRetriever` → `AssociativeMemoryEngine` 全链路支持：
  - `mode`：`AUTO` / `FAST` / `DEEP`
  - `relationKinds`：`CO_OCCUR` / `TEMPORAL` / `CORRECTION`
  - `entityCues`：多实体联合起跳
  - `requiredTags` / `eventTypes` / `occurredFrom..occurredTo`：硬过滤条件
- **持久化与领域统一抽象**：
  - `AssociativeScoring` + `DirectedEdge`：统一打分公式、Hub 阈值、有向边值对象与出度裁剪。
  - `SpreadQuery`：替代多参列表的不可变扩散查询参数对象。
  - `PostgresJdbc`：统一全部 5 个 PG 仓库/灌库器的事务管理、500 条分块批处理与 SQL 数组编解码。
  - `JsonlFileStore`：统一全部 4 个 JSONL 仓库的缓冲流读写与快照重写。

---

## 8. 千万级压测与执行计划验证

项目内置 1 年跨度多领域富文本生成器（`RichYearCorpusGenerator`）与 PostgreSQL 原生 `COPY FROM STDIN` 灌库器（`PostgresAssociativeBulkLoader`）：

```bash
# 1. 1000 万事件流式编码 & Zipfian Hub 隔离压测（零 PG 依赖，恒定堆内存）
./run-benchmark.sh --backend stream --events 10000000

# 2. PostgreSQL 16 百万/千万级 COPY 灌库 + 递归 CTE 压测 + EXPLAIN (ANALYZE, BUFFERS)
CHRONO_PG_URL=jdbc:postgresql://localhost:5432/chrono_engram \
CHRONO_PG_USER=chrono CHRONO_PG_PASSWORD=chrono_dev \
  ./run-benchmark.sh --backend pg --events 1000000 --explain
```

评测指标覆盖：跨年 2 跳 / 3 跳 / 多实体联合 / 更正链的 `Recall@1`、`Recall@5`、`MRR`、`P50/P95/P99` 延迟，以及 `HubLeakRate`（目标 `0.00%`）和 `CorrectionPerspectiveIsolation`（目标 `100%`）。
