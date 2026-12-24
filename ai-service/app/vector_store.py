"""pgvector 向量存储与检索模块。

职责：
- 管理知识库切片向量表 ``kb_chunk_vector`` 的建表与索引；
- 提供按文档整文档替换写入（幂等）、按文档/空间删除、按租户与空间过滤的相似度检索与统计。

表结构（``kb_chunk_vector``）：
- ``tenant_id`` 租户隔离字段，``space_id`` 知识空间，``doc_id`` 文档，``chunk_id`` 切片 ID；
- ``chunk_index`` 切片顺序，``content`` 切片文本，``embedding`` 为 ``vector(dim)`` 类型向量；
- ``managed_qa`` 标记受控问答专用向量，旧数据默认为普通向量；
- 索引 ``idx_kb_chunk_vector_space_doc`` 加速按租户/空间/文档过滤。

主要流程：
- 连接：使用 ``settings.pgvector_dsn`` 通过 psycopg2 连接 PostgreSQL，连接超时 5 秒；
- 写入：先将向量格式化为 pgvector 字面量 ``[x1,x2,...]``，再在事务内先删后批量插入；
- 检索：使用余弦距离操作符 ``<=>`` 计算相似度 ``1 - (embedding <=> query)``，按距离升序返回 Top-K。

与其他模块/后端/数据库的关系：
- 数据库：pgvector（PostgreSQL + vector 扩展）；
- 调用方：``main.py``（启动建表、健康检查统计）、``routers/chat.py``（索引/删除/召回/RAG）、
  ``workflow.py``（kb 节点与 kb_search 工具）。
"""

import logging
from functools import lru_cache
from typing import Any, Dict, Iterable, List, Optional, Sequence, Tuple

import psycopg2
import psycopg2.extras

from .config import settings

logger = logging.getLogger("ai-service.vector")


def _connect():
    """创建 pgvector 数据库连接。

    返回：
        psycopg2 连接对象；连接超时为 5 秒。
    """
    return psycopg2.connect(settings.pgvector_dsn, connect_timeout=5)


@lru_cache(maxsize=1)
def ensure_schema() -> None:
    """确保 pgvector 扩展、向量表及查询索引存在（幂等）。

    执行步骤：
    1. ``CREATE EXTENSION IF NOT EXISTS vector`` 启用 pgvector 扩展；
    2. 按 ``settings.embedding_dim`` 创建 ``kb_chunk_vector`` 表（若不存在），
       embedding 列为 ``vector(dim)``；
    3. 创建 ``(tenant_id, space_id, doc_id)`` 联合索引（若不存在）；
    4. 提交事务。

    副作用：
        仅缓存成功的迁移，避免每次检索都执行需要排他锁的 ALTER TABLE。
    """
    dim = int(settings.embedding_dim)
    with _connect() as conn:
        with conn.cursor() as cur:
            cur.execute("CREATE EXTENSION IF NOT EXISTS vector")
            cur.execute(
                f"""
                CREATE TABLE IF NOT EXISTS kb_chunk_vector (
                    id BIGSERIAL PRIMARY KEY,
                    tenant_id VARCHAR(64) NOT NULL DEFAULT 'default',
                    space_id BIGINT NOT NULL,
                    doc_id BIGINT NOT NULL,
                    chunk_id BIGINT,
                    chunk_index INT NOT NULL DEFAULT 0,
                    content TEXT NOT NULL,
                    embedding vector({dim}),
                    managed_qa BOOLEAN NOT NULL DEFAULT FALSE,
                    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
                )
                """
            )
            # 现有表的历史切片未获受控使用授权，迁移时一律归为普通向量。
            cur.execute(
                "ALTER TABLE kb_chunk_vector ADD COLUMN IF NOT EXISTS "
                "managed_qa BOOLEAN NOT NULL DEFAULT FALSE"
            )
            cur.execute(
                "CREATE INDEX IF NOT EXISTS idx_kb_chunk_vector_space_doc "
                "ON kb_chunk_vector (tenant_id, space_id, doc_id)"
            )
        conn.commit()


def _vector_literal(vec: Sequence[float]) -> str:
    """将浮点向量格式化为 pgvector 字面量字符串，如 ``[0.12345678,...]``（保留 8 位小数）。"""
    return "[" + ",".join(f"{float(x):.8f}" for x in vec) + "]"


def delete_doc_vectors(tenant_id: str, doc_id: int) -> None:
    """删除指定租户下某文档的全部向量切片。

    参数：
        tenant_id: 租户标识。
        doc_id: 文档 ID。

    副作用：
        在 pgvector 中删除 ``kb_chunk_vector`` 对应行并提交事务。
    """
    with _connect() as conn:
        with conn.cursor() as cur:
            cur.execute(
                "DELETE FROM kb_chunk_vector WHERE tenant_id = %s AND doc_id = %s",
                (tenant_id, doc_id),
            )
        conn.commit()


def upsert_doc_vectors(
    tenant_id: str,
    space_id: int,
    doc_id: int,
    items: Iterable[Tuple[Optional[int], int, str, Sequence[float]]],
    *,
    managed_qa: bool = False,
) -> int:
    """整文档替换写入，保证重新索引幂等。

    参数：
        tenant_id: 租户标识。
        space_id: 知识空间 ID。
        doc_id: 文档 ID。
        items: 可迭代的切片元组，每项为
            ``(chunk_id, chunk_index, content, embedding)``。
        managed_qa: 仅受控服务经授权创建的向量标记为 true。

    返回：
        实际写入的切片行数。

    副作用：
        - 先调用 ``ensure_schema()`` 确保表结构存在；
        - 在同一事务中先删除该文档旧向量，再使用 ``execute_values`` 批量插入新向量
          （模板将最后一个参数显式转换为 ``vector`` 类型），最后提交事务。
    """
    ensure_schema()
    # 将每个切片转换为插入参数行，并将向量转成 pgvector 字面量
    rows = [
        (
            tenant_id,
            space_id,
            doc_id,
            chunk_id,
            chunk_index,
            content,
            managed_qa,
            _vector_literal(embedding),
        )
        for chunk_id, chunk_index, content, embedding in items
    ]
    with _connect() as conn:
        with conn.cursor() as cur:
            # 同文档切换模式也要移除旧切片，避免旧版本继续参与受控问答。
            cur.execute(
                "DELETE FROM kb_chunk_vector WHERE tenant_id = %s AND doc_id = %s",
                (tenant_id, doc_id),
            )
            if rows:
                # 批量插入，page_size=100 分页减少单次 SQL 体积
                psycopg2.extras.execute_values(
                    cur,
                    """
                    INSERT INTO kb_chunk_vector
                        (tenant_id, space_id, doc_id, chunk_id, chunk_index, content, managed_qa, embedding)
                    VALUES %s
                    """,
                    rows,
                    template="(%s, %s, %s, %s, %s, %s, %s, %s::vector)",
                    page_size=100,
                )
        conn.commit()
    return len(rows)


def search(
    tenant_id: str,
    query_embedding: Sequence[float],
    space_ids: Optional[Sequence[int]] = None,
    top_k: int = 5,
    threshold: float = 0.0,
    *,
    exact: bool = False,
    managed_qa: bool = False,
) -> List[Dict[str, Any]]:
    """在 pgvector 中执行向量相似度检索。

    相似度定义为余弦相似度 ``1 - (embedding <=> query)``，其中 ``<=>`` 为 pgvector
    的余弦距离操作符；结果按余弦距离升序（即相似度降序）排序。

    参数：
        tenant_id: 租户标识，用于数据隔离。
        query_embedding: 查询文本的向量表示。
        space_ids: 可选知识空间 ID 列表；非空时仅在这些空间内检索。
        top_k: 返回条数，内部会被限制在 1~50 之间。
        threshold: 相似度下限阈值，内部会被限制在 -1.0~1.0 之间。
        exact: 小型知识库直接对所有候选行按相似度排序，避免近似索引漏召。
        managed_qa: 受控向量和普通向量必须隔离检索。

    返回：
        命中列表，每项包含 ``chunk_id``、``doc_id``、``space_id``、``chunk_index``、
        ``content`` 与保留 4 位小数的 ``score``（余弦相似度）。

    异常：
        Exception: 数据库查询失败时记录日志并原样向上抛出。
    """
    ensure_schema()
    # 将查询向量转为 pgvector 字面量，SQL 中通过 ::vector 转换类型
    vec = _vector_literal(query_embedding)
    # 对 top_k 与 threshold 做边界保护，避免非法参数
    top_k = max(1, min(int(top_k), 50))
    threshold = max(-1.0, min(float(threshold), 1.0))
    sql = (
        "SELECT chunk_id, doc_id, space_id, chunk_index, content, "
        "1 - (embedding <=> %s::vector) AS score "
        "FROM kb_chunk_vector WHERE tenant_id = %s AND managed_qa = %s AND embedding IS NOT NULL "
    )
    params: List[Any] = [vec, tenant_id, managed_qa]
    # 按知识空间过滤（space_id = ANY(数组)）
    if space_ids:
        sql += "AND space_id = ANY(%s) "
        params.append(list(space_ids))
    # 相似度阈值过滤 + 按余弦距离升序排序 + Top-K 限制
    sql += "AND 1 - (embedding <=> %s::vector) >= %s "
    params.extend([vec, threshold])
    if exact:
        # score 是 1 - 余弦距离，按表达式排序不会走只扫描部分分区的 IVFFlat 索引。
        sql += "ORDER BY score DESC, id LIMIT %s"
    else:
        sql += "ORDER BY embedding <=> %s::vector LIMIT %s"
        params.append(vec)
    params.append(top_k)
    try:
        with _connect() as conn:
            # 使用 RealDictCursor 以便按列名读取结果
            with conn.cursor(cursor_factory=psycopg2.extras.RealDictCursor) as cur:
                cur.execute(sql, params)
                rows = cur.fetchall()
    except Exception as exc:  # noqa: BLE001
        logger.exception("pgvector search failed")
        raise
    results: List[Dict[str, Any]] = []
    for row in rows:
        results.append(
            {
                "chunk_id": row["chunk_id"],
                "doc_id": row["doc_id"],
                "space_id": row["space_id"],
                "chunk_index": row["chunk_index"],
                "content": row["content"],
                "score": round(float(row["score"]), 4),
            }
        )
    return results


def delete_space_vectors(tenant_id: str, space_id: int) -> None:
    """删除指定租户下某个知识空间的全部向量切片。

    参数：
        tenant_id: 租户标识。
        space_id: 知识空间 ID。

    副作用：
        在 pgvector 中删除 ``kb_chunk_vector`` 对应行并提交事务。
    """
    with _connect() as conn:
        with conn.cursor() as cur:
            cur.execute(
                "DELETE FROM kb_chunk_vector WHERE tenant_id = %s AND space_id = %s",
                (tenant_id, space_id),
            )
        conn.commit()


def stats(tenant_id: str) -> Dict[str, Any]:
    """统计指定租户的向量切片数与文档数。

    参数：
        tenant_id: 租户标识。

    返回：
        保留总量 chunks、docs，同时列出其中受控向量和文档的数量。
        查询失败时记录告警日志并返回 ``{"chunks": 0, "docs": 0, "error": 错误信息}``。
    """
    try:
        ensure_schema()
        with _connect() as conn:
            with conn.cursor() as cur:
                cur.execute(
                    "SELECT COUNT(*), COUNT(DISTINCT doc_id), "
                    "COUNT(*) FILTER (WHERE managed_qa), COUNT(DISTINCT doc_id) FILTER (WHERE managed_qa) "
                    "FROM kb_chunk_vector WHERE tenant_id = %s",
                    (tenant_id,),
                )
                row = cur.fetchone()
        return {
            "chunks": int(row[0] or 0), "docs": int(row[1] or 0),
            "managed_qa_chunks": int(row[2] or 0), "managed_qa_docs": int(row[3] or 0),
        }
    except Exception as exc:  # noqa: BLE001
        logger.warning("vector stats failed: %s", exc)
        return {"chunks": 0, "docs": 0, "managed_qa_chunks": 0, "managed_qa_docs": 0, "error": str(exc)}
