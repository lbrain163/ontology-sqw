## ADDED Requirements

### Requirement: 一键启动核心运行栈
系统 SHALL 提供 `docker/docker-compose.yml`，通过 `docker compose up -d --build` 启动 core 栈的 9 个服务：frontend、backend、ai-service、mysql、redis、pgvector、fuseki、minio、tika。

#### Scenario: 首次启动成功
- **WHEN** 用户在 `docker/` 目录执行 `docker compose up -d --build`
- **THEN** 9 个 core 容器全部启动，`docker compose ps` 显示 healthy 或 running

#### Scenario: 二次启动复用数据卷
- **WHEN** 用户在首次启动后执行 `docker compose down` 再执行 `docker compose up -d`
- **THEN** 无需重新构建镜像即可启动，已有数据卷中的 MySQL 数据保持存在

### Requirement: 健康检查与依赖启动顺序
compose 中每个中间件 SHALL 配置 healthcheck；backend 与 ai-service SHALL 通过 `depends_on` 的 `condition: service_healthy` 等待依赖中间件就绪后再启动。

#### Scenario: 中间件未就绪时不提前启动
- **WHEN** mysql 尚未通过 healthcheck
- **THEN** backend 容器保持等待状态，不进入启动完成状态

#### Scenario: 依赖就绪后服务启动
- **WHEN** mysql、redis、fuseki 均变为 healthy
- **THEN** backend 开始启动并可对外提供接口

### Requirement: 聚合健康探测接口
backend SHALL 提供 `GET /api/health`，真实探测并返回 mysql、redis、fuseki、pgvector、minio、tika、ai-service 的连通状态。

#### Scenario: 全部组件连通
- **WHEN** 所有中间件与 ai-service 正常运行，调用 `GET /api/health`
- **THEN** 返回 HTTP 200，`status` 为 `UP`，各组件状态均为 `UP`

#### Scenario: 单个组件不可达
- **WHEN** 某个中间件（如 fuseki）停止，调用 `GET /api/health`
- **THEN** 接口仍返回 HTTP 200，该组件状态为 `DOWN`，其余组件状态不受影响

### Requirement: 环境配置外置
系统 SHALL 提供 `docker/.env.example`，所有密码、数据库名、LLM 地址与密钥通过环境变量注入，compose 文件不得硬编码敏感凭据。

#### Scenario: 修改环境变量生效
- **WHEN** 用户修改 `.env` 中的 `MYSQL_PASSWORD` 并重新执行 `docker compose up -d`
- **THEN** backend 与 mysql 使用新的密码建立连接

#### Scenario: 二期组件默认不启动
- **WHEN** 用户执行 `docker compose up -d` 且未指定 profile
- **THEN** emqx、kafka、keycloak 等带 profiles 的服务不启动

### Requirement: 数据持久化与重置
系统 SHALL 为 mysql、redis、pgvector、fuseki、minio 配置 named volume；`docker compose down -v` SHALL 清空全部数据卷。

#### Scenario: 容器重启数据保留
- **WHEN** 执行 `docker compose restart` 后访问数据库
- **THEN** 重启前写入的数据仍然存在

#### Scenario: 清空数据卷重置环境
- **WHEN** 执行 `docker compose down -v` 后重新 `docker compose up -d`
- **THEN** 所有中间件以初始空库状态启动

### Requirement: 工程骨架与构建忽略
仓库 SHALL 包含 `docker/`、`frontend/`、`backend/`、`ai-service/` 目录及各自 `.dockerignore`，构建上下文不得包含 `node_modules`、`target`、`.venv` 等产物目录。

#### Scenario: 构建上下文干净
- **WHEN** 执行 `docker compose build`
- **THEN** 前端与后端镜像构建上下文不包含本地依赖目录
