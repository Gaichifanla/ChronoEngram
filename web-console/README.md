# ChronoEngram Web Console

独立解耦的图形化记忆数据库浏览器，包含：
- **后端**：JDK 21 内置 `HttpServer` + 虚拟线程 + 纯净 `MemoryEngine` REST API
- **前端（`frontend/`）**：React 18 + TypeScript + Vite + **Ant Design 5**（亮色/暗色主题切换、Tree 数据库导航、Descriptions 记录详情、Drawer 侧边写入、SVG 时序指针画布、Recall 实验室、DBeaver 风格命令查询台）

## 构建并启用 Ant Design 5 React 前端

```bash
# 如未安装 Node.js：
brew install node

# 安装依赖并打包到 Java 静态资源目录
cd /Users/lcx/IdeaProjects/jinjin1/web-console/frontend
npm install
npm run build
```

然后启动控制台（会自动加载打包好的 React + Ant Design 前端）：

```bash
cd /Users/lcx/IdeaProjects/jinjin1
./web-console/run-web.sh
# 打开 http://127.0.0.1:8720
```

## 前端热更新开发模式

1. 终端 1 启动 Java API 后端：`./web-console/run-web.sh`（监听 `127.0.0.1:8720`）
2. 终端 2 启动 Vite 开发服务器：`cd web-console/frontend && npm run dev`（监听 `http://localhost:5173`，自动代理 `/api` 到 8720）
