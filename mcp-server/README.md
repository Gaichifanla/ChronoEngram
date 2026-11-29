# ChronoEngram MCP Server

独立解耦的 Model Context Protocol (MCP) 服务端模块，通过 `stdio` 协议将 ChronoEngram 的双时间记忆库、时间轴纠错与 `ContextPack` 预算召回能力直接暴露给大模型客户端（Antigravity、Claude Desktop、Cursor 等）。

## 暴露给大模型的工具

| 工具名 | 作用 |
|---|---|
| `memory_add` | 写入一条不可变双时间记忆事件（自动解析发生时间/得知时间与主题链） |
| `memory_recall` | 多路 RRF 召回 + 最新更正置顶 + `max_tokens` 预算裁剪 + 低证据拒答，返回结构化 `ContextPack` |
| `memory_timeline` | 按主题查看 `OBSERVATION -> CONFIRMATION / CORRECTION / UPDATE` 演进时间轴 |
| `memory_stats` | 查看记忆库当前统计与索引状态 |

## 挂载到大模型客户端（极简配置）

直接使用内置启动脚本 `mcp-server/run-mcp.sh`：

```json
{
  "mcpServers": {
    "chrono-engram": {
      "command": "/Users/lcx/IdeaProjects/jinjin1/mcp-server/run-mcp.sh",
      "env": {
        "CHRONO_STORAGE": "postgres",
        "CHRONO_NAMESPACE": "default",
        "JINJIN_SEMANTIC_URL": "off"
      }
    }
  }
}
```

数据库连接默认读取 `src/main/resources/application.properties`（也可通过 `CHRONO_PG_URL` / `CHRONO_PG_USER` / `CHRONO_PG_PASSWORD` 环境变量覆盖）。
