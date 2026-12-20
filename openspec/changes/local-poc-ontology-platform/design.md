# 技术设计：本地 Docker Compose PoC 版能源 Ontology 智能平台

## Context

- 当前仓库只有两份输入资产：
  - `energy_ontology_platform_prototype.html`：高保真静态原型，含 13 个页面（P0~P12），全部 Mock 数据，无外部依赖
  - `能源本体平台技术栈清单_V2.xlsx`：60 个组件 / 12 个自研模块 / 7 层架构（L0~L6）、选型决策、许可风险、跨层约定、部署形态
- 目标：先产出一个**本地 Docker Compose 可一键拉起、真实打通核心闭环**的 PoC 工程，验证技术栈与自研边界
- 已确认约束：
  - 后端采用 **Java Spring Boot + Python FastAPI 双层**
  - 大模型走**外部 OpenAI 兼容 API**（经 LiteLLM 封装），本地不部署 GPU 模型
  - 运行环境优先 Windows 本机 Docker Desktop；如安装受阻则切换到 Linux 服务器
  - 当前机器尚未检测到 Docker CLI，需先完成 Docker Desktop + WSL2 安装验证
- 既有原型 HTML 与技术栈 Excel 保留在根目录，不迁移、不修改

## Goals / Non-Goals

**Goals:**
- 一条命令 `docker compose up -d --build` 拉起 core 栈（9 个容器），全部带健康检查
- 前端复刻原型 13 页导航外壳，核心页面从 Mock 替换为真实接口
- 打通核心闭环：本体建模 → 图谱存储/探索 → 知识库切片/向量检索 → SSE 问答 → 最小 Agent 编排执行
- 所有中间件连通性可通过 `/api/health` 真实探测并展示在 P0 总览页
- 建立清晰的 Java/Python 职责边界与跨层约定（上下文透传、trace_id、SSE、错误码）
- 为后续阶段（数据源接入、抽取流水线、质量中心、审计、Keycloak）预留 profiles 与模块边界

**Non-Goals:**
- 不在 PoC 阶段上 Kubernetes / Harbor / Velero / Milvus 集群 / IoTDB 集群 / OpenSearch / vLLM
- 不做完整多租户计费与生产级高可用；Keycloak、ABAC 图级过滤、Langfuse、XXL-JOB 二期再接
- 不实现 Semantica 全量能力，仅留 PoC 验证入口与 fallback
- 不做移动端适配与 IE 兼容
- 不重构原型视觉风格，按原型布局与主色还原

## Decisions

### D1：Monorepo + Docker Compose profiles

- **方案**：仓库根下新增 `docker/`、`frontend/`、`backend/`、`ai-service/`；`docker/docker-compose.yml` 默认 core 9 服务，EMQX / Kafka / Keycloak 等用 `profiles: ["iot"]`、`["mq"]`、`["auth"]` 隔离
- **理由**：本地单机资源有限，core 栈内存上限合计约 4.7G，8G 内存可跑；二期组件按需开启不污染默认启动
- **备选**：Kubernetes（太重，PoC 不做）；多仓库（本地联调与镜像构建成本高）

### D2：Java + Python 双层职责划分

- **方案**：
  - `backend`（Spring Boot 3.3 + MyBatis-Plus，Java 17）：统一入口 `/api/**`，负责元数据、本体建模、图谱管理、编排运行时（图定义/版本/运行实例/节点耗时）、数据源、质量、审计、系统管理；PoC 阶段把 Spring Cloud Gateway 的路由职责合并进 backend，后续再拆
  - `ai-service`（FastAPI + Uvicorn + Pydantic v2）：负责 LLM 调用（LiteLLM）、RAG 检索与重排、知识抽取、LangGraph 图执行、SSE 流式输出
- **理由**：Java 侧承接团队熟悉的 Spring 生态与元数据事务；Python 侧承接 AI 生态；与 V2 技术栈一致
- **备选**：Python 单体（更快但偏离目标架构）；Java 单体（AI 编排生态弱）

### D3：本地 PoC 存储选型

| 数据 | PoC 选型 | 替代/理由 |
|---|---|---|
| 元数据/版本/运行实例/审计 | MySQL 8.0 | 技术栈保留项，团队熟悉 |
| 本体 TBox/ABox 图 | Jena TDB2 + Fuseki 5.x（单节点） | 保留项；TDB2 单写，PoC 不做副本 |
| 向量 | PostgreSQL 16 + pgvector | 替代 Milvus，少运维一个组件；知识块 < 300 万足够 |
| 对象存储 | MinIO 单机 | 本地简单；对外交付再换 SeaweedFS |
| 文档解析 | Apache Tika | PDF/Word/表格解析；PaddleOCR 二期 |
| 缓存/锁 | Redis 7.2 | 避开 7.4+ 许可变化 |
| 消息/时序 | 二期 profiles（EMQX、Kafka、IoTDB） | PoC 先用同步接口与 MySQL 记录 |

### D4：前端技术栈与图谱/编排画布

- **方案**：Vue 3 + TypeScript + Vite + Element Plus + Pinia + Vue Router + ECharts
  - **P1 概念/实例图谱**：AntV G6 5（力导向、拖拽、框选、路径高亮）
  - **P6 Bot/工作流编排**：Vue Flow 2（节点编辑器，拖拽连线、节点配置）
  - **SPARQL/代码展示**：Monaco Editor（P1 阶段可选，PoC 可先用 `<pre>`）
- **理由**：G6 承担大图探索，Vue Flow 承担编排；两者职责不混用（与选型决策一致）
- **备选**：全部 Vue Flow（大图掉帧，不采用）；Cytoscape（生态不如 G6 贴合）

### D5：LLM 接入

- **方案**：`ai-service` 内通过 `litellm` SDK/代理调用外部 OpenAI 兼容接口；环境变量 `LLM_BASE_URL`、`LLM_API_KEY`、`LLM_MODEL`（默认 `deepseek-chat`）；embedding 模型通过 `EMBEDDING_BASE_URL`/`EMBEDDING_MODEL` 配置，可先用外部 embedding API 或本地 CPU 跑 bge-m3
- **理由**：本地零 GPU 负担，PoC 最快；LiteLLM 保留后续多模型路由与回退能力
- **降级**：未配置 API Key 时，问答/抽取接口返回明确错误码（6xxxx 模型错误），不影响其余页面

### D6：Agent 编排运行时

- **方案**：
  1. 前端 Vue Flow 画布编辑节点与连线，输出图定义 JSON
  2. Java 侧 SV-08 自研运行时：图定义落 MySQL、版本管理、试运行调度、运行实例与节点耗时记录、人工审核待办
  3. Python 侧将图定义转换为 LangGraph `StateGraph` 执行；节点类型先支持：开始、LLM、知识库检索、本体查询（SPARQL）、工具调用、条件分支、人工审核（interrupt）、结束
  4. 执行过程通过 SSE 推送 `start / delta / tool / end / error` 事件，前端统一解析
  5. 运行实例表、节点耗时表写入 MySQL，供 P6 运行实例与节点处理量图表展示
- **理由**：LangGraph 只提供状态机内核，版本化/试运行/指标/审核属于产品能力，必须自研；职责划分与 V2 技术栈 SV-06/SV-08 一致
- **备选**：纯自研状态机（开发量大，不采用）；直接用 Dify/Coze（不符合自研平台定位）

### D7：本体存储与版本

- **方案**：
  - MySQL 存对象类型、关系、规则、业务数据类型、术语、枚举、版本元数据
  - Fuseki 命名图：`schema`（当前发布版 TBox）、`schema_v{ver}`（历史版）、`abox:{tenant}`（实例数据）
  - 建边/建关系时后端做 domain/range 校验；实例边可回溯到 MySQL 中关系定义
  - 版本发布：写新命名图 + 更新 MySQL 版本状态；破坏性变更（删类/改 domain）PoC 先做拦截提示，完整迁移引擎二期
- **理由**：符合跨层约定 C-06 命名图规范；Jena 无原生版本管理，必须自研 SV-05

### D8：认证与上下文透传（PoC 简化版）

- **方案**  PoC 使用内置登录和 JWT。部署时设置管理员凭据，登录页不预填账号或密码。后端校验令牌后向 Python 透传 `X-Tenant-Id`、`X-User-Id`、`X-Data-Scope`。Python 不重复解析令牌（C-01）。Keycloak 通过 `profiles: ["auth"]` 预留。
- **理由**：减少本地容器与配置负担，但保留后续切 Keycloak 的接口边界

### D9：跨层约定（沿用 V2 C-01 ~ C-07）

- 上下文透传：`X-Tenant-Id` / `X-User-Id` / `X-Data-Scope`
- 链路追踪：统一 `trace_id`，HTTP Header 与日志传递
- 流式协议：SSE 事件固定 `start / delta / tool / end / error`
- 错误码：4xxxx 业务、5xxxx 系统、6xxxx 模型与抽取
- 时间格式：`yyyy-MM-dd HH:mm:ss.SSS`；量测带单位
- 命名图：`schema` / `schema_v{ver}` / `abox:{tenant}`
- 幂等写入：按 `subject + predicate` 先删后插或整图替换

### D10：本地运行与健康检查

- compose 中每个有状态服务配置 healthcheck；`backend` 等依赖服务使用 `condition: service_healthy`
- 所有数据落 named volume（mysql-data / redis-data / pg-data / fuseki-data / minio-data），重启不丢
- `backend` 提供 `GET /api/health` 聚合探测 MySQL、Redis、Fuseki、pgvector、MinIO、Tika、ai-service，返回各组件 UP/DOWN
- 前端 Nginx：`/api/` 反代 backend，`/ai/` 反代 ai-service（关闭 buffering 支持 SSE），`/` 走 SPA fallback

### D11：知识抽取与 Semantica 边界

- **方案**：PoC 阶段抽取先用「Tika 解析 + LLM 结构化输出（Pydantic 约束）」产出候选实体/关系，写入候选池等待人工确认；Semantica 单独做能力 PoC，不阻塞主链路；不可用则 fallback 到 rdflib + 自研抽取
- **理由**：遵循技术栈文档「Semantica 必须先做 PoC，勿按已具备排期」

## 目录结构

```
ontology_project/
├─ energy_ontology_platform_prototype.html   # 保留
├─ 能源本体平台技术栈清单_V2.xlsx             # 保留
├─ docker/
│  ├─ docker-compose.yml
│  ├─ .env.example
│  └─ init/mysql/01-init.sql
├─ frontend/      # Vue3 + TS + Vite + Element Plus + G6 + Vue Flow + ECharts
├─ backend/       # Spring Boot 3.3 + MyBatis-Plus
├─ ai-service/    # FastAPI + LangGraph + LangChain + LiteLLM
└─ openspec/      # 变更提案与规格
```

## 数据模型概览（MySQL）

- 本体：`ont_version`、`ont_object_type`、`ont_attribute`、`ont_relation`、`ont_rule`、`ont_dtype`、`ont_term`、`ont_enum`、`ont_enum_item`
- 图谱：`graph_edge_draft`（可选，前端草稿）、`graph_node_meta`
- 知识库：`kb_space`、`kb_doc`、`kb_chunk`（向量存 pgvector，chunk 元数据存 MySQL）
- 问答：`qa_session`、`qa_message`、`qa_feedback`
- 编排：`wf_def`、`wf_version`、`wf_run`、`wf_node_run`、`wf_approval`、`agent_tool`、`agent_mcp`、`agent_skill`、`agent_model`
- 数据接入：`ds_datasource`、`ds_mapping`、`ds_sync_task`、`ds_sync_log`
- 抽取：`ext_task`、`ext_log`、`ext_candidate`
- 质量：`quality_rule`、`quality_issue`
- 系统：`sys_user`、`sys_role`、`sys_menu`、`sys_param`、`audit_log`

## 接口边界概览

- Java `backend`（`/api/**`）：`/health`、`/auth/login`、`/ontology/*`、`/graph/*`、`/kb/*`、`/qa/*`、`/workflow/*`、`/agent/*`、`/datasource/*`、`/extract/*`、`/quality/*`、`/apps/*`、`/audit/*`、`/system/*`
- Python `ai-service`（`:8000`）：`/health`、`/api/ai/chat`（SSE）、`/api/ai/embed`、`/api/ai/extract`、`/api/ai/workflow/run`（SSE）
- Java 调用 Python 统一携带 `trace_id` 与透传头；Python 不直连前端（除 Nginx `/ai/` 转发）

## 分阶段实施

1. **阶段 0（骨架）**：compose 核心栈 + 三服务骨架 + P0 总览健康探测 + 13 页导航壳
2. **阶段 1（本体与图谱）**：P2 本体建模 + P1 图谱探索 + Fuseki 读写 + domain/range 校验
3. **阶段 2（知识库与问答）**：P4 知识库（上传/Tika/切片/pgvector/召回测试）+ P5 SSE 问答溯源
4. **阶段 3（接入与抽取）**：P8 数据源/字段映射/同步 + P3 抽取任务与候选池
5. **阶段 4（编排与智能体）**：P6 Vue Flow 画布 + SV-08 运行时 + P10 业务智能体 + P7 应用/API
6. **阶段 5（质量与治理）**：P9 质量中心 + P11 审计 + P12 系统管理完善 + 可选 Keycloak profile

## Risks / Trade-offs

- [Semantica 能力不确定] → 先做独立 PoC，不阻塞主链路；fallback 为 rdflib + LLM 结构化抽取
- [Fuseki TDB2 单写] → PoC 接受；写操作经后端串行化/队列；二期做只读副本与快照
- [Embedding 模型 CPU 慢] → 优先用外部 embedding API；本地 bge-m3 仅小批量验证
- [外部 LLM 网络不可达/Key 缺失] → 明确错误提示与错误码，非 AI 页面不受影响
- [Docker Desktop 安装受阻] → 方案同时兼容 Linux；compose 文件不依赖 Windows 特性
- [自研模块工作量被低估] → SV-06 DSL 编译层与 SV-08 运行时在任务中单列，明确分阶段验收
- [13 页静态原型重写工作量大] → 阶段 0 先做导航壳 + P0 真数据，其余按阶段逐页替换

## Migration Plan

- 全新工程，无存量数据迁移
- 部署：`cd docker && cp .env.example .env && docker compose up -d --build`
- 验证：`docker compose ps` 全 healthy；访问 `http://localhost:8080`；`curl http://localhost:8080/api/health`
- 回滚/重置：`docker compose down`（保留数据）；`docker compose down -v`（清空数据卷重建）

## Open Questions

- embedding 用外部 API 还是本地 bge-m3 容器（需确认是否接受额外约 2GB 镜像与 CPU 推理耗时）
- 是否需要在阶段 0 就加入登录页与 JWT，还是 P12 阶段再补
- 外部 LLM 供应商与模型名（默认按 DeepSeek OpenAI 兼容接口占位）
- Docker Desktop 安装验证结果（若失败，确认 Linux 目标机规格与访问方式）
