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
              id              BIGSERIAL PRIMARY KEY,
              title           TEXT        NOT NULL,
              category        TEXT        NOT NULL DEFAULT 'general',
              visibility      TEXT        NOT NULL DEFAULT 'all',
              effective_from  DATE,
              effective_to    DATE,
              content_hash    TEXT        NOT NULL,
              status          TEXT        NOT NULL DEFAULT 'active',
              source_filename TEXT,
              file_format     TEXT,
              file_size       BIGINT,
              chunk_count     INT         NOT NULL DEFAULT 0,
              warning         TEXT,
              error_message   TEXT,
              uploaded_by     TEXT,
              created_at      TIMESTAMP   NOT NULL DEFAULT now(),
              updated_at      TIMESTAMP   NOT NULL DEFAULT now(),
              UNIQUE (title, content_hash)
            )
            """;

    /**
     * 老库补列：上传入口引入的元数据（文件名/格式/大小/切片数/解析警告/失败原因/上传人）。
     * <p>
     * PG 的 {@code ADD COLUMN IF NOT EXISTS} 本身幂等，新库上执行等于空转。
     * 不用 Flyway 的理由与建表一致：RAG 是旁路库，DDL 建不出来只降级不阻塞启动。
     */
    private static final List<String> DDL_DOCUMENT_MIGRATIONS = List.of(
            "ALTER TABLE rag_document ADD COLUMN IF NOT EXISTS source_filename TEXT",
            "ALTER TABLE rag_document ADD COLUMN IF NOT EXISTS file_format TEXT",
            "ALTER TABLE rag_document ADD COLUMN IF NOT EXISTS file_size BIGINT",
            "ALTER TABLE rag_document ADD COLUMN IF NOT EXISTS chunk_count INT NOT NULL DEFAULT 0",
            "ALTER TABLE rag_document ADD COLUMN IF NOT EXISTS warning TEXT",
            "ALTER TABLE rag_document ADD COLUMN IF NOT EXISTS error_message TEXT",
            "ALTER TABLE rag_document ADD COLUMN IF NOT EXISTS uploaded_by TEXT"
    );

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

    /**
     * SQL 取数放大倍数。{@code LIMIT} 发生在相似度阈值过滤之前：只取 topK 条的话，
     * 被 {@code minScore} 筛掉的名额不会回补（传了 50 篇文档后 topK=8 可能只剩 3 条）。
     * 多取 4 倍再在 Java 侧截断，代价是一次多算几条余弦距离。
     */
    private static final int FETCH_MULTIPLIER = 4;

    /** 放大后的上限，防止 topK 被外部传成 1000 时一次拉回半张表 */
    private static final int MAX_FETCH = 200;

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
            for (String migration : DDL_DOCUMENT_MIGRATIONS) {
                pg.execute(migration);
            }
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
        int limit = Math.max(topK > 0 ? topK : defaultTopK, 1);
        int fetchLimit = Math.min(limit * FETCH_MULTIPLIER, MAX_FETCH);
        try {
            float[] vector = embeddingModel.embed(query);
            if (vector == null || vector.length == 0) {
                return List.of();
            }
            String role = "agent".equals(userRole) ? "agent" : "customer";
            List<Map<String, Object>> rows = runQuery(role, fetchLimit, vector);
            List<ChunkHit> hits = new ArrayList<>(Math.min(rows.size(), limit));
            for (Map<String, Object> row : rows) {
                if (hits.size() >= limit) {
                    // SQL 已按距离升序，Java 侧只做阈值过滤 + 截断，不再排序
                    break;
                }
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
     * <p>
     * {@code effective_from} 必须一起判：只判 {@code effective_to} 的话，
     * 提前录入的"下月生效"政策会被当成现行口径召回，这比漏检更危险。
     */
    List<Map<String, Object>> runQuery(String role, int limit, float[] vector) {
        return pg.jdbc().queryForList("""
                SELECT d.title, d.category, c.heading_path, c.content,
                       1 - (c.embedding <=> ?::vector) AS similarity
                FROM rag_chunk c
                JOIN rag_document d ON d.id = c.document_id
                WHERE d.status = 'active'
                  AND (d.effective_from IS NULL OR d.effective_from <= CURRENT_DATE)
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
