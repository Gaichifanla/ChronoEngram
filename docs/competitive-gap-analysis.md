# ChronoEngram 能力与竞品差距评估

> 评估日期：2026-10-25。本文只评估记忆存储、组织、召回和上下文选择，不把问答生成或 Agent 编排算作项目能力。

## 1. 结论

ChronoEngram 当前属于“方向明确、模型已有特色、工程仍处于研究原型”的阶段。

- 产品定位正确：它应是可挂载的 Memory Runtime，不是 Elasticsearch，也不是问答系统。
- 最接近的参照物是 Zep / Graphiti，其次是 Mem0。
- 双时间不可变事件、认知事件链和本地优先是当前最有价值的基础。
- 稀疏联想网络有研究差异化，但目前编码单元较粗、召回需扫描 Engram，尚未证明优于成熟混合检索。
- 最大差距不是继续增加一种“智能算法”，而是把写入质量、统一召回、预算选择、持久化和真实评测做成闭环。

综合判断：研究模型约为 6/10，检索原型约为 4/10，工程产品化约为 2/10。当前还不能与成熟产品做同口径效果比较。

## 2. 当前已经具备的能力

### 2.1 记忆事实底座

- 不可变 `MemoryEvent`。
- `occurredTime` 与 `learnedAt` 双时间语义。
- OBSERVATION、CONFIRMATION、CORRECTION、UPDATE、RECALL 等事件类型。
- 同主题事件链和来源置信度。
- 原始内容保留，派生结构可以回到 Trace。

### 2.2 记忆组织

- Schema、Theme、Concept、Trace 分层节点。
- PART_OF、RELATED、DERIVED_FROM 等关系。
- 自动标签、实体、主题和概念提示。
- 可选 Python 本地语义侧车与 sentence-transformers embedding。

### 2.3 召回

- 中文关键词倒排候选。
- 规则查询归一与最低证据门槛。
- 分层图级联召回和回忆路径。
- 关键词、图和可选向量信号合并。
- 结果去重和无证据拒绝。
- 稀疏 MemoryUnit、Synapse、Engram、扩散激活与召回强化。

### 2.4 实验与可观察性

- CLI 写入、搜索、联想、时间轴、重建索引和统计。
- 约 15 万条合成数据压力测试。
- 自建 1000 题 Top1、Recall@K、MRR 和延迟评测。

自建评测可以用于版本回归，但数据由同一个模板生成，不能证明对真实表达、开放世界查询或公开基准同样有效。

## 3. 与代表性系统的比较

### 3.1 Mem0

Mem0 的写入链路包含已有上下文查找、事实抽取、去重、embedding 和实体链接；检索融合语义、关键词、实体和时间信号，并支持 user、agent、app、run 等作用域。其官方评测覆盖 LoCoMo、LongMemEval 和百万到千万 token 的 BEAM。

ChronoEngram 的优势：

- 更明确地保存原始事件，而不是默认只保存模型抽出的事实。
- 对“事情何时发生”和“系统何时得知”有清晰领域语义。
- 默认本地模型，不依赖在线 LLM。
- 联想网络可以成为独立实验方向。

主要差距：

- 没有成熟的原子事实抽取、写入前上下文查找和语义去重。
- 没有 user / agent / app / run 多维作用域。
- 没有向量数据库、ANN、可插拔 reranker 和生产 API。
- 没有公开基准和大规模 token 预算评测。

参考：[Mem0 How it works](https://github.com/mem0ai/mem0/blob/main/docs/core-concepts/how-it-works.mdx)、[Mem0 Memory Evaluation](https://github.com/mem0ai/mem0/blob/main/docs/core-concepts/memory-evaluation.mdx)。

### 3.2 Zep / Graphiti

这是最接近 ChronoEngram 目标的系统。Graphiti 以 Episode 为来源节点，抽取实体和事实边，保存来源关系并增量更新时序知识图。事实边使用 `valid_at`、`invalid_at`、`created_at`、`expired_at` 表达事实在现实世界和系统认知中的生命周期。

Graphiti 的检索已经支持 BM25、向量、图遍历、RRF、MMR、节点距离、episode mentions 和 cross-encoder 等多种组合。

ChronoEngram 的优势：

- `MemoryEvent` 对原始经历、确认、纠正和回忆事件的表达更直观。
- 不可变认知事件链避免静默覆盖历史。
- 系统边界更窄，明确只输出记忆上下文。

主要差距：

- 当前图主要是分类层级，不是真正的“实体 - 关系事实 - 实体”时序图。
- 只有事件发生与得知时间，没有事实关系的有效区间和失效区间。
- `topicKey` 和节点合并主要依赖规则字符串，实体解析和消歧较弱。
- 没有自定义 ontology、图后端、并行摄取和异步构图。
- 没有成熟的 RRF、MMR、本地 cross-encoder 和按中心实体距离重排。

参考：[Graphiti Overview](https://help.getzep.com/graphiti/getting-started/overview)、[Searching the Graph](https://help.getzep.com/graphiti/working-with-data/searching)、[Zep Facts](https://help.getzep.com/v4/facts)。

### 3.3 Letta

Letta 是完整的 stateful agent runtime。它把 Memory Block 直接放入上下文窗口，并提供 core、recall、archival memory、字符预算、共享块和 Agent 自编辑能力。

它与 ChronoEngram 不是完全同层的竞品：Letta 包含 Agent 生命周期和执行框架，而 ChronoEngram 应作为更底层、与模型无关的外置记忆挂载。

值得借鉴的部分：

- 明确的一等上下文预算。
- 可共享、只读和可编辑的记忆空间。
- 对上下文窗口内容的可观察性。

不建议跟进的部分：

- Agent 人格、工具执行、对话编排和模型自主改写记忆不属于本项目内核。

参考：[Letta Memory Blocks](https://docs.letta.com/v1-sdk/memory/memory-blocks)、[Stateful Agents](https://docs.letta.com/v1-sdk/concepts/stateful-agents)。

### 3.4 LangGraph Store

LangGraph 用 namespace、Store 和 checkpointer 提供跨线程长期记忆和线程内短期状态，支持 JSON 文档、过滤和语义搜索。它的优势是与 Agent 工作流的集成和成熟持久化接口，记忆模型本身比 ChronoEngram 更通用、更扁平。

ChronoEngram 的时序图和联想模型更有研究深度，但缺少 LangGraph 已具备的 namespace、PostgreSQL Store、并发和集成生态。

参考：[LangGraph Memory](https://github.com/langchain-ai/docs/blob/main/src/oss/concepts/memory.mdx)。

## 4. 能力评分

| 能力 | 当前水平 | 与先进系统差距 |
|---|---:|---|
| 产品边界 | 8/10 | 已较清晰，需要落实到统一 API |
| 原始事件与溯源 | 7/10 | 需要租户、来源版本和删除传播 |
| 时间模型 | 6/10 | 缺事实有效期、失效期和点时查询 |
| 图模型 | 4/10 | 当前更像分类图，缺时序事实边和实体消歧 |
| 写入提炼 | 3/10 | 缺原子事实抽取、写入去重、冲突识别、异步任务 |
| 混合召回 | 4/10 | 缺 BM25、ANN、RRF、MMR、cross-encoder |
| 联想记忆 | 4/10 | 机制已跑通，但编码粗、全量扫描、缺独立收益证明 |
| ContextPack | 2/10 | 只有文档定义，尚无 token budget 选择器 |
| 记忆生命周期 | 3/10 | 有强化和事件纠正，缺巩固、衰减、压缩和反馈评估 |
| 存储与扩展性 | 2/10 | JSONL 全量加载，缺事务、并发和增量查询 |
| 多租户与治理 | 1/10 | 缺 namespace、ACL、保留策略、审计和隐私删除 |
| API 与集成 | 1/10 | 只有 CLI，缺 Java API、REST/gRPC、MCP 和 SDK |
| 评测可信度 | 2/10 | 只有同分布合成题，缺真实标注和公开基准 |

## 5. 当前最影响效果的五个问题

1. 写入质量不足。错误实体、主题或 topicKey 会永久污染图，后续检索无法靠调分彻底补救。
2. 图不是事实图。节点和边主要表达分类、来源和共现，无法准确表示“谁在什么时间与什么对象存在何种关系”。
3. 召回器尚未统一。`search` 与 `recall` 是两条输出链路，尚未共同竞争同一个 ContextPack 预算。
4. 存储阻碍算法验证。JSONL 全量读取和 Engram 扫描使规模、并发和延迟实验失真。
5. 评测数据与生成逻辑同源。93% 级自建指标主要说明模板内排序有效，不能与公开产品报告直接比较。

## 6. 推荐路线

### P0：先完成记忆内核闭环

- 落地 `RecallRequest -> ContextPack`，统一关键词、向量、图和联想候选。
- 同时支持 `K`、`maxTokens`、最低证据和来源过滤。
- 引入候选接口、统一分数解释和去重多样化选择器。
- 指标增加 Precision@K、NDCG@K、DuplicateRate、Abstention Precision 和 Token Utilization。

### P1：迁移 PostgreSQL

- 事件、实体、事实边、来源和时间关系分别建表。
- PostgreSQL FTS 提供关键词候选，pgvector 提供 ANN 候选。
- 增加 namespace、user、agent、app、run 和 source 作用域。
- 保证事务、幂等写入、并发和软删除传播。

### P2：构建真正的时序事实图

- 写入单位从单个文本升级为 Episode。
- 本地模型抽取原子事实、实体、关系和来源证据。
- 为事实边增加 validFrom、validTo、learnedAt、invalidatedAt。
- 做实体消歧、别名、写入去重和冲突事件化。

### P3：升级上下文选择

- BM25、ANN、图邻域和联想网络并行召回。
- 用 RRF 合并异构分数。
- 使用本地 BGE cross-encoder rerank。
- 使用 MMR 或子模优化控制重复与覆盖。
- 联想网络必须通过消融实验证明对 Recall@K 或长尾召回有独立收益，否则降为实验插件。

### P4：建立可信评测

- 保留现有数据只做性能回归。
- 新建人工标注的中文长期记忆集，包含改写、时间、纠正、冲突、无答案和近似干扰。
- 接入 LoCoMo、LongMemEval，条件允许时接入 BEAM 子集。
- 分离 extraction、candidate recall、rerank 和 context selection 四阶段指标。

## 7. 应当坚持的差异化

- 本地优先，不把在线 LLM 作为运行前提。
- 原始 Episode 与派生 Fact 分离，所有派生结果可溯源。
- 现实时间与系统得知时间分离。
- 纠正和确认作为事件，不静默覆盖历史。
- 只选择记忆上下文，不生成答案。
- 把联想机制当作可验证的召回算法，而不是神经科学叙事。

这条路线不会让 ChronoEngram 变成 Mem0 或 Zep 的缩小复制品。目标应是：做一个本地可部署、时间语义严格、可解释且可实验的 Memory Runtime。
