# ChronoEngram 产品定位与系统边界

## 1. 一句话定位

ChronoEngram 是一个时序记忆图上的 Top-K 上下文选择引擎：

> 从不断增长、带时间和关系的 Memory Graph 中，找出当前线索下最值得进入上下文窗口的 K 条记忆。

它不是问答系统，也不是通用智能体。问题句、陈述句和关键词都只被视为回忆线索。

## 2. 核心输入与输出

写入输入：

- 原始记忆内容。
- 事情发生的时间 `occurredTime`。
- 系统得知该记忆的时间 `learnedAt`。
- 来源、实体、主题和关系等可选元数据。

召回输入：

- 回忆线索 `cue`。
- 最大结果数 `K`。
- 可选上下文预算 `maxTokens`。
- 可选时间、来源和记忆类型过滤条件。

唯一核心输出是 `ContextPack`：

```text
ContextPack {
  cue
  selectedMemories[]
  totalEstimatedTokens
  truncated
}

SelectedMemory {
  eventId
  originalContent
  occurredTime
  learnedAt
  source
  score
  matchReason
  recallPath[]
  confidence
}
```

输出保留证据，不包含系统生成的最终答案。

## 3. 系统负责什么

### 3.1 记忆存储

- 以不可变事件保存原始记忆。
- 维护发生时间和得知时间两条时间语义。
- 用新事件表达确认、纠正、补充和回忆，不覆盖历史。
- 保留来源和溯源关系。

### 3.2 记忆组织

- 维护 Schema、Theme、Concept、Trace 等分层节点。
- 维护主题归属、时间先后、别名、共现和来源关系。
- 自动标签和本地 embedding 只用于建立索引与关联。

### 3.3 记忆召回

- 关键词、语义向量、时间、图路径和稀疏联想多路召回。
- 扩散激活用于发现相关记忆。
- 证据不足时拒绝召回，不强行补满 K。

### 3.4 上下文选择

- 综合相关性、时间适配、关系强度、重要度、可信度和激活状态排序。
- 去除重复与近重复记忆。
- 在 K 和 token budget 内兼顾信息覆盖与多样性。
- 返回原文、分数、原因和路径。

### 3.5 记忆生命周期

- 巩固：把重复痕迹压缩为可检索的上层摘要，同时保留溯源。
- 强化：成功召回可以提高关联权重。
- 衰减：降低长期无用线索的检索权重，不删除原始事实。
- 纠错：新认知作为新事件加入同一主题时间轴。

## 4. 系统明确不负责什么

- 不根据召回结果生成自然语言答案。
- 不通过多跳关系推导数据库中没有的新事实。
- 不判断现实世界真伪，只记录来源、时间和置信度。
- 不做业务决策、建议、规划或任务执行。
- 不维护聊天人格和多轮对话状态。
- 不为了凑满 K 返回证据不足的记录。

上层应用可以把 `ContextPack` 交给搜索界面、规则程序或模型，但这些能力不属于 ChronoEngram 内核。

## 5. 允许存在但必须受限的智能能力

### 查询归一

允许把“考上的大学”“被大学录取”归一为同一检索线索。归一只能改写表达，不能补充事件、学校或时间。

### 关系遍历

允许沿 `PART_OF`、`RELATED`、`SAME_TOPIC` 等边寻找候选。遍历结果仍必须落回已有 `MemoryEvent`，不能把路径组合成新事实。

### 摘要与巩固

允许生成索引摘要以降低存储和上下文成本。摘要必须保留来源事件 ID，并且不能替代原始记录成为不可追溯的事实。

### 本地语义模型

允许用于 embedding、实体抽取、标签建议、别名识别和 rerank，不用于自由回答或事实生成。

## 6. Top-K 选择目标

可以把上下文选择写成约束优化问题：

```text
maximize  relevance
        + temporalFitness
        + associativeActivation
        + importance
        + sourceConfidence
        + diversity
        - redundancy
        - uncertainty

subject to selectedCount <= K
           estimatedTokens <= maxTokens
           every result traces to an existing MemoryEvent
```

第一阶段不必一次实现所有项，但接口和评测应围绕这个目标设计。

## 7. 核心评测

主要指标：

- `Precision@K`：进入上下文的记忆有多少真正相关。
- `Recall@K`：应该被召回的记忆有多少进入上下文。
- `MRR / NDCG@K`：高价值记忆是否排在前面。
- `DuplicateRate@K`：上下文中的重复比例。
- `Coverage@K`：是否覆盖必要的主题、时间和来源。
- `Abstention Precision`：无证据时是否正确返回空集合。
- `Token Utilization`：有限预算是否用于高价值内容。
- 延迟、索引增长速度和增量写入成本。

不把回答流畅度、推理能力或对话体验作为内核指标。

## 8. 当前命令的边界

- `add`：写入记忆事件。
- `search`：多路召回并选择 Top-K 记忆。
- `recall`：使用扩散激活召回相关记忆。
- `timeline`：读取同一主题的事件时间轴。
- `reindex` / `relearn`：重建索引与联想结构。

这些命令输出记忆及其元数据，不输出综合答案。
