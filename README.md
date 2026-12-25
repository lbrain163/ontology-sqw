# 能源 Ontology 智能平台

一台储能柜发生过温告警，触发了哪张工单？这个 Demo 用业务本体把设备、告警和工单连成可查询的知识图谱。登录后可以沿着关系查找处置记录，也可以查看对象定义和数据质量问题。

## 在线演示

在下方登录页输入演示账号。第一次使用可按[图文演示](docs/guide.md)查询一条工单。

| 登录项 | 内容 |
| --- | --- |
| 访问地址 | [https://82.157.60.170:18080/login](https://82.157.60.170:18080/login) |
| 用户名 | `demo` |
| 密码 | `ihxrRe3b1MaX0_jnhJxAew_j` |

**这是公开、可写的共享演示环境。** `demo` 可以使用全部 12 个业务模块，包含建模、图谱、知识抽取、知识库、智能问答、AI 工作台、本体应用、数据源、质量中心、智能体、运营与审计和总览。系统管理员另有「系统管理」，用于维护用户、角色和系统参数。管理员凭据不在仓库中提供。

- 请只使用虚构数据。其他访客也能查看、修改或删除演示内容。请勿上传真实业务文件、个人信息或密钥。
- 启用[受控对话](docker/qa-relay/README.md)后，业务智能体、本体应用、智能问答、工作台交互式工作流和设备告警研判共用 DeepSeek-Flash。硅基流动会处理已复核的公开文档和检索问题，MiniMax 会处理问题、近期会话历史、命中片段及相应的角色提示、工作流上下文或告警证据摘要。可试问「ESS-02 的告警对应哪张工单？」并核对演示图谱和引用。
- 两种角色都可以编辑业务配置、校验工作流并运行内置示例。公网实例隔离外部连接，不执行本机命令或读取服务器文件，不调用自定义数据库、HTTP、MCP 和自定义外部模型。仅系统管理员可在「AI 辅助建模」中使用服务器预先授权的 NVIDIA Auto Ontology 目录。确认范围后，已配置的模型会处理所选表和字段的结构信息，不接收样本值或业务记录。建模建议需审核后加入草稿，发布后对共享环境可见。需要其他真实联调时请使用[独立环境](docs/self-hosting.md)。
- 登录页使用自签名 HTTPS 证书，浏览器首次打开可能提示不受信任。请先对照[公开证书](docs/demo.crt)核验 SHA-256 指纹。指纹不一致时请停止访问。

```text
36:13:39:66:4B:56:8A:B6:0B:64:91:34:C1:60:15:F9:54:D3:E7:85:92:EE:2B:7E:7F:A3:68:00:E2:CD:2A:4D
```

## 从设备告警追踪到处置工单

用约三分钟体验一次图谱查询。

1. 登录后选择 **知识基座 → 知识图谱 → 实例图谱**，在对象类型中选择 **储能柜**。
2. 选中 `ESS-02`，点击 **展开邻居**，找到过温告警 `A-2290`。再展开这条告警，查看处置工单 `WO2290`。
3. 将储能柜和工单分别设为路径起点、终点，点击 **查询最短路径**，核对「产生告警」和「驱动工单」两条关系。

![实例图谱中从储能柜 ESS-02 经告警 A-2290 到工单 WO2290 的路径](docs/assets/graph-path.png)

还可以在 **本体模型构建 → 对象关系** 中搜索 `generate_alarm`，查看设备与告警之间的关系定义。更多示例见[图文演示指南](docs/guide.md)。

## 腾讯云服务器

| 项目 | 演示环境 |
| --- | --- |
| 云服务与地域 | 腾讯云轻量应用服务器，北京六区 |
| 操作系统 | Ubuntu Server 24.04.4 LTS，64 位 |
| 计算与存储 | 4 核 CPU、16 GB 内存、180 GB SSD 系统盘 |
| 公网网络 | IPv4 `82.157.60.170`，峰值带宽 200 Mbps，不限流量 |
| 演示入口 | HTTPS，TCP `18080`。访问链接与账号见[在线演示](#在线演示) |
| 运行方式 | Docker Compose。9 个应用及依赖容器和 1 个 HTTPS 网关容器随主机启动。MinIO 初始化任务完成后退出 |
| 访问范围 | 网关转发页面和经过鉴权的 API。数据库、对象存储和模型服务均不提供公网直连 |

### DeepSeek Harness（DSH）

同一台腾讯云服务器上部署了 **DeepSeek Harness `0.3.0-rc.4`**，两个配置独立运行。

**Web 服务**部署在 `/opt/deepseek-harness/deploy`。它未接入共享 Demo，演示账号不能登录 DSH。获授权的成员可通过 [DSH Web](https://82.157.60.170:3080/) 登录。首次访问请先按下方指南核对自签名证书指纹，再输入独立的网关账号和密码。原 SSH 隧道仍可使用。登录后打开 **插件 → 插件市场**，可在 [dshmarket 社区目录](docs/dsh-plugins/market/README.md)中搜索插件、查看已安装项和检查冲突。

**本体建模与图谱**在 Web 侧栏的 **dsh-onto** 和 **本体图谱** 中打开。后者使用合成示例。独立 Java 本体服务只允许经 SSH 隧道访问。参见[本体插件与 Java 访问说明](docs/dsh-plugins/ontology/README.md)。

**能源本体查询**使用独立的 [`energy-ontology` 配置](docs/dsh-plugins/energy-ontology/README.md)，仅供服务器管理员按次运行。六步流程已通过离线验收，正式目录待导入本体，尚未连接真实模型和数据库。Web 登录不授予此配置的使用权限。

[Web 部署与访问](docs/dsh.md) · [DSH 安装清单](docs/dsh-plugins/README.md) · [本体查询验收记录](docs/dsh-plugins/energy-ontology/verification.txt) · [接入评估](docs/harness-evaluation.md)

## 开发与部署

| 目标 | 说明 |
| --- | --- |
| 理解架构 | [系统架构](docs/architecture.md)介绍 Vue 前端、Spring Boot 后端、Python AI 服务和存储组件 |
| 自行部署 | 参照[自托管指南](docs/self-hosting.md)初始化环境和独立账号 |
| 参与开发 | 从最新的 `main` 创建 `feature/*` 分支，使用 `develop` 联调。详见[开发指南](docs/development.md) |
| 更新演示环境 | 服务器从 `demo` 拉取审核过的提交，手动构建发布。推送代码不会自动上线。参见[发布与运维](docs/operations.md)和[验收清单](docs/verification.md) |

### 快速启动

在全新的开发环境中准备 Git、Python 3.7+、Docker 和 Docker Compose v2。

```bash
git clone https://github.com/lbrain163/ontology-sqw.git
cd ontology-sqw
python3 docker/init-env.py
docker compose -f docker/docker-compose.yml config --quiet
docker compose -f docker/docker-compose.yml up -d --build
docker compose -f docker/docker-compose.yml ps -a
```

等待 9 个常驻服务显示 `healthy` 且 `minio-init` 正常退出，再执行一次 `python3 docker/init-admin.py`，按提示设置独立账号。上方演示账号仅适用于共享环境。

[文档中心](docs/README.md)收录各模块的操作指南、需求设计和验收记录。提交代码或反馈问题时，请移除真实业务文件、凭据和数据库备份。
