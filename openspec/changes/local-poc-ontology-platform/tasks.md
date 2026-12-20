# 任务清单：本地 Docker Compose PoC 版能源 Ontology 智能平台

## 1. 环境准备与仓库骨架

- [ ] 1.1 安装并验证 Docker Desktop + WSL2（若安装失败，确认 Linux 目标机 Docker/Compose 可用）
- [ ] 1.2 创建 `docker/`、`frontend/`、`backend/`、`ai-service/` 目录与根 `README.md`
- [ ] 1.3 配置各服务 `.dockerignore`（排除 `node_modules`、`target`、`.venv`、`__pycache__`）
- [ ] 1.4 配置国内依赖镜像源（Maven settings、npm registry、pip index）

## 2. Docker Compose 运行时与基础设施

- [ ] 2.1 编写 `docker/.env.example` 与本地 `.env`（数据库、Fuseki、MinIO、LLM、embedding 配置）
- [ ] 2.2 编写 `docker/init/mysql/01-init.sql`（建库、初始探针表）
- [ ] 2.3 编写 `docker/docker-compose.yml` core 9 服务（frontend/backend/ai-service/mysql/redis/pgvector/fuseki/minio/tika）、healthcheck、named volumes、网络与内存限制
- [ ] 2.4 编写 Fuseki 数据集初始化与 MinIO 初始桶初始化脚本
- [ ] 2.5 编写二期 profiles 配置占位（`iot`→EMQX、`mq`→Kafka、`auth`→Keycloak）
- [ ] 2.6 执行 `docker compose up -d --build`，验证 9 个 core 容器全部 healthy/running
- [ ] 2.7 验证 `docker compose restart` 数据保留与 `docker compose down -v` 重置

## 3. Java 后端骨架与健康聚合

- [ ] 3.1 初始化 Spring Boot 3.3 + Java 17 + MyBatis-Plus + Actuator 工程与 Dockerfile
- [ ] 3.2 编写 `application.yml`，支持通过环境变量注入 MySQL/Redis/Fuseki/AI 服务地址
- [ ] 3.3 实现 `GET /api/health` 聚合探测 mysql、redis、fuseki、pgvector、minio、tika、ai-service
- [ ] 3.4 实现统一错误码结构（4xxxx 业务 / 5xxxx 系统 / 6xxxx 模型）与全局异常处理
- [ ] 3.5 实现 JWT 登录接口 `POST /api/auth/login`、认证过滤器与 `X-Tenant-Id`/`X-User-Id`/`X-Data-Scope` 透传
- [ ] 3.6 实现 `trace_id` 过滤器与日志格式 `yyyy-MM-dd HH:mm:ss.SSS`
- [ ] 3.7 配置数据库初始化/校验（Flyway 或 init SQL）并验证连接
- [ ] 3.8 配置 springdoc-openapi 基础文档（可选 P2）

## 4. Python AI 服务骨架与模型接入

- [ ] 4.1 初始化 FastAPI + Uvicorn + Pydantic v2 工程与 Dockerfile
- [ ] 4.2 实现 `GET /health` 与配置加载（`LLM_BASE_URL`、`LLM_API_KEY`、`LLM_MODEL`、`EMBEDDING_*`）
- [ ] 4.3 封装 LiteLLM 客户端（chat、embedding），未配置时返回 6xxxx 错误
- [ ] 4.4 实现统一 SSE 事件工具（`start/delta/tool/end/error`）并接入 sse-starlette
- [ ] 4.5 实现 `POST /api/ai/chat` 最小问答接口（直连 LLM，验证流式输出）
- [ ] 4.6 实现 `POST /api/ai/embed` 向量化接口
- [ ] 4.7 编写单元测试：配置缺失返回 6xxxx、SSE 事件序列正确

## 5. 前端骨架与门户外壳

- [ ] 5.1 初始化 Vue 3 + TypeScript + Vite + Element Plus + Pinia + Vue Router 工程、Dockerfile 与 `nginx.conf`
- [ ] 5.2 复刻侧边栏分组导航、13 个页面路由占位、顶栏与面包屑
- [ ] 5.3 实现 `http` 请求封装、Token 注入、401 跳转与 SSE 解析器
- [ ] 5.4 实现登录页与路由守卫，账号和密码初始为空，页面提示联系管理员开通账号
- [ ] 5.5 实现 P0 平台总览页调用 `/api/health` 展示真实组件状态
- [ ] 5.6 实现全局搜索占位交互（空值不发请求、回车给反馈）
- [ ] 5.7 构建前端镜像并验证 Nginx `/api`、`/ai` 代理与 SPA fallback

## 6. 本体建模台（P2）

- [ ] 6.1 设计并创建本体相关 MySQL 表（版本/对象类型/属性/关系/规则/数据类型/术语/枚举）
- [ ] 6.2 实现对象类型 CRUD 接口与前端页面
- [ ] 6.3 实现对象关系 CRUD 与起点/终点类型存在性校验
- [ ] 6.4 实现约束规则 CRUD 与启用/停用
- [ ] 6.5 实现业务数据类型、术语、枚举 CRUD 与属性引用计数
- [ ] 6.6 实现版本管理（草稿/发布/回滚）并写入 Fuseki 命名图 `schema_v{ver}` 与 `schema`
- [ ] 6.7 实现 AI 辅助建模接口（调用 ai-service）与前端建议确认流程
- [ ] 6.8 完成 P2 页面全部页签前后端联调

## 7. 图谱探索器（P1）

- [ ] 7.1 封装 Fuseki SPARQL 客户端（查询、更新、命名图隔离）
- [ ] 7.2 实现概念层数据接口（读取 `schema` 图节点与边）
- [ ] 7.3 实现实例层接口（`abox:{tenant}` 查询、一度展开、节点属性详情）
- [ ] 7.4 前端接入 AntV G6 渲染概念/实例双视图、类型筛选、拖拽与缩放
- [ ] 7.5 实现拖拽建边接口与 domain/range 校验、幂等写入
- [ ] 7.6 实现边回溯本体定义接口与详情面板
- [ ] 7.7 实现路径查询接口与画布高亮

## 8. 知识库与智能问答（P4/P5）

- [ ] 8.1 创建知识库/问答相关 MySQL 表与 pgvector 向量表
- [ ] 8.2 实现 MinIO 文件上传与 Tika 文档解析封装
- [ ] 8.3 实现文档切片、embedding 向量化入库与重新索引
- [ ] 8.4 实现知识库空间与文档管理接口及 P4 前端页面
- [ ] 8.5 实现召回测试接口（TopK、阈值）与前端展示
- [ ] 8.6 实现问答 SSE 接口（检索 + LLM + 来源引用）与 P5 流式渲染
- [ ] 8.7 实现问答反馈与会话历史
- [ ] 8.8 端到端验证：上传文档 → 索引 → 召回测试 → 流式问答

## 9. 数据源接入与知识抽取（P8/P3）

- [ ] 9.1 创建数据源、字段映射、同步任务、抽取任务、候选池表
- [ ] 9.2 实现数据源 CRUD 与连接测试
- [ ] 9.3 实现字段映射配置接口与前端页面
- [ ] 9.4 实现同步任务执行（幂等写入）与执行日志
- [ ] 9.5 实现抽取任务执行（结构化 SQL / 非结构化 Tika + LLM 结构化输出）与日志
- [ ] 9.6 实现候选池审核接口与 P3 前端页面
- [ ] 9.7 完成 P8 数据源页面联调

## 10. Agent 编排运行时与业务智能体（P6/P10）

- [ ] 10.1 创建编排相关 MySQL 表（图定义/版本/运行实例/节点运行/审核/工具/MCP/Skills/模型）
- [ ] 10.2 实现图定义保存、校验、版本发布接口
- [ ] 10.3 前端接入 Vue Flow 画布、节点组件库、节点配置面板、连线与保存
- [ ] 10.4 实现 ai-service LangGraph 执行器与节点类型（开始/LLM/知识库检索/本体查询/工具/分支/审核/结束）
- [ ] 10.5 实现试运行 SSE 接口与运行实例、节点耗时落库
- [ ] 10.6 实现人工审核节点挂起、通过恢复与驳回终止
- [ ] 10.7 实现工具、MCP、Skills、模型 CRUD 与前端页面
- [ ] 10.8 实现 P6 运行实例表与各节点处理量/耗时图表
- [ ] 10.9 实现 P10 业务智能体卡片与对话入口
- [ ] 10.10 端到端验证一个工作流试运行（含失败与审核场景）

## 11. 本体应用、质量中心、审计与系统管理（P7/P9/P11/P12）

- [ ] 11.1 创建质量规则、质量问题、审计日志、系统用户/角色/参数表
- [ ] 11.2 实现应用中心卡片与对话抽屉（P7）
- [ ] 11.3 实现场景配置与 DSL 编译（API 定义、SPARQL、Agent 图定义预览）
- [ ] 11.4 实现本体 API 列表与 SPARQL/API/Agent 代码示例
- [ ] 11.5 实现质量规则执行、评分与问题状态流转（P9）
- [ ] 11.6 实现审计日志记录、trace_id 关联与查询（P11）
- [ ] 11.7 实现用户、角色、权限与参数配置（P12）
- [ ] 11.8 将 13 个页面占位全部替换为可交互页面并完成联调

## 12. 端到端验收与文档

- [ ] 12.1 执行全栈一键启动验收（core 9 容器 healthy）
- [ ] 12.2 执行核心闭环端到端验收：建模 → 图谱 → 知识库 → 问答 → 编排
- [ ] 12.3 编写根 `README.md`（启动、停止、重置、环境变量、常见问题）
- [ ] 12.4 整理二期清单（EMQX、Kafka、Keycloak、Langfuse、PaddleOCR、vLLM、Semantica PoC）
- [ ] 12.5 记录已知限制与降级说明
