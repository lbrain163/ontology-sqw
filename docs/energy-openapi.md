# 能源管家 OpenAPI

业务智能体的「对外接入」中可以查看能源管家是否启用，以及为其他系统单独签发或吊销密钥。

## 服务端设置

为默认租户的能源管家生成一份至少 32 字符的随机服务密钥。通过部署环境中的 `ENERGY_OPEN_API_KEY` 注入平台后端，通过只读私有配置中的 `ontology.open-api-key` 注入能源管家后端。禁止放入前端构建参数、源码、日志和 URL。轮换时同步更新两端并重建服务，移除平台变量可停用。独立签发的单智能体密钥不受影响。

服务请求使用 `Authorization: Bearer <API Key>` 或 `X-API-Key`。除目录外，服务密钥还须携带 `X-Energy-Client`，由可信后端根据浏览器随机凭据生成的 64 位小写十六进制摘要。持有服务密钥的后端负责最终用户身份验证和隔离，不应采信浏览器传入的身份头。当前服务密钥只用于默认租户运行中的智能体、其门户会话与知识资料，不能触发独立工作流或应用。编排型智能体还需有已发布的绑定快照。

## 资源

普通响应以 `code=0` 表示成功，数据放在 `data`。请求路径均以 `/open/v1` 开头。

| 请求 | 功能 |
| --- | --- |
| GET /agents | 按可选 q、category 筛选，返回 id、名称、模型、业务分类、描述和调用计数等。单智能体密钥只可查看本目标 |
| POST /agents/{id}/chat | JSON 提交 question 和可选 sessionId，最多 8000 字符。SSE 的 start 事件提供 sessionId，delta 提供 content，end 结束，error 表示失败 |
| GET /sessions | 当前客户端可访问的对话，按更新时间倒序 |
| GET /sessions/{id}/messages | 当前客户端在该智能体的历史问题与回答，按轮次升序 |
| GET /knowledge/spaces | 可访问的知识空间与文件计数 |
| GET /knowledge/files | 可选 spaceId 和 q，检索文件名、说明、切片摘要，返回可问答、可下载和归属标志 |
| POST /knowledge/files | multipart/form-data，字段 spaceId 和 file。单份至多 5 MiB，支持 UTF-8 TXT、MD、CSV、PDF、DOCX、XLSX、PPTX |
| GET /knowledge/files/{id}/download | 有原件时返回二进制附件。文件 ID 是字符串 |
| DELETE /knowledge/files/{id} | 仅能删除此客户端的私有暂存文件 |

门户可见资料包括已发布文档、托管环境按原件摘要核准的样例与本人的待复核文件。仅有元数据的条目不提供虚构的下载件。私有上传由 Flyway V16 新增的独立表保存，未自动发布或进入模型检索。移除浏览器 Cookie 会失去访问原会话和私有附件的标识，不会清空服务端数据。

## 验证

在 backend 目录使用 Java 17 运行 `mvn test`。可设置 OPEN_AGENT_MYSQL 指向 127.0.0.1 上单独的空 open_agent_it 测试库并提供 MYSQL_ROOT_PASSWORD，运行 `mvn -Dtest=OpenAgentIT test`，验证迁移、模拟流式问答与隔离。不得对业务库执行集成测试。
