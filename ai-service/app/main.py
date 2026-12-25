"""AI 服务 FastAPI 应用入口模块。

职责：
- 创建 FastAPI 应用实例并配置日志、CORS、链路追踪中间件；
- 注册统一异常处理器（业务异常 AIError 与未捕获异常）；
- 提供 ``/health`` 健康检查接口（含 LLM/Embedding 配置状态与 pgvector 连通性统计）；
- 挂载 chat 与 workflow 路由；
- 启动时尝试确保 pgvector 表结构存在。

主要流程：
1. 进程启动 → ``on_startup`` 记录配置状态并调用 ``vector_store.ensure_schema()``；
2. 每个 HTTP 请求经过 ``trace_middleware``：解析或生成 X-Trace-Id，记录耗时日志并回写响应头；
3. 业务处理抛出 ``AIError`` → ``ai_error_handler`` 转为对应 HTTP 状态码的 JSON；
   其他异常 → ``generic_error_handler`` 记录堆栈并返回 50000 内部错误。

与其他模块/后端/数据库的关系：
- 路由：``routers.chat``（前缀 /api/ai）与 ``routers.workflow``（前缀 /api/ai/workflow）；
- 数据库：通过 ``vector_store`` 访问 pgvector（PostgreSQL）；
- 模型/后端调用由各业务模块按需发起。
"""

import logging
import time

from fastapi import FastAPI, Request
from fastapi.middleware.cors import CORSMiddleware
from fastapi.responses import JSONResponse

from .config import settings
from .errors import AIError, ERR_INTERNAL
from .routers import chat as chat_router
from .routers import workflow as workflow_router
from . import managed_qa, vector_store

# 全局日志配置：INFO 级别，时间精确到毫秒，格式含时间、级别、模块名与消息
logging.basicConfig(
    level=logging.INFO,
    format="%(asctime)s.%(msecs)03d %(levelname)s [%(name)s] %(message)s",
    datefmt="%Y-%m-%d %H:%M:%S",
)
# 本模块日志器
logger = logging.getLogger("ai-service")

# 创建 FastAPI 应用实例，文档地址为 /docs
app = FastAPI(title="Ontology AI Service", version="1.0.0", docs_url="/docs")

# 注册 CORS 中间件：允许任意来源、方法与请求头，允许携带凭据
app.add_middleware(
    CORSMiddleware,
    allow_origins=["*"],
    allow_credentials=True,
    allow_methods=["*"],
    allow_headers=["*"],
)


@app.middleware("http")
async def trace_middleware(request: Request, call_next):
    """HTTP 链路追踪中间件。

    从请求头读取 ``X-Trace-Id``，若缺失则基于毫秒时间戳生成；
    调用下游处理链后，将 trace_id 写入响应头并记录方法、路径、状态码与耗时日志。

    参数：
        request: 当前 HTTP 请求。
        call_next: 下游处理函数。

    返回：
        下游返回的响应对象（附加 X-Trace-Id 响应头）。
    """
    # 优先复用上游传入的 trace_id，否则生成新的追踪标识
    trace_id = request.headers.get("X-Trace-Id") or f"trace-{int(time.time() * 1000)}"
    # 使用高精度计时器计算请求耗时
    start = time.perf_counter()
    response = await call_next(request)
    # 将 trace_id 回写到响应头，便于前后端串联日志
    response.headers["X-Trace-Id"] = trace_id
    elapsed = (time.perf_counter() - start) * 1000
    logger.info("%s %s -> %s %.1fms trace=%s", request.method, request.url.path, response.status_code, elapsed, trace_id)
    return response


@app.exception_handler(AIError)
async def ai_error_handler(_: Request, exc: AIError):
    """业务异常处理器：将 ``AIError`` 转为统一 JSON 响应。

    参数：
        _: 当前请求（未使用）。
        exc: 业务异常实例。

    返回：
        HTTP 状态码为 ``exc.http_status``、内容为 ``exc.to_dict()`` 的 JSON 响应。
    """
    return JSONResponse(status_code=exc.http_status, content=exc.to_dict())


@app.exception_handler(Exception)
async def generic_error_handler(_: Request, exc: Exception):
    """兜底异常处理器：捕获所有未处理异常。

    记录完整异常堆栈日志，并返回 HTTP 500、错误码 50000 的统一 JSON 响应，
    消息中包含原始异常文本以便排查。

    参数：
        _: 当前请求（未使用）。
        exc: 未捕获的异常实例。

    返回：
        HTTP 500 的 JSON 错误响应。
    """
    logger.exception("Unhandled AI service error")
    return JSONResponse(status_code=500, content={"code": ERR_INTERNAL, "message": f"AI 服务内部错误：{exc}"})


@app.get("/health")
async def health():
    """健康检查接口。

    汇总服务状态、模型配置情况与 pgvector 向量库统计信息。
    若查询 pgvector 统计失败，则将 pgvector 状态标记为 DOWN 并在结果中附带错误信息，
    但不影响接口本身返回 200。

    返回：
        包含 status、service、llm_configured、embedding_configured、llm_model、
        embedding_model、pgvector（状态与 chunks/docs 统计）、time 的字典。
    """
    vector_ok = True
    vector_stats = {}
    try:
        # 查询默认租户的向量切片与文档数量，验证 pgvector 连通性
        vector_stats = vector_store.stats("default")
        vector_ok = "error" not in vector_stats
    except Exception as exc:  # noqa: BLE001
        vector_ok = False
        vector_stats = {"error": str(exc)}
    return {
        "status": "UP",
        "service": settings.service_name,
        "llm_configured": settings.llm_configured,
        "embedding_configured": settings.embedding_configured,
        "managed_qa_configured": settings.managed_qa_configured,
        "llm_model": managed_qa.MODEL if settings.managed_qa_configured else settings.llm_model,
        "embedding_model": settings.embedding_model,
        "pgvector": {"status": "UP" if vector_ok else "DOWN", **vector_stats},
        "time": time.strftime("%Y-%m-%d %H:%M:%S"),
    }


# 挂载业务路由：chat 路由（/api/ai）与 workflow 路由（/api/ai/workflow）
app.include_router(chat_router.router)
app.include_router(workflow_router.router)


@app.on_event("startup")
async def on_startup():
    """应用启动事件钩子。

    记录启动日志（LLM/Embedding 是否已配置及默认模型名）；
    尝试调用 ``vector_store.ensure_schema()`` 初始化 pgvector 扩展与表结构，
    失败时仅输出告警日志，不阻断服务启动（后续请求访问向量库时会再次确保表结构）。
    """
    logger.info(
        "ai-service started: llm_configured=%s embedding_configured=%s model=%s",
        settings.llm_configured,
        settings.embedding_configured,
        settings.llm_model,
    )
    try:
        # 确保 vector 扩展、kb_chunk_vector 表及索引存在
        vector_store.ensure_schema()
    except Exception as exc:  # noqa: BLE001
        logger.warning("pgvector schema ensure failed on startup: %s", exc)
