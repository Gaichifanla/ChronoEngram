# ChronoEngram Web Console

独立解耦的图形化记忆控制台模块，基于 JDK 21 内置 `HttpServer` + 虚拟线程 + 零前端构建依赖的单页 UI。

## 功能
- **状态总览**：实时查看活跃记忆数、已软删数、含向量数、分层图节点/边数、语义侧车在线状态与当前 PG `namespace`。
- **ContextPack 召回实验室**：滑动调节 `Top-K` 与 `maxTokens` 预算，实时查看 Token 消耗进度条、低证据拒答、`CORRECTION` 置顶与旧记录 `superseded` 警示。
- **写入与最近记忆流**：支持自然语言 + 可选 `topic / eventType / entities` 写入，以及一键软删除（遗忘）。
- **主题演进时间轴**：可视化查看同一主题的双时间（发生时间 vs 得知时间）认知演变链路。

## 启动

```bash
./web-console/run-web.sh
# 然后在浏览器打开 http://127.0.0.1:8720
```

如需切换查看某个测试命名空间（例如 `eval-session-2`）：

```bash
CHRONO_NAMESPACE=eval-session-2 ./web-console/run-web.sh
```
