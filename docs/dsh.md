# 腾讯云 DeepSeek Harness（DSH）部署与访问

[项目首页](../README.md) · [文档中心](README.md) · [插件清单与配置](dsh-plugins/README.md) · [接入评估](harness-evaluation.md)

**2026-12-23 实机核对**　腾讯云北京的[演示服务器](../README.md#腾讯云服务器)上使用 DeepSeek Harness `0.3.0-rc.4`。先按用途选择配置。

| 用途 | 配置与主机目录 | 入口和边界 |
| --- | --- | --- |
| 浏览器协作、模型对话、处理文档 | `web` · `/opt/deepseek-harness/deploy` | HTTPS 网关或 SSH 隧道，使用共享的 `/workspace`。下文的账号、模型、端口和维护命令均适用于 Web |
| Web 本体建模与图谱 | [MonSp 和 zbb233](dsh-plugins/ontology/README.md) · Web 共享配置 | 侧栏打开 **dsh-onto** 与 **本体图谱** |
| Java 研究工作区 | [独立 Java 服务](dsh-plugins/ontology/README.md#java-access) · `/opt/deepseek-harness/java-ontology` | 通过 SSH 隧道访问，独立登录，不发布端口 |
| 本体查询流程与审计 | [`energy-ontology`](dsh-plugins/energy-ontology/README.md) · `/opt/deepseek-harness/energy-ontology` | 服务器上执行 `./energy check`。独立的 Headless 容器按次启动，无网络和 Web 入口。已通过模拟数据验收，尚未连接真实数据源与模型 |

DSH Web 与能源 Ontology Demo 各自使用独立的 Docker Compose 项目。Demo 的业务请求不经过 DSH，DSH 也没有挂载 Demo 的源码和数据库。启动本仓库的 Compose 或发布 `demo` 分支不会安装或更新 DSH。

## 如何打开 Web 工作区

**仅限已获授权的成员。** DSH 可以执行终端命令、修改共享文件和使用模型额度。公开演示账号无法登录，公网演示入口也不转发 DSH。每个网关账号都能操作同一个 DSH 实例，工作区与会话没有按账号隔离。只向可信操作者授权。

### 方式一 · 用浏览器直接登录

1. 向管理员申请独立的 DSH 网关账号。电脑或手机打开 [https://82.157.60.170:3080/](https://82.157.60.170:3080/)，无需 SSH。
2. 网关使用[独立自签名证书](dsh.crt)，与 Demo 证书不同。若浏览器提示证书不受信任，先查看证书详情，对照下方 SHA-256 指纹。无法核验或指纹不符时，请停止并联系管理员。
3. 在浏览器身份验证窗口输入网关账号和密码。成功后自动进入 DSH，无需在 URL 中填令牌。选择或打开 `/workspace`，即可新建会话。
4. 建议使用隐私窗口，用完关闭所有隐私窗口。浏览器可能缓存 HTTP Basic 凭据，单独退出 DSH 或关闭一个标签页不一定清除网关登录状态。

```text
A7:38:84:D5:5A:C3:CE:A7:58:90:51:6C:BD:9F:A8:38:B0:84:C2:6B:A4:CD:9E:05:7F:D6:C0:66:88:F0:7C:82
```

云防火墙允许所有 IPv4 来源访问 TCP `3080`。独立的 Nginx 网关对页面、静态文件、API 和 WebSocket 校验账号，并拒绝跨站请求。网关在内网完成 DSH 令牌交换，浏览器取得安全会话 Cookie。仅有 Cookie 无法通过网关。模型转发端口 `8081` 不对公网开放。

### 方式二 · 使用 SSH 隧道

此通道独立授权。请向管理员申请 SSH 公钥授权、端口转发和运行服务器端 `access` 脚本的权限。只提交自己的公钥，私钥留在本机。

#### 1. 在自己的电脑上配置 SSH

已配置 `tencent-demo` 的成员可直接跳到第 2 步。其他成员在本机 `~/.ssh/config` 中添加以下配置，将 `YOUR_SSH_USER` 换成管理员确认的登录名，并在 `IdentityFile` 后填写自己的私钥路径。

```sshconfig
Host tencent-demo
    HostName 82.157.60.170
    Port 22222
    User YOUR_SSH_USER
    IdentityFile ~/.ssh/id_ed25519_tencent
    IdentitiesOnly yes
```

首次执行 `ssh tencent-demo` 时，通过可信渠道向管理员核对主机指纹。确认登录成功后执行 `exit` 回到本机终端。

#### 2. 在本机建立隧道并取得登录链接

```bash
ssh -t -o ExitOnForwardFailure=yes -o ServerAliveInterval=25 \
  -L 127.0.0.1:3080:172.29.83.10:3080 tencent-demo \
  '/opt/deepseek-harness/deploy/access --hold'
```

保持终端开启，在**同一台电脑**的浏览器中打开终端打印的完整链接。链接以 `http://127.0.0.1:3080/` 开头，包含本次服务启动的登录令牌。首次只输入裸地址会收到 `401`。请勿转发链接、截图或把终端输出贴到 Issue。

#### 3. 打开工作区并验证

1. 选择已有的 `workspace`，或点「编辑路径」，输入 `/workspace`，回车后点「打开」。
2. 在工作区终端运行 `pwd`，应显示 `/workspace`。新建会话，检查默认模型是否为 `DeepSeek-Flash`。如需验证模型响应，可发送一条简短测试消息，会使用订阅额度。
3. 用完后在建立隧道的终端按 `Ctrl+C`。断开隧道不会停止云端容器。下次访问重新执行第 2 步。

## Web 已安装的插件

**本体工具**　登录后从侧栏打开 **dsh-onto** 管理建模包，或打开 **本体图谱** 浏览合成数据。入口收起时查看 **更多**。独立 Java 服务没有公网端口，访问方式、版本和限制见[本体插件与独立 Java 服务](dsh-plugins/ontology/README.md)。

打开 **插件 → 插件市场**，可使用 [dshmarket 1.88.8](dsh-plugins/market/README.md) 浏览和搜索离线目录、查看已安装的插件及其兼容性。Web 保留内网隔离，不支持直接从公网下载插件。

刷新页面后，新建标准会话即可使用 [插件清单中的示例](dsh-plugins/README.md)。Web 已安装 JSON 规范化、CSV 转换和 Markdown 表格复制，另启用了随 DSH 提供的时间线和统计视图。使用 `/office` 可加载内置 Office 技能，服务端已配好 Python 文档库和中文字体。

## Web 服务版本与部署位置

| 项目 | 腾讯云实例配置 |
| --- | --- |
| 主机 | Ubuntu Server 24.04.4 LTS，x86-64 |
| Compose 项目 | `deepseek-harness`，配置文件为 `/opt/deepseek-harness/deploy/compose.yaml` |
| Web 服务 `harness` | npm 包 `@deepseek-ai/dsh@0.3.0-rc.4`，Node.js `v24.24.0`，使用 `web` 配置，镜像为 `sqw-dsh:0.3.0-rc.4-r4` |
| 容器内安装位置 | `/opt/harness/node_modules/@deepseek-ai/dsh`，命令入口为 `/opt/harness/node_modules/.bin/dsh` |
| 内部网络 | Web 监听 `172.29.83.10:3080`，模型转发服务 `router` 使用 `python:3.11-slim`，监听 `172.29.83.11:8081`。均未向宿主机发布端口 |
| HTTPS 入口 | `deploy/web-edge/` 下的独立 Compose 项目 `dsh-edge` 将宿主机 TCP `3080` 映射至网关 `8443` |
| 自启动 | Docker 和 containerd 随主机启动，网关、Web 和模型转发容器均使用 `always` |

DSH 在服务器上的目录均位于 `/opt/deepseek-harness/` 下。

| 宿主机相对路径 | 用途 |
| --- | --- |
| `deploy/` | Compose 配置、`access`、转发程序 `gateway.py`、检查脚本和运维手册 `README.md` |
| `deploy/build/` | 构建基础镜像 `r1` 的 Dockerfile、包清单和依赖锁文件 |
| `deploy/extensions/20261222-r2/` | 原有 [Web 插件与 Office 依赖](dsh-plugins/README.md)的离线构建文件和测试 |
| `deploy/extensions/20261222-r3/` | [市场安装包、目录与策略](dsh-plugins/market/README.md)、校验值与历史脚本 |
| `deploy/extensions/20261223-r4/` | [本体插件与验收](dsh-plugins/ontology/README.md)、当前 Web 回退入口 |
| `java-ontology/` | 独立 DSH-Java 宿主、本体应用和专用 MySQL。与 Web 分开运维 |
| `workspace/` | 挂载到容器 `/workspace`，供 DSH 读写。获授权的 `dsh-work` 组成员可直接编辑 |
| `shared/` | `dsh-share` 组的文件交换区，未挂入容器。这里的文件不会自动出现在 Web 工作区 |
| `deploy/state/` | 挂载到容器 `/home/node/.dsh`，持久化会话、凭据和偏好。Web 配置在 `profiles/web/cordis.patch.yml` |
| `deploy/secrets/`、`backups/` | 管理员保管的密钥和备份，禁止提交到 Git |

## Web 模型与数据范围

浏览器经 HTTPS 网关或 SSH 隧道连接 DSH，DSH 通过内部 `router` 调用 MiniMax 中国站。默认模型为 `DeepSeek-Flash`，可在会话中点击模型名切换。按默认顺序请求时，若在开始转发回答前遇到限流、超时或服务端临时故障，转发器会依次尝试 `MiniMax-M4` 和 `MiniMax-M3.1-Flash`。三款模型共用订阅额度。另在 Web 配置中看到了 `llm-deepseek` 的模型条目，仅核实配置存在，未验证其凭据和可用性。

工作区内的文件可能被其他授权成员修改。消息、选中的文件和工具输出可能发送给模型提供方。请使用脱敏测试数据，勿放入私钥、真实业务资料或生产配置。

## Web 运维检查与故障排查

以下命令由有 Docker 权限的运维人员在**服务器**上执行。脚本随服务器部署，不在本仓库中。

```bash
cd /opt/deepseek-harness/deploy
docker compose ps
docker compose exec -T harness dsh --version
docker compose exec -T harness node --version
./extensions/20261223-r4/check-market
./access --check
./check-routing
docker compose -f web-edge/compose.yaml ps
systemctl is-active dsh-edge-refresh.timer
```

实测 `harness` 和 `router` 均为 `healthy`。Web 容器内的 DSH 版本为 `0.3.0-rc.4`，Node.js 版本为 `v24.24.0`。登录检查按顺序返回匿名访问 `401`、令牌换取 Cookie `303`、带 Cookie 访问 `200`。`./check-routing` 的 7 项模拟测试均通过，不调用外部模型。

| 现象 | 处理方法 |
| --- | --- |
| HTTPS 入口返回 `401` | 匿名访问应返回 `401`。确认使用独立网关账号，清除旧凭据或用全新隐私窗口重试。若刚重启 Web，等待约一分钟让网关更新登录配置 |
| SSH 提示 `Permission denied (publickey)` | 核对登录名、私钥路径和公钥授权。能登录但无法执行 `access` 时，请管理员检查脚本访问权限 |
| 本机提示 `Address already in use` | 检查本机 3080 端口是否已有隧道。关闭自己之前的转发后重试，当前 Web 配置要求使用 `127.0.0.1:3080` |
| SSH 隧道网页返回 `401`，或重启后旧链接失效 | 重新建立隧道，使用当前完整链接。单独在服务器上运行 `./access` 只会打印链接，不会建立本机隧道 |
| 可以打开网页但模型无响应 | 运行 `docker compose logs --tail 30 router`。连续 `429` 时检查额度，模型端 `401/403` 时检查授权。需要实测三款模型时运行 `./check-models`，会使用订阅额度 |

恢复已停止的服务时，在部署目录执行 `docker compose up -d --wait --wait-timeout 75`。若需重启 Web，先确认没有运行中的任务，再执行 `docker compose restart harness`，SSH 用户随后重新获取登录链接。HTTPS 网关由 `dsh-edge-refresh.timer` 自动刷新，也可在部署目录执行 `./web-edge/refresh`。撤销网关账号后需重启网关断开已有 WebSocket，SSH 权限单独撤销。Web 启动日志含令牌，排障时不要公开原始日志或完整的 Compose 展开配置。
