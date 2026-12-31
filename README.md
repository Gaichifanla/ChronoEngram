# ChronoEngram

ChronoEngram（时忆）是一个**数据库原生的无损长期记忆存储与稀疏联想检索引擎**（Java 21 + PostgreSQL 16 / 本地 JSONL）。

它专注解决一个边界清晰的核心问题：如何把不断增长、跨度长达数年的双时间认知事件**无损持久化**，并在毫秒级内通过**稀疏联想扩散 + 时间演化聚合**，为上层 Agent 或用户选出最值得进入上下文窗口的 Top-K `ContextPack`。

系统严格保持**纯存储 + 检索引擎**定位，不依赖在线大模型、不烧 Token、不做自然语言回答或事实推理。详细边界见 [产品定位与系统边界](docs/product-scope.md)。

---

## 核心架构与特性

- **无损双时间事件流**：每条 `MemoryEvent` 同时记录发生时间（`occurredTime`）与得知时间（`learnedAt`），`CONFIRMATION` / `CORRECTION` / `UPDATE` 以不可变事件追加，永不覆写历史。
- **稀疏联想记忆主导通道**（详述见 [稀疏联想引擎设计](docs/sparse-associative-engine.md)）：
  - **开放域稀疏编码**：零正则 $O(N)$ `SparseUnitEncoder` 自动抽取 `ENTITY / CONCEPT / FEATURE / THEME / SCHEMA` 稀疏单元，不依赖外部 LLM。
  - **无损倒排 + 有向联想图**：`assoc_units` + `assoc_synapses` + `assoc_engram_postings`；写入相对历史数据总量 $N$ 为 $O(1)$ 增量落库（不扫描历史表），单条事件局部共现构边复杂度为 $O(k^2)$，且受 `MAX_UNITS_PER_EVENT = 16` 硬封顶（单条最多产生 $16 \times 15 = 240$ 条局部有向边）；召回采用 **有向条件概率 × IDF** 与词性传导衰减，支持 2~3 跳可解释联想。
  - **Super-Hub 自动隔离**：高频泛词（`doc_freq >= 20` 且语料占比 `> 12%`）自动断开联想扩散边但完整保留倒排索引，防止串台同时保证无损。
  - **PostgreSQL 16 单次往返扩散**：单条 `WITH RECURSIVE + CROSS JOIN LATERAL` SQL 完成多跳扩散、Hub 抑制与有界倒排打分；读路径激活计数采用无锁异步合并刷盘。
  - **余弦向量降级为可选辅助**：默认关闭（`chrono.vector.enabled=false`），稀疏联想与词法/时间轴共同构成确定性主检索栈。
- **LSM-Tree 风格后台联想巩固**：
  - 前台写入纯追加；后台独立进程 [`run-consolidator.sh`](run-consolidator.sh) 异步执行 **Minor 水位线增量织网**（编织跨事件 `TEMPORAL` / `CORRECTION` 突触）与 **Major 压实**（PG 端零堆内集合式 SQL 权重重算、Hub/弱边剪枝、每词出度 Top-64 封顶与孤儿清理）。
- **通用查询原语全链路贯通**：支持 `RecallMode`（`AUTO` / `FAST` / `DEEP`）、`relation_kinds` 视角筛选（`CO_OCCUR` / `TEMPORAL` / `CORRECTION`）、多实体线索 `entities`、`tags` / `event_types` / 双时间区间硬过滤，贯穿 Core、MCP、REST、CLI 与 Web UI。
- **多形态接入**：内置 **MCP stdio Server**（可直接接入 Claude Code / Cursor / Codex / DeerFlow 等 Agent）、**React + Ant Design 5 Web 控制台**与交互式 **CLI**。

---

## 项目结构

```text
ChronoEngram/
├── pom.xml                          # 核心引擎模块（chrono-engram，Java 21）
├── src/main/java/                   # 领域模型、稀疏联想引擎、LSM 巩固器、压测套件、PG/JSONL 持久化、CLI
├── src/main/resources/db/           # PostgreSQL 16 版本化迁移（V1~V5，由 chrono_schema_migrations 追踪）
├── mcp-server/                      # 独立 MCP stdio 服务端（6 个记忆工具，支持打包为可执行 fat jar）
├── web-console/                     # JDK 21 HttpServer REST API + React 18 / Ant Design 5 可视化控制台
├── semantic-service/                # 可选 Python 本地语义侧车（默认关闭，按需开启）
├── docker-compose.yml               # PostgreSQL 16 + pgvector 一键启动配置
├── run-consolidator.sh              # 独立后台联想巩固进程启动脚本
├── run-benchmark.sh                 # 1 年跨度千万级稀疏联想压测脚本
└── docs/                            # 架构与模型设计文档
```

---

## 快速开始

环境要求：**JDK 21**、**Maven 3.9+**；PostgreSQL 模式需 **Docker**（或本地 PostgreSQL 16）。

### 1. 编译核心引擎并运行测试

```bash
mvn install
mvn -f mcp-server/pom.xml test
mvn -f web-console/pom.xml test-compile
```

### 2. 启动 PostgreSQL 16（推荐）

```bash
docker compose up -d
```

> 默认创建数据库 `chrono_engram`（用户 `chrono` / 密码 `chrono_dev`），并按顺序自动初始化 `V1`–`V5` 迁移脚本（应用启动时由 `chrono_schema_migrations` 仅执行未应用的版本，避免大表重复扫描）。
> 如不想起数据库，可设置 `CHRONO_STORAGE=jsonl` 零依赖本地运行。

### 3. 启动交互式终端（CLI）

```bash
CHRONO_STORAGE=jsonl JINJIN_SEMANTIC_URL=off \
  mvn exec:java -Dexec.mainClass=com.jinjin.memory.Main
```

或使用 PostgreSQL 16：

```bash
CHRONO_STORAGE=postgres \
CHRONO_PG_URL=jdbc:postgresql://localhost:5432/chrono_engram \
CHRONO_PG_USER=chrono \
CHRONO_PG_PASSWORD=chrono_dev \
JINJIN_SEMANTIC_URL=off \
  java -Dfile.encoding=UTF-8 -cp "target/classes:$(mvn -q dependency:build-classpath -Dmdep.outputFile=/dev/stdout)" \
  com.jinjin.memory.Main
```

常用终端命令：

| 命令 | 作用 |
|---|---|
| `add <内容>` | 写入不可变双时间记忆事件并增量更新稀疏联想索引 |
| `pack <线索> [--mode auto\|fast\|deep] [--rel CO_OCCUR,CORRECTION] [--entity A,B] [--tag T] [--type CORRECTION]` | 执行完整多路召回 + `ContextPack` 预算裁剪与路径展示 |
| `recall <线索>` | 直接测试稀疏联想扩散回忆 |
| `search <查询>` | 混合检索记忆 |
| `timeline <主题>` | 查看同主题 `OBSERVATION -> CONFIRMATION / CORRECTION / UPDATE` 演化时间轴 |
| `consolidate [major]` | 手动触发一次 Minor / Major 联想巩固 |
| `list` / `show <id>` / `delete <id>` | 浏览、查看或软删除记忆 |
| `relearn` / `reindex` / `stats` | 重建索引或查看统计状态 |

---

## 后台巩固、MCP 接入、Web 控制台与大规模压测

### 后台独立联想巩固进程

```bash
# 常驻运行（默认每 30s 一次 Minor，每 20 轮一次 Major；PG 端自动走零堆内 SQL 压实）
CHRONO_PG_URL=jdbc:postgresql://localhost:5432/chrono_engram \
CHRONO_PG_USER=chrono CHRONO_PG_PASSWORD=chrono_dev \
  ./run-consolidator.sh --interval 30 --major-every 20

# 单次执行并退出（可加 --major 强制触发全量压实）
./run-consolidator.sh --once --major
```

### MCP Server（接入 Agent）

打包可执行 fat jar 后按 [mcp-server/README.md](mcp-server/README.md) 配置即可挂载到 Claude Code、Cursor、Codex、DeerFlow 等支持 MCP 的客户端：

```bash
mvn install -DskipTests
mvn -f mcp-server/pom.xml package -DskipTests
```

### Web 控制台

参见 [web-console/README.md](web-console/README.md)，支持数据库树浏览、时间轴画布、Recall 实验室（模式/关系视角/多实体/标签过滤）与命令控制台：

```bash
./web-console/run-web.sh
# 访问 http://127.0.0.1:8720
```

### 1 年跨度大规模压测（JSONL / PostgreSQL 16 COPY / 千万级流式）

```bash
# 1. 千万级流式语料 + 稀疏编码器吞吐与 Hub 隔离压测（无需 PG，恒定堆内存）
./run-benchmark.sh --backend stream --events 10000000

# 2. 本地 JSONL 端到端压测（默认 10 万条，含 2跳/3跳/更正视角隔离/Hub 零泄漏校验）
./run-benchmark.sh --backend jsonl --events 100000

# 3. PostgreSQL 16 原生 COPY 灌库 + 单条递归 CTE 扩散 + 真实 EXPLAIN (ANALYZE, BUFFERS)
CHRONO_PG_URL=jdbc:postgresql://localhost:5432/chrono_engram \
CHRONO_PG_USER=chrono CHRONO_PG_PASSWORD=chrono_dev \
  ./run-benchmark.sh --backend pg --events 1000000 --explain
```

---

## 配置优先级

环境变量（`CHRONO_*`） > 工作目录 `./application-local.properties` > 类路径 [`src/main/resources/application.properties`](src/main/resources/application.properties)。

常用环境变量：`CHRONO_STORAGE`（`postgres`/`jsonl`）、`CHRONO_PG_URL`、`CHRONO_PG_USER`、`CHRONO_PG_PASSWORD`、`CHRONO_NAMESPACE`、`CHRONO_ASSOCIATIVE_ENABLED`（默认 `true`）、`CHRONO_VECTOR_ENABLED`（默认 `false`）、`CHRONO_CONSOLIDATION_EMBEDDED`（默认 `false`）、`JINJIN_SEMANTIC_URL`（设为 `off` 关闭外部侧车）。

---

## 文档索引

- [稀疏联想引擎架构与演进](docs/sparse-associative-engine.md)（最新核心架构、数据库表设计、扩散算法、LSM 巩固与压测）
- [产品定位与系统边界](docs/product-scope.md)
- [双时间事件模型](docs/temporal-event-model.md)
- [MCP Server 接入说明](mcp-server/README.md)
- [Web Console 使用说明](web-console/README.md)
- [早期联想记忆 MVP 记录](docs/associative-memory-mvp.md)
- [分层记忆模型](docs/hierarchical-memory-model.md)
- [命令架构](docs/terminal-command-architecture.md)
