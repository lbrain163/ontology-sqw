"""配置模块：集中管理 AI 服务的全部运行参数（LLM、Embedding、pgvector、Fuseki、后端地址等）。

职责：
- 使用 pydantic-settings 从环境变量与 ``.env`` 文件加载配置（大小写不敏感，忽略未知项）；
- 提供 LLM / Embedding 是否已配置的判断，以及 Embedding 复用 LLM 配置的回退逻辑；
- 组装 pgvector 的 libpq 连接串（DSN）。

主要流程：
- 进程启动时实例化一次 ``Settings``，并通过 ``get_settings()`` 的 ``lru_cache`` 缓存；
- 模块级 ``settings`` 作为全局配置单例供其他模块导入使用。

与其他模块/后端/数据库的关系：
- ``main.py`` 使用配置输出健康检查与启动日志；
- ``llm.py`` 使用 LLM / Embedding 配置调用大模型与向量模型；
- ``vector_store.py`` 使用 pgvector 配置连接向量数据库；
- ``agent_runtime.py``、``workflow.py`` 使用 ``backend_url`` 调用后端内部接口。
"""

import re
from functools import lru_cache
from typing import Optional

from pydantic import Field
from pydantic_settings import BaseSettings, SettingsConfigDict


class Settings(BaseSettings):
    """AI 服务全局配置模型。

    所有字段均可通过同名（大小写不敏感）环境变量或 ``.env`` 文件覆盖；
    未配置时使用此处定义的默认值。字段分组如下：
    - LLM：大模型 OpenAI 兼容接口地址、密钥、模型名、温度与最大输出 token；
    - Embedding：向量模型接口地址、密钥、模型名与向量维度；
    - pgvector：向量库 PostgreSQL 连接参数；
    - Fuseki：本体图数据库地址、数据集与管理密码；
    - Backend：Java 后端服务基地址；
    - Service：服务名称。
    """

    # 指定配置文件为当前工作目录下的 .env；extra="ignore" 忽略未声明的环境变量；case_sensitive=False 不区分大小写
    model_config = SettingsConfigDict(env_file=".env", extra="ignore", case_sensitive=False)

    # LLM
    # 大模型服务 OpenAI 兼容 Base URL，默认指向 DeepSeek
    llm_base_url: str = "https://api.deepseek.com/v1"
    # 大模型服务 API Key（为空时视为未配置）
    llm_api_key: str = ""
    # 默认对话模型名
    llm_model: str = "deepseek-chat"
    # 默认采样温度
    llm_temperature: float = 0.3
    # 默认最大生成 token 数
    llm_max_tokens: int = 2048

    # Embedding
    # Embedding 服务 Base URL（为空时回退使用 LLM 的 Base URL）
    embedding_base_url: str = ""
    # Embedding 服务 API Key（为空时回退使用 LLM 的 API Key）
    embedding_api_key: str = ""
    # Embedding 模型名
    embedding_model: str = "text-embedding-3-small"
    # 向量维度，用于创建 pgvector 表结构中的 vector(dim) 列
    embedding_dim: int = 1536

    # pgvector
    # 向量库主机名（容器编排中默认为 pgvector 服务名）
    pgvector_host: str = "pgvector"
    # 向量库端口
    pgvector_port: int = 5432
    # 向量库数据库名
    pgvector_db: str = "ontology_vector"
    # 向量库用户名
    pgvector_user: str = "ontology"
    # 向量库密码
    pgvector_password: str = ""

    # Fuseki
    # Fuseki 图数据库服务地址
    fuseki_url: str = "http://fuseki:3030"
    # Fuseki 数据集名称
    fuseki_dataset: str = "ontology"
    # Fuseki 管理员密码
    fuseki_admin_password: str = ""

    # Backend
    # Java 后端服务基地址（知识库召回、本体查询、工单等内部接口）
    backend_url: str = "http://backend:8081"

    # Service
    # 公开演示环境只允许运行业务逻辑和固定的内部接口，禁止请求自定义外部服务。
    sqw_public_sandbox: bool = False
    # 只用于内网问答中继。通用模型、智能体、工作流和工具不能使用该令牌。
    sqw_qa_token: str = Field(default="", repr=False, exclude=True)
    # 服务名称，用于健康检查返回与日志标识
    service_name: str = "ai-service"

    @property
    def managed_qa_configured(self) -> bool:
        return self.sqw_public_sandbox and re.fullmatch(r"[0-9a-f]{64}", self.sqw_qa_token) is not None

    @property
    def llm_configured(self) -> bool:
        """判断 LLM 是否已配置：需要同时具备 API Key、Base URL 与模型名。"""
        return not self.sqw_public_sandbox and bool(self.llm_api_key and self.llm_base_url and self.llm_model)

    @property
    def embedding_configured(self) -> bool:
        """判断 Embedding 是否已配置。

        若单独配置了 ``embedding_api_key`` 则视为已配置；
        否则允许复用 LLM 的 API Key 与 Base URL（例如同一供应商同时提供对话与向量模型）。
        """
        if self.sqw_public_sandbox:
            return False
        if self.embedding_api_key:
            return True
        # 复用 LLM 的 Key 与 Base URL
        return bool(self.llm_api_key and self.llm_base_url)

    @property
    def effective_embedding_base_url(self) -> str:
        """返回实际生效的 Embedding Base URL：优先专用配置，否则回退 LLM Base URL。"""
        return self.embedding_base_url or self.llm_base_url

    @property
    def effective_embedding_api_key(self) -> str:
        """返回实际生效的 Embedding API Key：优先专用配置，否则回退 LLM API Key。"""
        return self.embedding_api_key or self.llm_api_key

    @property
    def pgvector_dsn(self) -> str:
        """组装 pgvector（PostgreSQL）的 libpq 连接串 DSN，供 psycopg2 连接使用。"""
        return (
            f"host={self.pgvector_host} port={self.pgvector_port} "
            f"dbname={self.pgvector_db} user={self.pgvector_user} "
            f"password={self.pgvector_password}"
        )


@lru_cache()
def get_settings() -> Settings:
    """获取配置单例（带 lru_cache 缓存，进程内只构造一次 Settings 实例）。"""
    return Settings()


# 全局配置单例，供各模块直接导入使用
settings = get_settings()
