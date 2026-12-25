"""请求体 Schema 定义模块（Pydantic 模型）。

职责：
- 定义 AI 服务对外 HTTP 接口的请求体结构，用于 FastAPI 的参数解析与校验。

主要流程：
- 路由层（routers/chat.py、routers/workflow.py）将请求体绑定为对应模型实例；
- 模型字段包含模型配置（``model_config`` / ``model_configs``）、Embedding 配置（``embedding_config``）、
  多租户标识（``tenant_id``）与链路追踪标识（``trace_id``）等可选透传参数。

与其他模块/后端/数据库的关系：
- ``AgentChatRequest`` 经路由转为字典后传入 ``agent_runtime.run_agent_stream``；
- ``WorkflowRunRequest`` / ``WorkflowResumeRequest`` 传入 ``workflow.workflow_sse_response``；
- ``EmbedRequest`` / ``RecallRequest`` / ``RagAskRequest`` 涉及 pgvector 检索与 Embedding 调用。
"""

from typing import Any, Dict, List, Optional

from pydantic import BaseModel, Field


class ChatMessage(BaseModel):
    """对话消息项：role 为角色（system/user/assistant），content 为文本内容。"""

    role: str = "user"
    content: str = ""


class ChatRequest(BaseModel):
    """普通对话请求体。

    字段：
        messages: 历史消息列表（OpenAI 风格 role/content）。
        prompt: 单轮提示词，仅在未提供 messages 时作为 user 消息使用。
        model / temperature / max_tokens: 可选的模型与生成参数覆盖。
        trace_id: 链路追踪 ID，可选。
    """

    managed_approved: bool = Field(default=False, strict=True)
    messages: Optional[List[ChatMessage]] = None
    prompt: Optional[str] = None
    model: Optional[str] = None
    temperature: Optional[float] = None
    max_tokens: Optional[int] = None
    trace_id: Optional[str] = None


class EmbedRequest(BaseModel):
    """文本向量化请求体。

    字段：
        texts: 待向量化的文本列表。
        model: 可选模型名（仅用于回显，实际模型由 embedding_config 或环境变量决定）。
        embedding_config: 可选的向量模型配置（endpoint/apiKey/model 等）。
    """

    texts: List[str] = Field(default_factory=list)
    model: Optional[str] = None
    embedding_config: Optional[Dict[str, Any]] = None


class OntologySuggestRequest(BaseModel):
    """本体建模建议请求体。

    字段：
        description: 业务描述文本。
        existing_objects: 已有对象类型名称列表，供模型避免重复建模。
        existing_relations: 已有关系列表。
        trace_id: 链路追踪 ID，可选。
    """

    description: str
    existing_objects: List[str] = Field(default_factory=list)
    existing_relations: List[str] = Field(default_factory=list)
    trace_id: Optional[str] = None


class ExtractRequest(BaseModel):
    """知识抽取请求体。

    字段：
        text: 待抽取的原始文本。
        schema_hint: 概念/关系配置提示（任意结构）。
        instruction: 补充抽取要求。
        model_config / model_configs: 模型配置或模型市场配置映射。
        trace_id: 链路追踪 ID，可选。
    """

    text: str = ""
    schema_hint: Optional[Any] = None
    instruction: Optional[str] = None
    llm_config: Optional[Dict[str, Any]] = Field(default=None, alias="model_config")
    model_configs: Optional[Dict[str, Any]] = None
    trace_id: Optional[str] = None


class RecallRequest(BaseModel):
    """向量召回请求体。

    字段：
        query: 查询文本。
        space_ids: 知识空间 ID 过滤列表，为空则不限空间。
        top_k: 返回条数，默认 5。
        threshold: 相似度阈值（余弦相似度），默认 0.0。
        tenant_id: 租户标识，默认 default，用于数据隔离。
        managed_approved: 公开沙箱内由后端确认本次知识库检索可调用受控向量服务。
        embedding_config: 可选向量模型配置。
        trace_id: 链路追踪 ID，可选。
    """

    query: str
    space_ids: Optional[List[int]] = None
    top_k: int = 5
    threshold: float = 0.0
    tenant_id: str = "default"
    managed_approved: bool = Field(default=False, strict=True)
    embedding_config: Optional[Dict[str, Any]] = None
    trace_id: Optional[str] = None


class RagAskRequest(BaseModel):
    """RAG 知识库问答请求体。

    字段：
        question: 用户问题。
        space_ids: 知识空间过滤列表。
        top_k: 检索条数，默认 5。
        threshold: 相似度阈值，默认 0.3。
        tenant_id: 租户标识，默认 default。
        history: 历史对话消息列表（取最近 6 条注入提示词）。
        managed_approved: 仅在后端显式允许本次受控问答时为 true。
        model / model_config / model_configs: 模型及配置。
        embedding_config: 向量模型配置。
        trace_id: 链路追踪 ID，可选。
    """

    question: str
    space_ids: Optional[List[int]] = None
    top_k: int = 5
    threshold: float = 0.3
    tenant_id: str = "default"
    history: Optional[List[ChatMessage]] = None
    managed_approved: bool = Field(default=False, strict=True)
    model: Optional[str] = None
    llm_config: Optional[Dict[str, Any]] = Field(default=None, alias="model_config")
    model_configs: Optional[Dict[str, Any]] = None
    embedding_config: Optional[Dict[str, Any]] = None
    trace_id: Optional[str] = None


class WorkflowNode(BaseModel):
    """工作流节点定义。

    字段：
        id: 节点唯一标识。
        type: 节点类型（如 start/end/llm/agent/kb/condition/human/http/tool 等）。
        label: 节点显示名称。
        config: 节点配置字典（提示词、模型、工具参数、分支条件等）。
    """

    id: str
    type: str
    label: Optional[str] = None
    config: Dict[str, Any] = Field(default_factory=dict)


class WorkflowEdge(BaseModel):
    """工作流连线定义：source 指向 target，可携带画布端口句柄。"""

    id: Optional[str] = None
    source: str
    target: str
    sourceHandle: Optional[str] = None
    targetHandle: Optional[str] = None


class WorkflowRequest(BaseModel):
    """由 Java 在请求顶层填写授权和租户，不能由工作流变量或节点配置覆盖。"""

    managed_approved: bool = Field(default=False, strict=True)
    tenant_id: str = ""


class WorkflowRunRequest(WorkflowRequest):
    """工作流运行请求体。

    字段：
        definition: 工作流定义（包含 nodes 与 edges）。
        inputs: 运行时输入变量。
        thread_id: 会话线程 ID，用于 LangGraph 检查点与人工审核恢复；为空时自动生成。
        run_id: 运行 ID，为空时自动生成。
        timeout_sec: 可选整体执行超时时间（秒）。
        trace_id: 链路追踪 ID，可选。
    """

    definition: Dict[str, Any]
    inputs: Dict[str, Any] = Field(default_factory=dict)
    thread_id: Optional[str] = None
    run_id: Optional[str] = None
    timeout_sec: Optional[int] = None
    trace_id: Optional[str] = None


class WorkflowPreviewRequest(WorkflowRequest):
    """工作流 LLM 节点 Prompt 预览请求体。

    字段：
        definition: 工作流定义（包含 nodes 与 edges）。
        node_id: 目标 LLM 节点 ID。
        inputs: 预览输入（至少包含 question，可带 model / skills / embedding_config 等）。
        trace_id: 链路追踪 ID，可选。
    """

    definition: Dict[str, Any]
    node_id: str
    inputs: Dict[str, Any] = Field(default_factory=dict)
    trace_id: Optional[str] = None


class WorkflowResumeRequest(WorkflowRequest):
    """工作流恢复（人工审核）请求体。

    字段：
        definition: 工作流定义（恢复时需与挂起时一致）。
        thread_id: 必须与挂起时一致的线程 ID，用于从检查点恢复。
        decision: 审核决策内容（如 approved/comment/reviewer）。
        run_id: 运行 ID，可选。
        trace_id: 链路追踪 ID，可选。
    """

    definition: Dict[str, Any]
    thread_id: str
    decision: Dict[str, Any] = Field(default_factory=dict)
    run_id: Optional[str] = None
    trace_id: Optional[str] = None


class AgentChatRequest(BaseModel):
    """业务智能体对话请求体。

    字段：
        agent_name / agent_id / session_id: 智能体与会话标识（用于展示与追踪）。
        question: 用户问题。
        system_prompt: 可选系统提示词，会与 Skills 提示词拼接。
        history: 历史消息列表（运行时取最近 10 条 user/assistant 消息）。
        tools: 平台工具配置列表，映射为内置工具。
        skills: Skills 配置列表，按触发条件匹配并注入提示词与工具。
        space_ids: 智能体绑定的知识空间 ID 列表。
        mcp_servers: 外部 MCP 服务配置列表（transport/endpoint/auth 等）。
        model / model_config / model_configs: 模型及配置。
        embedding_config: 向量模型配置。
        kb_top_k: 知识检索默认返回条数。
        tenant_id: 租户标识，默认 default。
        trace_id: 链路追踪 ID，可选。
    """

    managed_approved: bool = Field(default=False, strict=True)
    agent_name: Optional[str] = None
    agent_id: Optional[int] = None
    session_id: Optional[int] = None
    question: str
    system_prompt: Optional[str] = None
    history: Optional[List[ChatMessage]] = None
    tools: List[Dict[str, Any]] = Field(default_factory=list)
    skills: List[Dict[str, Any]] = Field(default_factory=list)
    space_ids: List[int] = Field(default_factory=list)
    mcp_servers: List[Dict[str, Any]] = Field(default_factory=list)
    model: Optional[str] = None
    llm_config: Optional[Dict[str, Any]] = Field(default=None, alias="model_config")
    model_configs: Optional[Dict[str, Any]] = None
    embedding_config: Optional[Dict[str, Any]] = None
    kb_top_k: Optional[int] = None
    tenant_id: str = "default"
    trace_id: Optional[str] = None


class SkillTestRequest(BaseModel):
    """Skill 匹配测试请求体（工作台“测试匹配”调试面板使用）。

    字段：
        question: 待测试的用户问题。
        skills: Skill 配置列表（与 AgentChatRequest.skills 结构一致，含 id/name/trigger/prompt/tools/
            enabled/priority/min_score 等）。
        max_hits: 可选，覆盖默认 TopK 数量（<=0 表示不限制）。
        min_score: 可选，覆盖默认最低命中分数。
        trace_id: 链路追踪 ID，可选。
    """

    question: str
    skills: List[Dict[str, Any]] = Field(default_factory=list)
    max_hits: Optional[int] = None
    min_score: Optional[float] = None
    trace_id: Optional[str] = None


class McpTestRequest(BaseModel):
    """MCP 服务连接测试 / 工具发现请求体。

    字段：
        name: MCP 服务名称（用于展示）。
        transport: 传输方式，默认 SSE；支持 Streamable HTTP、旧版 SSE、stdio。
        endpoint: 服务地址或 stdio 启动命令。
        auth_type / secret: 鉴权类型与密钥（Bearer Token 或 API Key）。
        trace_id: 链路追踪 ID，可选。
    """

    name: Optional[str] = None
    transport: str = "SSE"
    endpoint: str
    auth_type: str = ""
    secret: str = ""
    trace_id: Optional[str] = None


class AlarmJudgeRequest(BaseModel):
    """设备告警智能研判请求体。

    字段：
        device: 待研判设备名称/标识。
        evidence: 证据上下文（本体对象、规则、知识库片段等）。
        model_config / model_configs: 模型配置。
        trace_id: 链路追踪 ID，可选。
    """

    managed_approved: bool = Field(default=False, strict=True)
    device: str
    evidence: Optional[Dict[str, Any]] = None
    llm_config: Optional[Dict[str, Any]] = Field(default=None, alias="model_config")
    model_configs: Optional[Dict[str, Any]] = None
    trace_id: Optional[str] = None


class ModelTestRequest(BaseModel):
    """模型连通性测试请求体（模型市场“测试连接”使用）。

    字段：
        name: 配置名称（用于判断是否为向量模型）。
        provider: 供应商名称（可选）。
        role: 模型角色，如 对话/检索/Embedding。
        endpoint: 模型服务 Base URL。
        apiKey: API Key。
        model: 模型名。
        trace_id: 链路追踪 ID，可选。
    """

    name: Optional[str] = None
    provider: Optional[str] = None
    role: Optional[str] = None
    endpoint: str
    apiKey: Optional[str] = None
    model: Optional[str] = None
    trace_id: Optional[str] = None
