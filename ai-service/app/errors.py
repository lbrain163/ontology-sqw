"""统一错误定义模块。

职责：
- 定义 AI 服务的业务异常 ``AIError``，携带业务错误码、提示信息、HTTP 状态码与可选详情；
- 集中声明错误码常量，便于路由层、模型调用层与工作流层统一返回。

错误码约定：
- 6xxxx 为模型与抽取类错误；
- 50000 为服务内部通用错误。

与其他模块的关系：
- ``main.py`` 注册 ``AIError`` 异常处理器，将其转换为统一 JSON 响应；
- ``llm.py``、``agent_runtime.py``、``workflow.py`` 及路由层抛出或捕获该异常；
- SSE 场景下通过 ``sse.error_event`` 以事件形式返回错误码与信息。
"""

from typing import Any, Dict, Optional


class AIError(Exception):
    """统一 AI 服务错误：6xxxx 为模型与抽取类错误。"""

    def __init__(self, code: int, message: str, http_status: int = 400, detail: Optional[Any] = None):
        """构造业务异常。

        参数：
            code: 业务错误码（见本模块 ERR_* 常量）。
            message: 面向调用方的中文错误提示。
            http_status: 对应的 HTTP 状态码，默认 400；模型调用失败通常为 502。
            detail: 可选的补充详情（任意可序列化对象），仅在非 None 时输出到响应体。

        副作用：
            - 调用父类 Exception 初始化，使 ``str(exc)`` 返回 message；
            - 将参数保存为实例属性，供异常处理器读取。
        """
        super().__init__(message)
        self.code = code
        self.message = message
        self.http_status = http_status
        self.detail = detail

    def to_dict(self) -> Dict[str, Any]:
        """转换为统一响应字典。

        返回：
            ``{"code": 错误码, "message": 错误信息}``；若存在 detail 则额外包含 ``detail`` 字段。
        """
        data: Dict[str, Any] = {"code": self.code, "message": self.message}
        if self.detail is not None:
            data["detail"] = self.detail
        return data


# 错误码常量
# 60001：未配置大模型服务（缺少 LLM_BASE_URL / LLM_API_KEY / LLM_MODEL 或模型市场配置）
ERR_LLM_NOT_CONFIGURED = 60001
# 60002：未配置 Embedding 服务（缺少 EMBEDDING_API_KEY 或可复用的 LLM_API_KEY）
ERR_EMBEDDING_NOT_CONFIGURED = 60002
# 60003：模型/Embedding 调用失败，或模型输出无法解析为合法 JSON
ERR_MODEL_CALL_FAILED = 60003
# 60004：知识抽取失败（如待抽取文本为空或抽取过程异常）
ERR_EXTRACT_FAILED = 60004
# 60005：工作流执行失败（节点异常、配置缺失、超时、LangGraph 不可用等）
ERR_WORKFLOW_FAILED = 60005
# 60006：公开演示环境禁止调用外部服务
ERR_SANDBOX_RESTRICTED = 60006
# 50000：AI 服务内部通用错误
ERR_INTERNAL = 50000
