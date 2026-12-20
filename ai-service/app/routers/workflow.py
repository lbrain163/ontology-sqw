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

from fastapi import APIRouter

from ..schemas import WorkflowResumeRequest, WorkflowRunRequest
from ..workflow import workflow_sse_response

# 工作流路由，前缀 /api/ai/workflow
router = APIRouter(prefix="/api/ai/workflow", tags=["workflow"])


@router.post("/run")
async def run_workflow(req: WorkflowRunRequest):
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
    )


@router.post("/resume")
async def resume_workflow(req: WorkflowResumeRequest):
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
    )
