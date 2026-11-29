# ChronoEngram MCP Server

独立解耦的 Model Context Protocol (MCP) 服务端模块，通过 `stdio` 协议将 ChronoEngram 的双时间记忆库、时间轴纠错与 `ContextPack` 预算召回能力直接暴露给大模型客户端（Claude Desktop、Cursor、Antigravity 等）。

## 暴露给大模型的工具

| 工具名 | 作用 |
|---|---|
| `memory_add` | 写入一条不可变双时间记忆事件（自动解析发生时间/得知时间与主题链） |
| `memory_recall` | 多路 RRF 召回 + 最新更正置顶 + `max_tokens` 预算裁剪 + 低证据拒答，返回结构化 `ContextPack` |
| `memory_timeline` | 按主题查看 `OBSERVATION -> CONFIRMATION / CORRECTION / UPDATE` 演进时间轴 |
| `memory_stats` | 查看记忆库当前统计与索引状态 |

## 构建

```bash
# 1. 先安装核心模块到本地 Maven 仓库
mvn -f ../pom.xml install -DskipTests

# 2. 编译独立 MCP 模块
mvn compile
```

## 挂载到大模型客户端（MCP 配置示例）

在 Claude Desktop / Cursor / Antigravity 的 MCP 配置文件中添加：

```json
{
  "mcpServers": {
    "chrono-engram": {
      "command": "/opt/homebrew/opt/openjdk@21/bin/java",
      "args": [
        "-Dfile.encoding=UTF-8",
        "-cp",
        "/Users/lcx/IdeaProjects/jinjin1/mcp-server/target/classes:/Users/lcx/IdeaProjects/jinjin1/target/classes:/Users/lcx/.m2/repository/org/postgresql/postgresql/42.7.7/postgresql-42.7.7.jar:/Users/lcx/.m2/repository/com/zaxxer/HikariCP/4.0.3/HikariCP-4.0.3.jar:/Users/lcx/.m2/repository/com/fasterxml/jackson/core/jackson-databind/2.18.2/jackson-databind-2.18.2.jar:/Users/lcx/.m2/repository/com/fasterxml/jackson/core/jackson-core/2.18.2/jackson-core-2.18.2.jar:/Users/lcx/.m2/repository/com/fasterxml/jackson/core/jackson-annotations/2.18.2/jackson-annotations-2.18.2.jar:/Users/lcx/.m2/repository/com/fasterxml/jackson/datatype/jackson-datatype-jsr310/2.18.2/jackson-datatype-jsr310-2.18.2.jar:/Users/lcx/.m2/repository/org/slf4j/slf4j-api/1.7.36/slf4j-api-1.7.36.jar:/Users/lcx/.m2/repository/org/slf4j/slf4j-simple/1.7.36/slf4j-simple-1.7.36.jar",
        "com.jinjin.memory.mcp.McpServerMain"
      ],
      "env": {
        "CHRONO_STORAGE": "postgres",
        "CHRONO_PG_URL": "jdbc:postgresql://localhost:5432/postgres",
        "CHRONO_PG_USER": "postgres",
        "CHRONO_PG_PASSWORD": "postgres",
        "CHRONO_NAMESPACE": "default",
        "JINJIN_SEMANTIC_URL": "off"
      }
    }
  }
}
```
