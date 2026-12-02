-- 首次启动（数据卷为空）时由 postgres 官方 entrypoint 执行。
-- 应用默认连接：agent_rag（RAG 向量库）、agent_memory（对话摘要库）。
-- 表结构不在这里建：RagSearchService 启动时自建 rag_document/rag_chunk，
-- chat_digest 由 MemoryConfig 建，业务库的表走 Flyway（V1~V8）。

CREATE DATABASE agent_rag;
CREATE DATABASE agent_memory;

\connect agent_rag
-- rag_chunk.embedding 是 vector(1024)，扩展必须在外层建表前就位。
-- 应用代码里没有 CREATE EXTENSION（生产库通常由 DBA 统一装），所以在这里补。
CREATE EXTENSION IF NOT EXISTS vector;
