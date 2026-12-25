"""工作流路由模块。

职责：
- 暴露工作流运行与人工审核恢复两个 SSE 接口，均挂载在 ``/api/ai/workflow`` 前缀下。

主要流程：
- ``POST /api/ai/workflow/run``：以给定定义与输入启动工作流，返回 SSE 事件流；
- ``POST /api/ai/workflow/resume``：携带 thread_id 与审核决策恢复被人工审核节点挂起的工作流，
  返回 SSE 事件流。

与其他模块/后端/数据库的关系：
- 实际执行委托给 ``workflow.workflow_sse_response`` / ``workflow_stream``，
  内部通过 LangGraph 编排节点，按需调用 LLM、pgvector、后端内部接口与 MCP 服务。
"""

from fastapi import APIRouter, Request

from ..errors import AIError
from ..schemas import WorkflowPreviewRequest, WorkflowResumeRequest, WorkflowRunRequest
from ..workflow import preview_llm_node, workflow_sse_response

# 工作流路由，前缀 /api/ai/workflow
router = APIRouter(prefix="/api/ai/workflow", tags=["workflow"])


def _caller(request: Request) -> dict:
    # 仅沿用 Java 从登录身份构造的请求头，不允许将用户输入或节点参数当作鉴权信息。
    return {key: request.headers.get(key, "") for key in ("X-Tenant-Id", "X-User-Id", "X-Data-Scope")} if request else {}


@router.post("/run")
async def run_workflow(req: WorkflowRunRequest, request: Request = None):
    """启动工作流执行并返回 SSE 响应。

    参数：
        req: 工作流运行请求，包含 definition、inputs、thread_id、run_id、timeout_sec、trace_id。

    返回：
        ``EventSourceResponse``：以 SSE 推送 start / delta / tool / end / error 事件。
    """
    return workflow_sse_response(
        definition=req.definition,
        inputs=req.inputs,
        resume_decision=None,
        thread_id=req.thread_id,
        run_id=req.run_id,
        trace_id=req.trace_id,
        timeout_sec=req.timeout_sec,
        managed_approved=req.managed_approved,
        tenant_id=req.tenant_id, caller=_caller(request),
    )


@router.post("/preview")
async def preview_workflow_llm(req: WorkflowPreviewRequest, request: Request = None):
    """预览指定 LLM 节点最终发给模型的输入（不调用大模型）。

    参数：
        req: 预览请求，包含 definition、node_id、inputs 与可选 trace_id。

    返回：
        包含 code=0、system、user、messages、model、modelSource、
        contextSources、contextCounts、warnings 的结果字典。
    """
    try:
        result = await preview_llm_node(
            req.definition, req.node_id, req.inputs,
            managed_approved=req.managed_approved, tenant_id=req.tenant_id, caller=_caller(request),
        )
        return {"code": 0, "trace_id": req.trace_id or "", **result}
    except AIError as exc:
        return {"code": exc.code, "message": exc.message, "trace_id": req.trace_id or ""}
    except Exception as exc:  # noqa: BLE001
        return {"code": 60005, "message": f"Prompt 预览失败：{exc}", "trace_id": req.trace_id or ""}


@router.post("/resume")
async def resume_workflow(req: WorkflowResumeRequest, request: Request = None):
    """恢复被人工审核节点挂起的工作流并返回 SSE 响应。

    参数：
        req: 恢复请求，包含 definition、thread_id、decision、run_id、trace_id。
            thread_id 必须与挂起时一致，才能从 LangGraph 检查点恢复。

    返回：
        ``EventSourceResponse``：以 SSE 推送恢复后的 start / delta / tool / end / error 事件。
    """
    return workflow_sse_response(
        definition=req.definition,
        inputs=None,
        resume_decision=req.decision,
        thread_id=req.thread_id,
        run_id=req.run_id,
        trace_id=req.trace_id,
        managed_approved=req.managed_approved,
        tenant_id=req.tenant_id, caller=_caller(request),
    )
