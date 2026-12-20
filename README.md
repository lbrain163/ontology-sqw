# ontology-sqw

能源业务本体演示项目。前端提供本体建模、图谱浏览和工作流编排，后端管理业务规则与权限，AI 服务对接外部模型。仓库只包含脱敏示例与构建所需文件。请勿提交真实数据、环境配置、模型密钥、服务器地址或数据库快照。

## 目录

| 目录 | 内容 |
|---|---|
| `frontend/` | Vue 3、TypeScript、Vite、Nginx 与 npm 锁文件 |
| `backend/` | Java 17、Spring Boot、Maven 与 Flyway 数据库迁移 |
| `ai-service/` | Python 3.11、FastAPI，模型调用与工作流 |
| `docker/` | Docker Compose、初始化脚本与配置模板 |
| `openspec/` | 功能设计和验收清单 |

## 在新的开发环境启动

需要 Python 3、Docker 和 Docker Compose v2。在仓库根目录执行以下命令。配置脚本对每套环境单独生成随机凭据，已有的 `docker/.env` 不会被覆盖。

```bash
python3 docker/init-env.py
docker compose -f docker/docker-compose.yml config --quiet
docker compose -f docker/docker-compose.yml up -d --build
docker compose -f docker/docker-compose.yml ps -a
```

等待后端完成数据库迁移，然后在交互终端运行一次 `python3 docker/init-admin.py`。该脚本只给尚未初始化的 `admin` 设置密码。首次密码至少 12 个字符，其他账号由管理员按需设置。浏览器打开 [本机演示入口](http://127.0.0.1:8080)，如另设 `FRONTEND_PORT`，请使用对应端口。

模型与向量服务的入口、模型名和密钥在 `docker/.env` 中单独填写。未提供模型配置时，问答、向量化等功能可能不可用。默认端口仅绑定回环地址。该项目用于演示，真实业务上线前需另行评估身份认证、密码存储、上传文件访问和数据权限。演示数据中的 `example.invalid` 地址仅占位。

## 分支与发布

| 分支 | 用途 |
|---|---|
| `main` | 已确认的基线。后续 feature 分支从最新 main 创建 |
| `develop` | 组内联调 |
| `demo` | 服务器按审核过的完整提交号拉取、构建和发布 |

开始新功能时再执行下面的命令，并替换功能名。

```bash
git fetch origin
git switch -c feature/your-change origin/main
```

提交前检查 `git diff --cached`，避免把密钥、日志或包含真实信息的附件提交到公开分支。开发完成后按团队评审流程合入目标分支。推送代码不会自动触发服务器重启。

## 验证已发布版本

构建前端镜像时传入构建参数 `SQW_REVISION`，值为已核准的 40 位 Git 提交号。构建时会向 HTML 写入 `<meta name="git-revision">`。发布后可查看页面源代码，与 `git rev-parse HEAD` 比对。没有传入提交号时不生成这个标记。

## 数据库兼容性

公开版 V2 使用不可登录的账号占位值与脱敏的样例端点。曾经运行过原始种子脚本的环境，构建时需保留对应历史版本的迁移文件以匹配已登记的校验值。请勿在这类环境执行首次初始化步骤、覆盖历史校验值或清库重建。后续结构变更请追加新的 Flyway 版本。
