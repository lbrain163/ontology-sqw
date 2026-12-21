# 开发与贡献

[文档中心](README.md) · [系统架构](architecture.md) · [发布流程](operations.md)

## 选择分支

| 分支 | 用途 |
| --- | --- |
| `main` | 稳定基线。新功能都从最新的 `origin/main` 开始 |
| `feature/<name>` | 单个功能或修复。开始开发时再创建 |
| `develop` | 团队联调与回归 |
| `demo` | 演示环境的发布候选。合入后由发布人核对提交并手动发布 |

先按[自托管指南](self-hosting.md)取得代码。确认当前目录下没有需要保留的未提交改动，再创建分支。下例用 `feature/energy-report` 演示。

```bash
git status --short
git fetch origin
git switch --no-track -c feature/energy-report origin/main
```

## 开发环境

先启动一套独立的开发环境，避免调试请求写入共享数据。以下命令在仓库根目录运行。使用容器构建时无需在宿主机安装三套开发工具。

### 前端

使用 Node.js 20 或与项目依赖兼容的更高版本。`npm ci` 按锁文件重新安装依赖。启动 Vite 前，请将 `DEV_HOST` 设为开发机的回环地址，避免将开发代理暴露给其他设备。

```bash
cd frontend
npm ci
npm run build
./node_modules/.bin/vite --host "${DEV_HOST:?请先设置 DEV_HOST}"
```

打开 Vite 在终端中打印的开发页链接。[开发代理](../frontend/vite.config.ts)把 `/api` 转发至后端的 `8081` 端口，把 `/ai` 转发至 AI 服务的 `8000` 端口。如果自托管时改过端口，需同步调整代理目标。画布交互可按[访客指南](guide.md)做回归。

### Java 后端

使用 JDK 17 和 Maven 3.9。在 [backend](../backend/) 下编译、运行已有测试并打包。

```bash
cd backend
mvn -B clean verify
```

接口从 `controller` 进入，业务逻辑在 `service`，外部服务调用在 `client`。数据库变更请在 [db/migration](../backend/src/main/resources/db/migration/) 新增未占用的 Flyway 版本，保留所有已执行的脚本。升级测试需同时覆盖空库和已有数据的环境。

### Python AI 服务

使用 Python 3.11 创建独立虚拟环境。基础用例覆盖 JSON 解析和未配置模型时的错误流。

```bash
cd ai-service
python3.11 -m venv .venv
. .venv/bin/activate
python -m pip install -r requirements.txt pytest
python -m pytest -q
```

模型调用、向量索引和工作流恢复需要另做集成检查。避免将真实密钥写入测试文件或提交终端输出。调试 SSE 时也要检查响应流内的 `error` 事件。

### 联调

在已初始化的开发环境中，按需重建受影响的服务。以下示例同时更新三项应用。

```bash
docker compose -f docker/docker-compose.yml config --quiet
docker compose -f docker/docker-compose.yml up -d --build ai-service backend frontend
docker compose -f docker/docker-compose.yml ps -a
```

前端构建支持传入 `SQW_REVISION`。值为 40 位小写 Git 提交号时，[Vite 构建插件](../frontend/vite.config.ts)会给页面写入 `git-revision` 元数据。本地默认构建可能没有此标记。

## 发起 Pull Request

1. 根据[功能规格](../openspec/changes/local-poc-ontology-platform/specs/)描述改动前后的行为。影响菜单、部署、权限或运行条件时，同步修改文档。
2. 逐个暂存相关文件。检查 `git diff --cached --check`、`git diff --cached --stat` 和 `git diff --cached`，另行查看图片与二进制附件。
3. 提交后执行 `git push -u origin HEAD`。没有仓库写权限时，可从自己的 fork 创建 Pull Request。
4. 在 PR 中写明目标分支、复现步骤、实测结果、未覆盖范围和迁移影响。团队联调使用 `develop`，演示发布前确认目标改动已进入 `demo`。合入任一分支均不会自动重启服务器。

只提交脱敏示例。环境文件、私有历史迁移、登录凭据、访问令牌、真实客户资料、数据库导出和构建产物均应留在仓库之外。发现敏感信息时请通过私下渠道联系维护者，避免在公开 Issue 中粘贴原文。
