# 系统架构

[返回项目首页](../README.md)

浏览器通过 Vue 页面操作业务对象。Java 后端负责权限、业务规则和数据写入，Python 服务负责模型调用、向量检索和工作流执行。**浏览图谱不需要模型服务商的密钥。** 开发者可以先跟踪一次图谱展开请求，再按需接入模型。

## 组件与依赖

下图展示默认 [Docker Compose](../docker/docker-compose.yml) 的主要调用方向。实线表示服务间请求，虚线表示按功能触发的调用。

```mermaid
flowchart LR
    UI["Vue 3 + Nginx"] -->|"/api/"| API["Spring Boot"]
    API --> DB["MySQL · 业务数据"]
    API --> RDF["Fuseki · RDF 图谱"]
    API --> Files["MinIO · 文档原件"]
    API --> Parser["Tika · 文本解析"]
    API -->|"/api/ai/"| AI["FastAPI"]
    AI --> Vectors["PostgreSQL + pgvector"]
    AI -.->|工具回调| API
    AI -.-> Models["对话与向量模型"]
```

共享演示通过独立网关转发前端和业务 API。前端按角色显示菜单，后端独立校验权限。系统管理只对系统管理员开放，具体访问方式见[在线演示](../README.md#在线演示)。

默认启动 9 个常驻服务。图中省略了 Redis，后端目前会对它执行健康探测。`minio-init` 是一次性建桶任务，正常结束后会退出。EMQX、Kafka 和 Keycloak 分别属于 `iot`、`mq`、`auth` 扩展配置，默认关闭。

| 修改目标 | 代码入口 | 主要职责 |
| --- | --- | --- |
| 页面与交互 | [frontend/src](../frontend/src) | Vue 3、TypeScript、Pinia 与 Vite。G6 展示图谱，Vue Flow 编排节点，ECharts 绘制图表 |
| 业务接口 | [com.ontology.platform](../backend/src/main/java/com/ontology/platform) | Java 17、Spring Boot 3。按 `controller`、`service`、`client` 查找路由、业务规则和外部调用 |
| 业务数据结构 | [db/migration](../backend/src/main/resources/db/migration) | Flyway 管理 MySQL 迁移。修改结构时追加版本，保留已执行的脚本 |
| AI 与工作流 | [ai-service/app](../ai-service/app) | Python 3.11、FastAPI。请求结构见 `schemas.py`，模型适配见 `llm.py`，检索见 `vector_store.py` |
| 功能需求与验收 | [OpenSpec](../openspec/changes/local-poc-ontology-platform) | 按模块查阅设计、场景和验收清单 |

## 从请求追踪到数据

### 本体定义与图谱实例

本体定义描述对象类型及其关系，例如两类对象之间允许建立哪些边。实例图保存具体节点及连线。两者在 Fuseki 中使用不同的命名图。

1. `OntologyService` 管理 MySQL 中的本体定义与版本。发布版本时，`GraphService` 将快照写入 Fuseki 的当前模式图和版本图。
2. `DataSourceService` 按字段映射把源数据行写成实例节点。非结构化抽取由 `ExtractionService` 生成候选项，复核通过后再尝试写入节点或关系。
3. [GraphExplorer.vue](../frontend/src/views/GraphExplorer.vue) 分别通过 `GET /api/graph/concept` 和 `GET /api/graph/instances` 加载概念图与实例图。展开节点时，页面向 `POST /api/graph/expand` 发送 `nodeId`，再将邻居节点和边合并到画布。

### 文档索引与知识问答

- **写入** · `POST /api/kb/spaces/{id}/docs` 进入 [KbService](../backend/src/main/java/com/ontology/platform/service/KbService.java)。原件存入 MinIO，Tika 提取文本，后端分段写入 MySQL。AI 服务生成向量并写入 pgvector。若向量化失败，已生成的文本切片仍保留，可在修复配置后重新索引。
- **查询** · `POST /api/qa/ask` 经 `QaService` 转发到 [知识库问答路由](../ai-service/app/routers/chat.py)。AI 服务将问题向量化，检索相关片段，调用对话模型生成带引用的答案。此流程同时需要向量模型和对话模型。
- **流式响应** · [sse.ts](../frontend/src/utils/sse.ts) 通过 Fetch 读取 SSE。排查问题时依次查看 `start`、`tool`、`delta`、`end` 等事件。即使 HTTP 连接成功，流内仍可能返回 `error`。
- **故障定位** · [智能问答故障分析与验收](qa-troubleshooting.md)介绍中文权限范围、HTTP 协议、沙箱限制和模型配置的排查方法。

### 智能体与工作流

`POST /api/agent/chat` 由 `AgentService` 组装模型、技能和工具配置。[智能体运行时](../ai-service/app/agent_runtime.py) 可调用业务工具或已配置的 MCP 服务。

`POST /api/workflow/run` 由 `WorkflowService` 启动运行并记录节点状态。[工作流引擎](../ai-service/app/workflow.py) 使用 LangGraph 执行节点。审批记录保存在 MySQL，恢复执行所需的检查点由 `MemorySaver` 保存在进程内。重启 AI 服务会丢失这些检查点，重启前应先处理待审批流程。

## 接口约定与调试

- 业务页面通过 [http.ts](../frontend/src/utils/http.ts) 发送请求。登录后受保护接口使用 Bearer JWT。[AuthFilter](../backend/src/main/java/com/ontology/platform/common/AuthFilter.java) 校验身份、系统管理权限和只读限制。常规 JSON 响应包含 `code`、`message`、`data`，业务成功时 `code` 为 `0`。
- 对照响应头 `X-Trace-Id` 查找后端和 AI 服务的请求日志。后端 `GET /api/health` 汇总七项依赖检查。AI 服务 `GET /health` 中的 `llm_configured` 与 `embedding_configured` 仅表示配置状态，实际可用性需单独调用验证。
- 自托管配置默认只允许从宿主机访问已映射的端口。[Nginx 配置](../frontend/nginx.conf) 阻止直接访问原生 AI 服务和内部回调路径。对外部署时应限制开发代理、内部接口和数据服务的访问范围。
