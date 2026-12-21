# 能源 Ontology 智能平台

一台储能柜发生过温告警，触发了哪张工单？这个 Demo 用业务本体把设备、告警和工单连成可查询的知识图谱。登录后可以沿着关系查找处置记录，也可以查看对象定义和数据质量问题。

## 在线演示

直接在浏览器打开下方登录页，使用只读账号体验。首次访问可参考[图文演示](docs/guide.md)。

| 登录项 | 内容 |
| --- | --- |
| 访问地址 | [http://82.157.60.170:18080/login](http://82.157.60.170:18080/login) |
| 用户名 | `demo` |
| 密码 | `ihxrRe3b1MaX0_jnhJxAew_j` |

演示账号仅供浏览示例数据。可以查看总览、展开图谱、查询路径、查看本体模型和质量问题。上传、修改、执行工作流及管理操作均未开放。

> 该入口使用 HTTP，连接未加密。请只使用上表中的公开演示账号，勿输入个人密码或提交真实业务数据。

## 从设备告警追踪到处置工单

用约三分钟体验一次图谱查询。

1. 登录后选择 **知识基座 → 知识图谱 → 实例图谱**，在对象类型中选择 **储能柜**。
2. 选中 `ESS-02`，点击 **展开邻居**，找到过温告警 `A-2290`。再展开这条告警，查看处置工单 `WO2290`。
3. 将储能柜和工单分别设为路径起点、终点，点击 **查询最短路径**，核对「产生告警」和「驱动工单」两条关系。

![实例图谱中从储能柜 ESS-02 经告警 A-2290 到工单 WO2290 的路径](docs/assets/graph-path.png)

还可以在 **本体模型构建 → 对象关系** 中搜索 `generate_alarm`，查看设备与告警之间的关系定义。更多示例见[图文访客指南](docs/guide.md)。

## 腾讯云服务器

| 项目 | 演示环境 |
| --- | --- |
| 云服务与地域 | 腾讯云轻量应用服务器，北京六区 |
| 操作系统 | Ubuntu Server 24.04.4 LTS，64 位 |
| 计算与存储 | 4 核 CPU、16 GB 内存、180 GB SSD 系统盘 |
| 公网网络 | IPv4 `82.157.60.170`，峰值带宽 200 Mbps，不限流量 |
| 演示入口 | HTTP，TCP `18080`。访问链接与账号见[在线演示](#在线演示) |
| 运行方式 | Docker Compose。9 个应用及依赖容器和 1 个只读入口容器随主机启动。MinIO 初始化任务完成后退出 |
| 访问范围 | 只读入口转发页面和访客查询。后台管理、数据库、对象存储和模型服务均不提供公网直连 |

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
