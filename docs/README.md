# 文档中心

[返回项目首页](../README.md)

## 按任务查找

| 我想做什么 | 从哪里开始 | 完成标志 |
| --- | --- | --- |
| 第一次看演示 | [访客指南](guide.md) | 能从储能柜追踪到告警与工单，并找到一条数据质量问题 |
| 在自己的机器上运行 | [自托管指南](self-hosting.md) | 登录成功，7 项核心依赖均为 `UP` |
| 理解一个请求如何执行 | [系统架构](architecture.md) | 能定位前端、业务服务、AI 服务与数据存储之间的调用 |
| 提交新功能或修复 | [开发指南](development.md) | 从最新 `main` 建立分支，完成模块检查与评审 |
| 更新腾讯云演示环境 | [发布与运维](operations.md) | 登录页和 3 个应用镜像的提交号一致 |
| 复核发布结果 | [发布验收](verification.md) | 对照访问控制、业务路径和数据检查项逐一确认 |
| 了解独立的模型实验 | [DeepSeek Harness 接入评估](harness-evaluation.md) | 区分已完成的合成数据实验与待验证的集成方案 |

## 避免连错环境

| 环境 | 打开方式 | 账号来源 |
| --- | --- | --- |
| 共享演示 | [建立隧道后登录](../README.md#演示环境)，浏览器端口 `18761` | 首页公开的应用访客账号 |
| Docker 自托管 | 默认 `127.0.0.1:8080` | 在独立环境中首次初始化 |
| 前端热更新 | 开发服务器默认 `127.0.0.1:5173` | 与开发用后端共用账号 |

## 需求与实现

[提案](../openspec/changes/local-poc-ontology-platform/proposal.md)、[设计](../openspec/changes/local-poc-ontology-platform/design.md)、[分模块规格](../openspec/changes/local-poc-ontology-platform/specs/)和[任务清单](../openspec/changes/local-poc-ontology-platform/tasks.md)记录了项目设计。部署时请以当前版本的配置文件和运行结果为准。

更新菜单、访问条件、端口、环境变量或发布脚本时，请一并更新对应指南和截图。公开文档只保留脱敏示例和共享访客信息。
