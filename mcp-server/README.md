# ChronoEngram MCP Server

独立解耦的 Model Context Protocol（MCP）`stdio` 服务端模块，将 ChronoEngram 的双时间无损记忆库、稀疏联想多跳扩散、时间轴纠错与 `ContextPack` 预算裁剪能力暴露给支持 MCP 的 Agent / IDE 客户端（Claude Code、Cursor、Codex、Claude Desktop、DeerFlow、Antigravity 等）。

## 暴露给 Agent 的 6 个工具

| 工具名 | 作用 |
|---|---|
| `memory_add` | 写入一条不可变双时间记忆事件（自动抽取稀疏单元并增量更新联想倒排与共现突触） |
| `memory_recall` | 稀疏联想主导的多路召回 + 最新更正置顶 + `max_tokens` 预算裁剪 + 低证据拒答，返回带激活路径的 `ContextPack` |
| `memory_timeline` | 按主题查看 `OBSERVATION -> CONFIRMATION / CORRECTION / UPDATE` 演化时间轴 |
| `memory_recent` | 按入库时间倒序查看最近写入的记忆事件 |
| `memory_forget` | 软删除指定事件并同步移除联想倒排索引 |
| `memory_stats` | 查看当前命名空间的事件数、稀疏单元数、突触数与索引状态 |

### `memory_recall` 支持的查询原语

| 参数 | 类型 | 说明 |
|---|---|---|
| `cue` | `string` | 自然语言回忆线索、问题或关键词（提供 `entities` 或时间范围时可留空） |
| `mode` | `string` | 扩散深度：`AUTO`（默认，优先 FAST 不足再自动升级 DEEP）、`FAST`（2 跳）、`DEEP`（3 跳） |
| `relation_kinds` | `string[]` | 突触视角过滤：`CO_OCCUR`（共现）、`TEMPORAL`（同主题时序）、`CORRECTION`（更正/更新链） |
| `entities` | `string[]` | 显式多实体联合线索（直接作为高权重种子参与扩散） |
| `tags` | `string[]` | 标签硬过滤（至少命中其一） |
| `event_types` | `string[]` | 事件类型硬过滤：`OBSERVATION` / `ACTION` / `CONFIRMATION` / `CORRECTION` / `UPDATE` / `RECALL` |
| `top_k` / `max_tokens` | `integer` | 返回条数上限（默认 5）与估算 token 预算上限（默认 1500） |
| `occurred_from` / `occurred_to` | `string` | ISO-8601 发生时间区间过滤 |
| `source` / `min_confidence` | `string` / `number` | 来源过滤与最低置信度阈值 `[0.0, 1.0]` |

## 打包与挂载

先在仓库根目录编译并打包独立可执行 jar（`mcp-server/target/chrono-engram-mcp.jar`）：

```bash
mvn install -DskipTests
mvn -f mcp-server/pom.xml package -DskipTests
```

[`run-mcp.sh`](run-mcp.sh) 会自动优先以 fat jar 启动，并保证 `stdout` 严格仅输出 JSON-RPC 2.0 协议帧（日志重定向至 `stderr`）。

### 方案 A：零依赖本地 JSONL 模式

```json
{
  "mcpServers": {
    "chrono-engram": {
      "command": "/path/to/ChronoEngram/mcp-server/run-mcp.sh",
      "env": {
        "CHRONO_STORAGE": "jsonl",
        "CHRONO_NAMESPACE": "default",
        "CHRONO_CONSOLIDATION_EMBEDDED": "true",
        "JINJIN_SEMANTIC_URL": "off"
      }
    }
  }
}
```

### 方案 B：PostgreSQL 16 生产模式

先在根目录执行 `docker compose up -d` 启动 PostgreSQL 16：

```json
{
  "mcpServers": {
    "chrono-engram": {
      "command": "/path/to/ChronoEngram/mcp-server/run-mcp.sh",
      "env": {
        "CHRONO_STORAGE": "postgres",
        "CHRONO_PG_URL": "jdbc:postgresql://localhost:5432/chrono_engram",
        "CHRONO_PG_USER": "chrono",
        "CHRONO_PG_PASSWORD": "chrono_dev",
        "CHRONO_NAMESPACE": "default",
        "JINJIN_SEMANTIC_URL": "off"
      }
    }
  }
}
```

PostgreSQL 模式下推荐同时运行根目录独立后台巩固进程 `./run-consolidator.sh`（或设置 `"CHRONO_CONSOLIDATION_EMBEDDED": "true"` 开启内嵌调度）。数据库连接未通过环境变量指定时，默认回退读取 `src/main/resources/application.properties`。
