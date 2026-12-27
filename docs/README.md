# 文档中心

[返回项目首页](../README.md)

## 按任务查找

| 我想做什么 | 从哪里开始 | 完成标志 |
| --- | --- | --- |
| 第一次看演示 | [在线演示](../README.md#在线演示)与[演示指南](guide.md) | 能从储能柜追踪到告警与工单，并找到一条数据质量问题 |
| 部署独立实例 | [自托管指南](self-hosting.md) | 登录成功，7 项核心依赖均为 `UP` |
| 理解一个请求如何执行 | [系统架构](architecture.md) | 能定位前端、业务服务、AI 服务与数据存储之间的调用 |
| 提交新功能或修复 | [开发指南](development.md) | 从最新 `main` 建立分支，完成模块检查与评审 |
| 更新腾讯云演示环境 | [发布与运维](operations.md) | 登录页和 3 个应用镜像的提交号一致 |
| 复核发布结果 | [发布验收](verification.md) | 对照访问控制、业务路径和数据检查项逐一确认 |
| 访问腾讯云上的 DSH | [DeepSeek Harness 部署与访问](dsh.md) | 使用独立 HTTPS 账号或 SSH 隧道打开 `/workspace`，并核对服务版本 |
| 使用和维护 DSH Web 插件 | [插件清单与配置](dsh-plugins/README.md) | 按示例处理台账，核对服务端版本、配置和回退条件 |
| 试用 DSH 本体工具 | [本体插件与独立 Java 服务](dsh-plugins/ontology/README.md) | Web 建模、只读图谱、SSH 隧道与验收命令 |
| 浏览 DSH 插件市场 | [dshmarket 入口与验收](dsh-plugins/market/README.md) | 搜索离线社区目录，检查已安装项、兼容性与下载限制 |
| 核对本体查询环境 | [独立配置 energy-ontology](dsh-plugins/energy-ontology/README.md) | 查看 12 项能力对照、实际加载版本、Hook 验证、六步 DAG、只读文件格式和 MCP 接入条件 |
| 了解独立的模型实验 | [DeepSeek Harness 接入评估](harness-evaluation.md) | 区分已完成的合成数据实验与待验证的集成方案 |

共享演示按账号角色区分业务操作与系统管理。独立部署和开发调试使用各自环境中初始化的账号。

## 需求与实现

[提案](../openspec/changes/local-poc-ontology-platform/proposal.md)、[设计](../openspec/changes/local-poc-ontology-platform/design.md)、[分模块规格](../openspec/changes/local-poc-ontology-platform/specs/)和[任务清单](../openspec/changes/local-poc-ontology-platform/tasks.md)记录了项目设计。部署时请以当前版本的配置文件和运行结果为准。

共享演示的登录入口和权限说明统一维护在项目首页。公开演示凭据见首页，管理凭据单独保管。更新菜单、部署配置或发布脚本时，请同步修改相应指南，并对截图和示例数据脱敏。

- [能源管家 OpenAPI](energy-openapi.md)
