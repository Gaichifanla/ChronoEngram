# ChronoEngram Web Console

独立解耦的图形化记忆数据库浏览器与检索调试台，包含：

- **后端**：JDK 21 内置 `HttpServer` + 虚拟线程 + 纯净 `MemoryEngine` REST API
- **前端（`frontend/`）**：React 18 + TypeScript + Vite + **Ant Design 5**
  - 亮色/暗色主题切换、Namespace 切换、Tree 数据库导航、Descriptions 记录详情、Drawer 侧边写入
  - SVG 双时间轴演化画布（`OBSERVATION -> CONFIRMATION / CORRECTION / UPDATE`）
  - **Recall 实验室**：支持 `AUTO / FAST / DEEP` 扩散深度切换、`CO_OCCUR / TEMPORAL / CORRECTION` 突触视角多选、多实体线索（`entities`）、标签与事件类型过滤，以及激活路径展示
  - DBeaver 风格命令查询台

## 构建前端并启动控制台

先在仓库根目录安装核心模块，再打包 React 前端到 Java 静态资源目录：

```bash
mvn install -DskipTests
mvn -f web-console/pom.xml compile

cd web-console/frontend
npm install
npm run build
```

回到仓库根目录启动控制台（自动托管打包好的前端页面）：

```bash
./web-console/run-web.sh
# 浏览器打开 http://127.0.0.1:8720
```

如需连接 `docker compose up -d` 启动的 PostgreSQL 16，传入对应环境变量即可：

```bash
CHRONO_STORAGE=postgres \
CHRONO_PG_URL=jdbc:postgresql://localhost:5432/chrono_engram \
CHRONO_PG_USER=chrono \
CHRONO_PG_PASSWORD=chrono_dev \
JINJIN_SEMANTIC_URL=off \
  ./web-console/run-web.sh
```

## 前端热更新开发模式

1. 终端 1 启动 Java API 后端：`./web-console/run-web.sh`（监听 `127.0.0.1:8720`）
2. 终端 2 启动 Vite 开发服务器：`cd web-console/frontend && npm run dev`（监听 `http://localhost:5173`，自动代理 `/api` 到 `8720`）
