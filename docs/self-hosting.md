# 自托管指南

[项目首页](../README.md) · [系统架构](architecture.md) · [演示指南](guide.md)

体验共享实例请直接查看[在线演示](../README.md#在线演示)。以下步骤使用 Docker Compose 启动独立的演示环境，默认入口仅在宿主机可用。已有数据卷的部署请直接阅读[升级与数据保护](#升级与数据保护)。

## 首次启动

准备 Git、Python 3.7 或更高版本、Docker 和 Compose v2。Java、Node.js 和 AI 服务的 Python 依赖均在镜像中构建。首次构建需要能拉取镜像、下载软件包。以下示例使用 Bash 或 Zsh。

### 1. 获取代码并生成配置

```bash
git clone https://github.com/lbrain163/ontology-sqw.git
cd ontology-sqw
python3 docker/init-env.py
docker compose -f docker/docker-compose.yml config --quiet
```

后续命令均在仓库根目录执行。[生成脚本](../docker/init-env.py)读取[配置模板](../docker/.env.example)，为数据库、对象存储、JWT 和扩展服务生成独立的随机凭据。它以 `0600` 权限创建 `docker/.env`，已有文件会保留。请在仓库外安全备份该文件。验证配置时保留 `--quiet`，避免把展开后的密钥写进日志。

### 2. 构建并检查服务

```bash
docker compose -f docker/docker-compose.yml up -d --build
docker compose -f docker/docker-compose.yml ps -a
```

等待 9 个常驻服务显示 `healthy`。`minio-init` 创建存储桶后会退出，预期为 `Exited (0)`。以下命令从 Compose 读取端口映射，在宿主机检查三个服务的响应。

```bash
frontend=$(docker compose -f docker/docker-compose.yml port frontend 80)
backend=$(docker compose -f docker/docker-compose.yml port backend 8081)
ai=$(docker compose -f docker/docker-compose.yml port ai-service 8000)
curl -fsS -o /dev/null -w '%{http_code}\n' "http://$frontend/login"
curl -fsS "http://$backend/api/health" | python3 -m json.tool
curl -fsS "http://$ai/health" | python3 -m json.tool
printf '登录页  http://%s/login\n' "$frontend"
```

- 登录页应返回 `200`。
- 后端应返回 `code = 0`、`data.status = UP`，且 `data.components` 中的 7 项依赖都为 `UP`。如出现 `DEGRADED`，查看组件明细。
- AI 服务应返回 `status = UP` 和 `pgvector.status = UP`。模型配置标志为 `false` 时仍可浏览本体和图谱。

### 3. 初始化自托管账号

确认后端完成数据库迁移后，在交互终端运行一次。

```bash
python3 docker/init-admin.py
```

按提示输入两次专用于此环境的密码，至少 12 个字符，首尾不能有空白。脚本只更新尚未初始化的账号。打开上一步打印的登录页，使用终端提示的账号和刚设置的密码登录。如需与共享环境保持相同的权限分工，可在「系统管理 → 用户管理」新建独立账号，选择「演示操作员」角色。该角色能修改业务数据，不能进入系统管理。V6 迁移仅创建角色，不会为已有账号升权。

如需开放访客体验，可在「系统管理 → 用户管理」为只读访客设置独立密码，并将账号状态由「停用」改为「正常」。

共享演示站的凭据仅适用于该站点。公开版的示例账号初始值无法直接登录，`example.invalid` 地址也仅作占位。

## 服务与端口

[Compose 文件](../docker/docker-compose.yml)默认只允许从宿主机访问映射端口。下表列出独立部署的默认值。远程部署时请限制访问范围，仅为前端设置受保护的入口。

| 服务 | 宿主机端口 | 容器端口 | 用途 |
| --- | --- | --- | --- |
| `frontend` | `8080` | `80` | Web 界面与反向代理 |
| `backend` | `8081` | `8081` | 业务 API、Flyway 迁移 |
| `ai-service` | `8000` | `8000` | 模型调用、向量检索与工作流 |
| `mysql` | `3306` | `3306` | 业务数据 |
| `redis` | `6379` | `6379` | 缓存 |
| `pgvector` | `5432` | `5432` | PostgreSQL 向量存储 |
| `fuseki` | `3030` | `3030` | RDF 图谱 |
| `minio` | `9000`、`9001` | 同左 | 对象存储 API、控制台 |
| `tika` | `9998` | `9998` | 文档解析 |

可选扩展默认关闭。Compose 的 `iot`、`mq`、`auth` 配置分别启用 EMQX（1883、18083）、Kafka（9092）、Keycloak（8090）。

> [!WARNING]
> 默认配置面向隔离的演示环境。Redis 未启用密码认证，[存储桶初始化脚本](../docker/init/minio/init.sh)会尝试允许匿名下载文档，[前端代理](../frontend/nginx.conf)阻止从浏览器直连原生 AI 接口。仅使用脱敏样例。对外共享前需检查入口鉴权、模型调用权限、文件访问策略和密码存储方式。

## 配置变更

在部署目录编辑 `docker/.env`。容器之间按服务名和容器端口通信，调整宿主机端口时无需改动内部地址。

| 配置项 | 用法 |
| --- | --- |
| `FRONTEND_PORT`、`BACKEND_PORT`、`AI_SERVICE_PORT` | 修改宿主机端口后，重新应用配置并再次运行第 2 步的端口查询与健康检查命令 |
| `LLM_BASE_URL`、`LLM_API_KEY`、`LLM_MODEL` | 填写兼容 OpenAI 接口的服务地址、密钥和模型名 |
| `LLM_TEMPERATURE`、`LLM_MAX_TOKENS` | 默认值分别为 `0.3` 和 `2048` |
| `EMBEDDING_BASE_URL`、`EMBEDDING_API_KEY`、`EMBEDDING_MODEL` | 地址和密钥留空时分别复用对话服务对应值。若供应商不同，显式设置两项，避免把密钥发到错误的服务 |
| `EMBEDDING_DIM` | [初始表结构](../docker/init/pgvector/01-init.sql)使用 `vector(1536)`。更换维度时需同步迁移向量列和索引，并重新向量化 |
| `REDIS_PASSWORD` | 该变量用于后端连接。启用认证时还需同步配置 Redis 服务及健康检查 |

修改端口或模型配置后，重新应用 Compose 配置。单独执行 `restart` 会继续使用旧的环境变量。

```bash
docker compose -f docker/docker-compose.yml config --quiet
docker compose -f docker/docker-compose.yml up -d
docker compose -f docker/docker-compose.yml ps -a
```

模型配置标志仅说明已提供参数。可用一段无敏感信息的短文本分别验证对话和向量化能力。调用外部模型可能产生费用。

## 日常维护

| 操作 | 在仓库根目录执行 |
| --- | --- |
| 查看最近日志 | `docker compose -f docker/docker-compose.yml logs --tail=100 backend ai-service` |
| 仅重启后端进程 | `docker compose -f docker/docker-compose.yml restart backend` |
| 停止整套环境 | `docker compose -f docker/docker-compose.yml stop` |
| 恢复已停止的容器 | `docker compose -f docker/docker-compose.yml start` |

## 升级与数据保护

1. 记录当前提交号，保留原来的 `docker/.env`、Compose 项目名和卷映射。备份业务数据库、对象存储、图谱、向量库及需要保留的 Redis 数据，确认可恢复。避免执行会删除数据卷的 `down -v`。
2. 检查目标版本的[数据库迁移](../backend/src/main/resources/db/migration/)。曾使用早期非公开 V2 种子脚本的数据库，需先在私有构建环境保留对应历史文件，确保已应用迁移的校验值一致。请勿把旧种子文件提交到公开仓库、修改历史校验值或清库重建。新变更追加新版本。
3. 切换到经过审核的版本，在同一部署目录重新构建应用。已有环境跳过首次配置和账号初始化。单改 `docker/.env` 不会修改数据库中已创建用户的密码。

```bash
git rev-parse HEAD
docker compose -f docker/docker-compose.yml config --quiet
docker compose -f docker/docker-compose.yml up -d --build frontend backend ai-service
docker compose -f docker/docker-compose.yml ps -a
```

复查登录页、7 个依赖和业务数据。若新版本已执行数据库迁移，回退应用镜像前先确认旧代码能读取新结构。

## 常见故障

| 现象 | 建议检查 |
| --- | --- |
| 提示缺少必填变量 | 检查 `docker/.env` 是否齐全。即使关闭了扩展服务，Compose 解析配置时也要展开相关变量 |
| 端口或容器名冲突 | 检查 `docker ps -a`。默认项目名为 `ontology-poc`，且容器名称固定。在同一主机运行多套实例还需隔离容器名、项目名和数据卷 |
| 初始化脚本提示未修改密码 | 确认当前目录和数据库属于目标环境，检查后端迁移日志。已初始化的账号通过用户管理流程重置 |
| 经过前端访问健康检查返回 401 | 从宿主机直接请求后端端口的 `/api/health`。经前端代理的请求会进入鉴权流程 |
| 容器健康但模型请求失败 | 检查模型名、服务地址、可用额度、向量维度及供应商是否支持对应接口。分享排错日志前移除密钥、令牌与业务内容 |
