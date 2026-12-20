-- pgvector 扩展与知识切片向量表
CREATE EXTENSION IF NOT EXISTS vector;

CREATE TABLE IF NOT EXISTS kb_chunk_vector (
  id BIGSERIAL PRIMARY KEY,
  tenant_id VARCHAR(64) NOT NULL DEFAULT 'default',
  space_id BIGINT NOT NULL,
  doc_id BIGINT NOT NULL,
  chunk_id BIGINT,
  chunk_index INT NOT NULL DEFAULT 0,
  content TEXT NOT NULL,
  embedding vector(1536),
  created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX IF NOT EXISTS idx_kb_chunk_vector_space_doc
  ON kb_chunk_vector (tenant_id, space_id, doc_id);

CREATE INDEX IF NOT EXISTS idx_kb_chunk_vector_embedding
  ON kb_chunk_vector USING ivfflat (embedding vector_cosine_ops) WITH (lists = 100);
