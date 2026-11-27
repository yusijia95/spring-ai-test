package com.yusijia.houseclientservices.agent.rag;

import com.yusijia.houseclientservices.db.PostgresDataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.embedding.EmbeddingModel;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * RAG 检索：向量召回 + 生效期/可见性过滤 + 余弦相似度排序。
 * <p>
 * 过滤条件直接进 SQL（而不是查回来再过滤）：
 * <ul>
 *   <li>{@code status='active'}：archived 版本不参与检索</li>
 *   <li>{@code effective_to}：过期文档不参与检索（政策/税费类文档带生效期）</li>
 *   <li>{@code visibility}：'agent' 文档只对坐席可见，客户永远查不到</li>
 * </ul>
 * 旁路能力：PG 不可用时返回空 List，调用方返回"知识库未就绪"文案。
 */
public class RagSearchService {

    private static final Logger log = LoggerFactory.getLogger(RagSearchService.class);

    private static final String DDL_DOCUMENT = """
            CREATE TABLE IF NOT EXISTS rag_document (
              id             BIGSERIAL PRIMARY KEY,
              title          TEXT        NOT NULL,
              category       TEXT        NOT NULL DEFAULT 'general',
              visibility     TEXT        NOT NULL DEFAULT 'all',
              effective_from DATE,
              effective_to   DATE,
              content_hash   TEXT        NOT NULL,
              status         TEXT        NOT NULL DEFAULT 'active',
              created_at     TIMESTAMP   NOT NULL DEFAULT now(),
              updated_at     TIMESTAMP   NOT NULL DEFAULT now(),
              UNIQUE (title, content_hash)
            )
            """;

    private static final String DDL_CHUNK = """
            CREATE TABLE IF NOT EXISTS rag_chunk (
              id           BIGSERIAL PRIMARY KEY,
              document_id  BIGINT      NOT NULL REFERENCES rag_document(id) ON DELETE CASCADE,
              chunk_no     INT         NOT NULL,
              heading_path TEXT        NOT NULL DEFAULT '',
              content      TEXT        NOT NULL,
              embedding    vector(1024) NOT NULL,
              created_at   TIMESTAMP   NOT NULL DEFAULT now(),
              UNIQUE (document_id, chunk_no)
            )
            """;

    private static final String DDL_VECTOR_INDEX = """
            CREATE INDEX IF NOT EXISTS rag_chunk_embedding_idx
            ON rag_chunk USING ivfflat (embedding vector_cosine_ops)
            """;

    private final PostgresDataSource pg;
    private final EmbeddingModel embeddingModel;
    private final int defaultTopK;
    private final double minScore;

    public RagSearchService(PostgresDataSource pg, EmbeddingModel embeddingModel,
                            int defaultTopK, double minScore) {
        this.pg = pg;
        this.embeddingModel = embeddingModel;
        this.defaultTopK = defaultTopK;
        this.minScore = minScore;
        if (pg != null) {
            pg.execute(DDL_DOCUMENT);
            pg.execute(DDL_CHUNK);
            // ivfflat 空表上建索引可能报参数错误，失败只降级（顺序扫描也能查，数据量小）
            try {
                pg.execute(DDL_VECTOR_INDEX);
            } catch (RuntimeException e) {
                log.warn("RAG 向量索引创建失败（退化为顺序扫描）: {}", e.getMessage());
            }
        }
        if (pg != null && pg.isAvailable()) {
            log.info("RAG 知识库已就绪: pool={}", pg.poolName());
        }
    }

    public boolean isAvailable() {
        return pg != null && pg.isAvailable();
    }

    /**
     * 检索。
     *
     * @param query    用户问题（会被 embed 成向量，不直接进 SQL）
     * @param userRole "customer" / "agent"；agent 可见 visibility='agent' 的文档
     * @param topK     召回条数（<=0 用默认值）
     * @return 按相似度降序的命中列表；库不可用/无命中时为空
     */
    public List<ChunkHit> search(String query, String userRole, int topK) {
        if (!isAvailable() || query == null || query.isBlank()) {
            return List.of();
        }
        int limit = topK > 0 ? topK : defaultTopK;
        try {
            float[] vector = embeddingModel.embed(query);
            if (vector == null || vector.length == 0) {
                return List.of();
            }
            String role = "agent".equals(userRole) ? "agent" : "customer";
            List<Map<String, Object>> rows = runQuery(role, limit, vector);
            List<ChunkHit> hits = new ArrayList<>(rows.size());
            for (Map<String, Object> row : rows) {
                double score = ((Number) row.get("similarity")).doubleValue();
                if (score < minScore) {
                    continue;
                }
                hits.add(new ChunkHit(hits.size() + 1,
                        String.valueOf(row.get("title")),
                        String.valueOf(row.get("category")),
                        String.valueOf(row.get("heading_path")),
                        String.valueOf(row.get("content")),
                        score));
            }
            return hits;
        } catch (RuntimeException e) {
            log.warn("RAG 检索失败: {}", e.getMessage());
            return List.of();
        }
    }

    /**
     * 执行检索 SQL + 行映射。抽成包级可见方法是为了单测：
     * 测试子类覆盖它，用假数据验证 score 阈值过滤与 index 编号，不连真实 PG。
     * 生效期 / 可见性过滤全部在 SQL 里（WHERE 子句），不在 Java 里补刀。
     */
    List<Map<String, Object>> runQuery(String role, int limit, float[] vector) {
        return pg.jdbc().queryForList("""
                SELECT d.title, d.category, c.heading_path, c.content,
                       1 - (c.embedding <=> ?::vector) AS similarity
                FROM rag_chunk c
                JOIN rag_document d ON d.id = c.document_id
                WHERE d.status = 'active'
                  AND (d.effective_to IS NULL OR d.effective_to >= CURRENT_DATE)
                  AND (d.visibility = 'all' OR (d.visibility = 'agent' AND ? = 'agent'))
                ORDER BY c.embedding <=> ?::vector
                LIMIT ?
                """, RagIngestionService.toVectorLiteral(vector), role,
                RagIngestionService.toVectorLiteral(vector), limit);
    }

    /**
     * 一条命中。index 从 1 开始，给答案里的引用编号用。
     */
    public record ChunkHit(int index, String docTitle, String category,
                           String headingPath, String content, double score) {
    }
}
