# ChronoEngram

ChronoEngram（时忆）是一个本地优先的实验性记忆检索引擎。它研究一个明确的问题：如何从不断增长、带时间和关系的 Memory Graph 中，选出最值得进入上下文窗口的 K 条记忆。

系统只负责记忆的写入、组织、巩固、联想和 Top-K 上下文选择，不负责自然语言回答、事实推理、业务决策或任务执行。详细边界见 [产品定位与系统边界](docs/product-scope.md)。

项目不依赖在线大模型。可选的 Python 语义侧车使用本地语义模型，也可以关闭并回退到 Java 规则引擎。

## 核心模型

- **双时间事件**：分别记录事情实际发生的 `occurredTime` 和系统得知它的 `learnedAt`。
- **认知事件流**：确认、纠正、更新和回忆都是新的不可变事件，不覆盖历史认知。
- **主题时间轴**：同一主题通过 `CONFIRMS`、`CORRECTS`、`UPDATES`、`RECALLS` 等关系串联。
- **分层语义图**：按照 Schema → Theme → Concept → Trace 组织回忆路径。
- **联想记忆网络**：使用 MemoryUnit、Synapse 和 MemoryEngram 实现稀疏编码与扩散激活。
- **多路召回**：组合关键词、分层图、可选语义向量和联想网络。
- **上下文选择**：在数量或 token 预算内完成相关性、时间、重要度、可信度与多样性的联合排序。

## 快速开始

需要 JDK 21。

```bash
mkdir -p target/classes
javac --release 21 -encoding UTF-8 -d target/classes $(find src/main/java -name '*.java')

# 禁用可选语义侧车，直接启动终端
JINJIN_SEMANTIC_URL=off java -Dfile.encoding=UTF-8 \
  -cp target/classes com.jinjin.memory.Main
```

进入终端后可以尝试：

```text
add 张三上周一离职，我今天才知道。
add HR今天确认张三已经离职。
timeline 张三离职
search 张三发生了什么？
recall 张三离职
timeline 张三离职
stats
```

## 主要命令

| 命令 | 作用 |
|---|---|
| `add <内容>` | 写入一条自然语言记忆事件 |
| `search <查询>` | 混合搜索记忆 |
| `recall <线索>` | 使用扩散激活进行联想回忆 |
| `timeline <主题>` | 查看同主题事件时间轴 |
| `list` / `show <id>` | 列出或查看记忆 |
| `reindex` | 重建分层图、时间轴和关键词索引 |
| `relearn` | 重建稀疏联想网络 |
| `stats` | 查看记忆与索引状态 |
| `seed-life [数量]` | 生成国内人生记忆与标准评测题，默认 50000 条 |
| `seed-life-story` | 写入人工校验的陈明人生主时间线，可与压力测试数据共存 |
| `benchmark-life` | 运行人生记忆检索评测并输出 Top1、Recall@K、MRR 与延迟 |

## 项目结构

```text
src/main/java/       Java CLI、领域模型、检索与持久化
semantic-service/    可选 Python 本地语义侧车
docs/                架构与模型设计文档
data/                本地记忆数据（已被 Git 忽略）
```

详细文档：

- [时间事件模型](docs/temporal-event-model.md)
- [能力与竞品差距评估](docs/competitive-gap-analysis.md)
- [分层记忆模型](docs/hierarchical-memory-model.md)
- [联想记忆 MVP](docs/associative-memory-mvp.md)
- [终端使用说明](docs/mvp-terminal-usage.md)
- [命令架构](docs/terminal-command-architecture.md)

## 当前状态

项目处于 MVP / research prototype 阶段。目前默认使用 JSONL 持久化，后续计划迁移到 PostgreSQL，并继续完善中文时间解析、实体识别、索引性能与评测体系。

## 人生记忆评测集

```bash
JINJIN_SEMANTIC_URL=off java -cp target/classes \
  com.jinjin.memory.Main seed-life 50000
```

生成的数据用于压力与排序评测，包含人生事件、所学知识、人际关系、确认纠正、近似复述和高相似干扰项。它不是可信传记；人物关键事实应通过 `seed-life-story` 写入人工校验的主时间线。标准题写入 `data/benchmarks/life-questions.jsonl`，其中保存问题类别、正确主题和正确事件 ID。

完成灌入后运行：

```bash
JINJIN_SEMANTIC_URL=off java -Xmx3g -cp target/classes \
  com.jinjin.memory.Main benchmark-life
```
