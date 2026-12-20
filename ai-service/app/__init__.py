"""AI 服务应用包（app）。

职责：
- 作为 FastAPI 应用（ai-service）的 Python 包根目录，聚合配置、模型调用、向量检索、
  MCP 客户端、智能体运行时、工作流引擎与 HTTP 路由等子模块。

主要流程：
- 应用入口见 ``app.main``：创建 FastAPI 实例、注册中间件与异常处理、挂载路由；
- 路由层位于 ``app.routers``（chat、workflow），负责对外暴露 /api/ai 相关接口。

与其他模块/后端/数据库的关系：
- 通过 HTTP 调用后端服务（backend_url）完成知识库召回、本体查询、工单创建等；
- 通过 pgvector（PostgreSQL 扩展）存储与检索知识切片向量；
- 通过 OpenAI 兼容协议调用大模型与 Embedding 服务；
- 通过 MCP 协议（HTTP/SSE/stdio）接入外部工具服务。
"""
