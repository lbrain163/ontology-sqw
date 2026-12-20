# 提案：本地 Docker Compose 可运行的能源 Ontology 智能平台 PoC

## Why

当前工作空间仅有高保真静态原型（`energy_ontology_platform_prototype.html`，13 个页面，全部 Mock 数据）与技术栈清单（`能源本体平台技术栈清单_V2.xlsx`，60 个组件 / 12 个自研模块），尚无任何可运行工程。业务与技术团队需要一个**能在本地用 Docker Compose 一键拉起、真实打通「本体建模 → 图谱探索 → 知识库问答 → Agent 编排」核心闭环**的 PoC，用来验证技术栈选型、自研模块边界与原型交互可行性，避免直接进入大规模开发后才发现组件能力不足或架构走不通。

## What Changes

- 新增 Monorepo 工程骨架：`docker/`、`frontend/`、`backend/`、`ai-service/`，保留根目录现有原型与技术栈文件不动
- 新增本地 PoC 版 Docker Compose 编排：core 9 个容器（frontend、backend、ai-service、mysql、redis、pgvector、fuseki、minio、tika），二期组件（EMQX、Kafka、Keycloak 等）通过 profiles 按需启用
- 新增 Java + Python 双层服务：
  - `backend`（Spring Boot 3.3 + MyBatis-Plus）：元数据、本体建模、图谱管理、编排运行时、审计等业务接口
  - `ai-service`（FastAPI + LangGraph + LangChain + LiteLLM）：RAG 检索、知识抽取、Agent 图执行、SSE 流式输出
- 新增前端工程（Vue 3 + TypeScript + Vite + Element Plus + Pinia + Vue Router + AntV G6 + Vue Flow + ECharts）：复刻原型 13 个页面的导航外壳，并逐阶段把核心页面从 Mock 替换为真实接口
- 新增基础设施初始化：MySQL 建库脚本、Fuseki 数据集、pgvector 扩展、MinIO 桶初始化
- 大模型统一经 LiteLLM 对接外部 OpenAI 兼容 API（DeepSeek 等），本地无需 GPU
- 明确 PoC 降级与裁剪：Milvus→pgvector、Kubernetes→Docker Compose、Keycloak→简化 JWT（二期再接）、Langfuse/XXL-JOB/PaddleOCR/vLLM 延后
- 不修改根目录现有原型 HTML 与技术栈 Excel

## Capabilities

### New Capabilities

- `local-runtime-scaffold`: 本地 Docker Compose 运行时与工程骨架——目录结构、环境变量、9 个核心服务编排、健康检查、启动顺序、数据卷持久化、统一健康探测接口
- `portal-shell`: 门户外壳——侧边导航 13 页路由、顶栏、全局搜索占位、登录与 JWT 认证、平台总览真实健康数据
- `ontology-modeling`: 本体建模台（原型 P2）——对象类型、对象关系、约束规则、业务数据类型、术语、枚举、版本管理、AI 辅助建模建议
- `knowledge-graph`: 图谱探索器（原型 P1）——概念层与实例层双视图、Fuseki 读写、拖拽建边与 domain/range 校验、边回溯本体定义、路径查询
- `knowledge-base-qa`: 知识库与智能问答（原型 P4/P5）——多知识库空间、文件上传与 Tika 解析、切片与 pgvector 向量化、召回测试、SSE 流式问答与来源引用
- `agent-orchestration`: AI 工作台与 Agent 编排运行时（原型 P6/P10）——Vue Flow 拖拽画布、图定义存库与版本、试运行、运行实例与节点耗时、工具/MCP/Skills/模型配置、业务智能体
- `data-sync-extraction`: 数据源接入与知识抽取（原型 P8/P3）——数据源管理、字段映射、同步任务、抽取任务与候选池
- `application-quality-audit`: 本体应用、质量中心、运营审计与系统管理（原型 P7/P9/P11/P12）——场景配置与 DSL 编译、本体 API、质量规则与评分、审计日志、角色权限

### Modified Capabilities

（无，当前仓库无既有 spec）

## Impact

- **新增代码**：`docker/`、`frontend/`、`backend/`、`ai-service/` 四个新目录；根目录现有原型 HTML 与技术栈 Excel 保持不变
- **新增依赖**：Docker Compose 运行时依赖（MySQL 8.0、Redis 7.2、pgvector/pg16、Jena Fuseki 5.x、MinIO、Apache Tika、EMQX/Kafka 等可选）、Maven/npm/Python 依赖
- **新增接口**：`/api/health` 健康聚合接口、本体/图谱/知识库/问答/编排等业务 API（前缀 `/api`）、AI 服务 `/health` 与 `/api/ai/*`
- **外部依赖**：外部 OpenAI 兼容 LLM API（通过环境变量配置 `LLM_BASE_URL` / `LLM_API_KEY`）；不可用时问答与编排降级为明确错误提示
- **运行环境**：本地 Docker Desktop（Windows + WSL2）或 Linux 服务器，core 栈建议内存 ≥ 8GB（16GB 舒适）
- **风险点**：Semantica 能力需先做 PoC；自研模块（SV-06 DSL 编译层、SV-08 编排运行时、SV-05 版本迁移）是主要工程量；原型静态页需重写为 Vue 3 工程
