"""路由子包（routers）。

职责：
- 存放 AI 服务的 FastAPI 路由模块：
  - ``chat``：聊天、Embedding、向量召回、RAG 问答、本体建模建议、知识抽取、
    智能体对话、MCP 测试、模型连通性测试、告警研判、知识库向量索引/删除等接口；
  - ``workflow``：工作流执行与人工审核恢复接口。

主要流程：
- 各路由模块创建自己的 ``APIRouter``，由 ``app.main`` 统一 ``include_router`` 挂载到应用。

与其他模块/后端/数据库的关系：
- 路由层调用 ``llm``、``vector_store``、``agent_runtime``、``mcp_client``、``workflow``，
  并通过 SSE 向前端推送流式事件；向量数据写入/查询 pgvector。
"""
