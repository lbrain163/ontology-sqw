# 能源 Ontology 智能平台

[演示环境](#演示环境) · [快速启动](#快速启动) · [访客指南](docs/guide.md) · [系统架构](docs/architecture.md) · [参与开发](docs/development.md) · [全部文档](docs/README.md)

**ontology-sqw** 是一个面向能源运营的业务本体演示项目。它用对象和关系描述点位、设备、项目与客户，让你从一台设备查到关联告警和处置工单，也能对照业务规则检查数据质量。

![能源运营平台总览，展示本体对象、图谱规模、核心服务状态和六类能源设备](docs/assets/overview.png)

## 从一条告警开始

打开 **知识图谱 → 实例图谱**，找到储能柜 `ESS-02`，连续展开设备和告警的邻居，就能看到一条完整的处置路径。

**储能柜 `ESS-02` → 过温告警 `A-2290` → 处置工单 `WO2290`**

[跟着截图操作](docs/guide.md)约需 3 分钟，全程无需模型密钥。想了解这条关系如何定义，可在 **本体模型构建 → 对象关系** 中搜索 `generate_alarm`。

| 模块 | 可以做什么 |
| --- | --- |
| 本体与图谱 | 定义对象、关系和约束，查看概念图谱，在实例图谱中展开邻居、查询路径 |
| 数据质量 | 按规则定位问题，核对点位挂载、电价方案唯一性和工单来源 |
| 文档与知识库 | 解析文档、切分文本、生成向量，并检索带来源的片段 |
| 智能体与工作流 | 编排工具和模型调用，查看运行记录，处理人工审批 |

## 演示环境

腾讯云上的共享实例仅通过**已授权的 SSH 隧道**访问。以下为应用层只读账号。没有隧道权限时，可以直接[在自己的机器上启动](#快速启动)。

| 访问项 | 说明 |
| --- | --- |
| 登录页 | [打开共享 Demo](http://127.0.0.1:18761/login)（需先建立下方转发） |
| 用户名 | `demo` |
| 密码 | `ihxrRe3b1MaX0_jnhJxAew_j` |
| 权限 | 浏览示例数据、展开图谱、查询路径。写入、上传、执行工作流和智能问答受限 |

<details>
<summary>已获授权的成员如何连接</summary>

将 `your-ssh-alias` 换成你已配置并获授权的 SSH 别名，运行后保留终端窗口。

```bash
ssh -N -o ExitOnForwardFailure=yes -L 127.0.0.1:18761:127.0.0.1:18080 your-ssh-alias
```

浏览器访问 [http://127.0.0.1:18761/login](http://127.0.0.1:18761/login)。`127.0.0.1` 指浏览器所在的电脑。若本地端口被占用，将命令和链接中的 `18761` 同时换成空闲端口。退出登录后，按 `Ctrl+C` 断开转发。

</details>

### 腾讯云服务器

| 项目 | 演示环境配置 |
| --- | --- |
| 云服务与地域 | 腾讯云轻量应用服务器 · 北京 · 北京六区 |
| 操作系统 | Ubuntu Server 24.04 LTS · 64 位 |
| 计算与存储 | 4 核 CPU · 16 GB 内存 · 180 GB SSD 系统盘 |
| 网络规格 | 峰值带宽 200 Mbps · 不限流量 |
| 部署方式 | Docker Compose，9 个常驻服务、1 个初始化任务 |
| 服务入口 | 服务器回环地址 `127.0.0.1:18080`，没有公网 Web 入口 |
| 发布方式 | 从 `demo` 分支手动发布审核过的提交，见[发布与运维](docs/operations.md) |

## 快速启动

准备好 Git、Python 3.7+、Docker 和 Docker Compose v2。在**全新的开发环境**中运行以下命令。

```bash
git clone https://github.com/lbrain163/ontology-sqw.git
cd ontology-sqw
python3 docker/init-env.py
docker compose -f docker/docker-compose.yml config --quiet
docker compose -f docker/docker-compose.yml up -d --build
docker compose -f docker/docker-compose.yml ps -a
```

等 9 个常驻服务显示 `healthy`、`minio-init` 正常退出后，在同一个目录执行一次账号初始化。

```bash
python3 docker/init-admin.py
```

按终端提示设置独立密码，打开 [自托管登录页](http://127.0.0.1:8080/login)。共享 Demo 账号仅适用于腾讯云演示环境。文档问答和向量化需要另配模型，详见[自托管指南](docs/self-hosting.md)。

## 开发与协作

| 目录 | 代码与文档 |
| --- | --- |
| [frontend/](frontend/) | Vue 3、TypeScript、Vite、AntV G6、Vue Flow |
| [backend/](backend/) | Java 17、Spring Boot、Flyway |
| [ai-service/](ai-service/) | Python 3.11、FastAPI、LangGraph |
| [docker/](docker/) | Compose、配置模板及首次初始化工具 |
| [openspec/](openspec/changes/local-poc-ontology-platform/) | 需求、设计与验收场景 |
| [docs/](docs/) | 操作指南、开发说明、发布流程和验收记录 |

新功能从最新的 `main` 创建 `feature/*` 分支，`develop` 用于联调，`demo` 用于演示发布。提交前请阅读[开发指南](docs/development.md)。反馈问题时请附上脱敏后的复现步骤、版本与预期结果。

本项目用于概念验证。请只使用脱敏数据，勿提交真实业务文件、环境配置、密钥或数据库备份。
