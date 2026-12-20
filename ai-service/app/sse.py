"""SSE（Server-Sent Events）事件构造工具模块。

职责：
- 将事件名与数据封装为 ``sse-starlette`` 可识别的字典结构；
- 统一事件类型约定：``start`` / ``delta`` / ``tool`` / ``end`` / ``error``（另有智能体扩展事件 ``skill``）。

主要流程：
- 路由层与运行时生成器产出事件字典，交由 ``EventSourceResponse`` 序列化为 SSE 帧推送给前端；
- 非字符串数据统一使用 ``json.dumps(ensure_ascii=False, default=str)`` 序列化，避免中文转义与不可序列化对象报错。

与其他模块的关系：
- ``routers/chat.py``、``agent_runtime.py``、``workflow.py`` 均使用本模块构造事件。
"""

import json
from typing import Any, Dict


def sse_event(event: str, data: Any) -> Dict[str, str]:
    """统一 SSE 事件格式：event 固定为 start / delta / tool / end / error。

    参数：
        event: SSE 事件名（如 start、delta、tool、end、error、skill）。
        data: 事件负载；若为字符串则原样透传，否则序列化为 JSON 字符串（中文不转义，未知类型用 str 兜底）。

    返回：
        形如 ``{"event": 事件名, "data": 负载字符串}`` 的字典，供 EventSourceResponse 输出。
    """
    if isinstance(data, str):
        payload = data
    else:
        payload = json.dumps(data, ensure_ascii=False, default=str)
    return {"event": event, "data": payload}


def error_event(code: int, message: str, **extra: Any) -> Dict[str, str]:
    """构造统一错误事件。

    参数：
        code: 业务错误码（见 errors.py 中的 ERR_* 常量）。
        message: 错误提示信息。
        **extra: 额外附加到事件负载中的字段（如 trace_id、run_id 等）。

    返回：
        事件名为 ``error`` 的 SSE 事件字典，负载包含 code、message 及额外字段。
    """
    data: Dict[str, Any] = {"code": code, "message": message}
    data.update(extra)
    return sse_event("error", data)
