# 腾讯云演示环境运维

[文档中心](README.md) · [腾讯云服务器](../README.md#腾讯云服务器) · [在线演示](../README.md#在线演示) · [验收清单](verification.md) · [独立服务 DSH](dsh.md)

本文供已经获得运维授权的发布人使用。`ops/` 工具预置在演示服务器上，随环境单独维护。自行部署请使用[自托管指南](self-hosting.md)，不要把仓库的默认 Compose 配置直接套用到共享实例。

使用已获得 Docker 权限的运维账号登录。先运行 `id -nG` 和 `docker ps` 确认当前会话可以直接访问 Docker。刚加入 `docker` 组时，请重新登录 SSH 后再检查。下文的脚本和 Docker 命令均以当前登录用户执行。

## 环境布局

项目位于 `/opt/ontology-sqw`。`git/` 是只读拉取代码的工作副本，`staging/` 存放按提交导出的候选文件，`source/` 对应应用源码，`deploy/` 存放运行配置和工具。`releases/` 保存应用版本，`backups/` 保存数据备份。不要将这些目录整体推送到 GitHub。

| 服务 | 容器内 TCP 端口 | 访问范围 |
| --- | --- | --- |
| `gateway` | 8090 | HTTPS 网关，公网使用[首页所列端口](../README.md#在线演示) |
| `frontend` | 18080 | Nginx 提供静态页面并转发 API，请勿将原始登录接口直接暴露给公网 |
| `backend`、`ai-service` | 8081、8000 | Compose 网络内的业务与模型接口 |
| `mysql`、`redis`、`pgvector` | 3306、6379、5432 | 业务数据库、缓存、向量数据库 |
| `fuseki`、`tika` | 3030、9998 | RDF 图谱和文档解析 |
| `minio` | 9000、9001 | 对象存储与控制台，仅限内部网络 |

主项目的 9 个常驻容器应为 `healthy`，一次性任务 `minio-init` 正常退出。网关在 `deploy/access-edge` 下独立运行。应用版本更新无需重建网关。若修改 [Nginx 入口配置](../docker/edge/nginx.conf)，需单独校验并重载网关。证书更新后同步更新公开证书和 README 指纹，私钥仅保留在部署端。

在部署目录单独检查入口。切换版本后，还需从服务器以外的网络验证登录和图谱查询。

```bash
cd /opt/ontology-sqw/deploy
docker compose -f access-edge/compose.yaml ps
```

## 发布一个已审核的版本

### 1. 确认候选提交

在 [main 分支](https://github.com/lbrain163/ontology-sqw/tree/main) 检查代码、数据迁移、配置变更和测试结果。记录审核过的完整 40 位小写提交号。在演示服务器的 Bash 中执行下列命令。暂存步骤只预览差异。

```bash
cd /opt/ontology-sqw/deploy
./ops/check
read -r -p '输入已审核的完整提交号 ' sha
./ops/stage-commit main "$sha" .
```

脚本从 GitHub 读取 `main` 最新提交，核对 SHA 并比较 `frontend/`、`backend/`、`ai-service/`、`docker/`。分支已前进时，先复核新提交。仅修改 README 或文档时，无需构建或重启服务。

### 2. 构建与切换

确认预览结果，在同一个终端执行。切换期间可能出现短暂中断，先确认没有待恢复的工作流或进行中的演示。

```bash
./ops/publish-main "$sha"
```

- **拉取与备份** · 工作副本只允许快进更新。脚本保存当前版本，导出 MySQL 和 PostgreSQL 数据。
- **编译与预检** · 服务器执行 Vite 构建、Maven 打包和 AI 镜像构建。检查镜像版本、前端页面标记及非特权用户能否加载 AI 模块。打包阶段跳过 Maven 测试，合并前需单独验证。
- **上线** · 更新 `ai-service`、`backend`、`frontend`，保留原有数据服务。脚本检查健康状态和提交号，成功后写入 `releases.tsv`。切换期间若发生可捕获的错误，脚本会尝试还原原应用镜像、配置与源码。仍需人工复核数据库和实际运行版本。

> [!IMPORTANT]
> 共享实例有既存的 Flyway 历史。服务器仅在临时构建目录中使用已校验的历史 V2 迁移文件。公开仓库保留脱敏版 V2。新变更应追加迁移，禁止修改已登记的历史版本或清空演示库。服务器构建产物和数据库备份不公开分发。

### 3. 核对运行版本

先在服务器核对前端文件和三个应用镜像的版本。

```bash
cd /opt/ontology-sqw/deploy
./ops/check
docker compose exec -T frontend grep git-revision /usr/share/nginx/html/index.html
for service in frontend backend ai-service
do
  cid=$(docker compose ps -q "$service")
  printf '%s ' "$service"
  docker inspect --format '{{index .Config.Labels "org.opencontainers.image.revision"}}' "$cid"
done
```

四处提交号应与本次发布目标一致。再从浏览器打开[在线演示](../README.md#在线演示)的登录页，查看页面源代码中的 `git-revision`，确认浏览器拿到的版本一致。按[验收清单](verification.md)检查两种角色的权限和图谱。页面显示的版本只代表运行中的应用，后续纯文档提交可能使分支领先于应用。

### 4. 从外网确认登录页

在服务器以外的网络，进入本次发布的代码仓库根目录。对照公网入口核验本次发布的提交号。

```bash
python3 docker/check-public.py --revision "$(git rev-parse HEAD)"
```

该检查读取项目首页中的演示地址，验证登录页、入口脚本和未登录请求的权限限制。文档分支领先于运行版本时，请将参数改为已发布的完整提交号。最后按[验收清单](verification.md)在实际使用的浏览器中登录，核对图谱查询。

如果服务端检查正常，外网直连超时且浏览器返回 502，请先检查轻量服务器防火墙是否允许访客来源访问演示端口，再对比浏览器所用代理的结果。无需开放后端、数据库或模型端口。

### 5. 核对账号权限

在受信任的服务器终端运行 `python3 /opt/ontology-sqw/source/docker/check-roles.py`，按提示分别输入演示和管理密码。脚本按角色验证业务查询、工作流校验和系统接口，不修改工作流或用户。登录会生成审计记录。

共享部署使用 `SQW_ALLOWED_LOGINS` 限定可登录账号，并在后端和 AI 服务同时开启 `SQW_PUBLIC_SANDBOX=true`。业务服务使用隔离网络。保留公开账号时应保持隔离，禁止向此环境放入生产数据或真实服务密钥。更改角色后应使旧会话失效，重新登录核验。

公开智能问答可选用[隔离的模型中继](../docker/qa-relay/README.md)。供应商密钥只挂载到专用容器。切换版本时须单独备份主部署的覆盖文件，并核对已批准文档、索引、模型配置及实际回答。通用模型探测结果不能代替问答实测。

## 日常操作

下列命令从 `/opt/ontology-sqw/deploy` 运行。操作前确认服务范围，操作后运行 `./ops/check`。

| 操作 | 命令 |
| --- | --- |
| 查看全部容器 | `docker compose ps -a` |
| 查看近期后端日志 | `docker compose logs --tail=100 backend` |
| 单独重启 AI 进程 | `docker compose restart --no-deps ai-service` |
| 检查 Nginx 并重载 | `docker compose exec -T frontend nginx -t && docker compose exec -T frontend nginx -s reload` |
| 手动保存应用快照 | `./ops/save-release` |
| 手动导出两个数据库 | `./ops/backup-db` |

### 修改运行配置

先私下备份部署目录中的 `.env`，用受控编辑器修改。以下模型配置只适用于非公开的独立部署。对话使用 `LLM_BASE_URL`、`LLM_MODEL`、`LLM_API_KEY`，向量服务使用 `EMBEDDING_BASE_URL`、`EMBEDDING_MODEL`、`EMBEDDING_API_KEY`。服务进程健康不代表推理成功，改动后用脱敏样本分别验证。

```bash
docker compose config -q
docker compose --dry-run up -d --no-deps ai-service backend
```

核对预览后，用新环境变量重新创建受影响的容器。

```bash
docker compose up -d --no-deps --wait --wait-timeout 180 ai-service backend
./ops/check
```

- 仅重启进程不会重新加载容器环境变量。修改已初始化数据库的凭据时需协调数据库和调用方同步更新。
- 主机端口与容器配额由服务器配置生成工具管理。变更时同时核对反向代理、健康检查、首页入口和验收脚本。
- 服务日志、完整配置展开结果和容器环境可能包含敏感信息。排障时只分享必要的脱敏片段。

## 备份与回退

数据库备份完成后确认 `COMPLETE`、校验清单和两份导出文件。两库按顺序导出，要求跨库一致时应暂停写入。MinIO、Fuseki、Redis 及私有部署配置需要单独备份。

1. **构建失败** · 若现有应用健康，先查构建日志和提交内容，无需切换运行版本。
2. **应用回归** · 保留当前现场，选择已知可用的发布归档，按下方命令预检。确认版本与当前配置、数据库结构兼容后再切换。
3. **迁移或数据异常** · 暂停写入，在隔离环境验证恢复方案。仅回退镜像无法恢复数据。

```bash
cd /opt/ontology-sqw/deploy
read -r -p '输入已核对的旧版归档号 ' release
./ops/rollback-images "$release"
```

预检只验证归档和镜像。决定回退时，在同一终端执行 `./ops/rollback-images "$release" --apply`，然后重新验收并记录实际版本。该命令只切换三个应用镜像，源码、运行配置、数据库和发布记录需另行核对。
