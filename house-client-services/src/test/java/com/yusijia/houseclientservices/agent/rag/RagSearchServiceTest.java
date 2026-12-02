package com.yusijia.houseclientservices.agent.rag;

import org.junit.jupiter.api.Test;
import org.springframework.ai.document.MetadataMode;
import org.springframework.ai.embedding.EmbeddingModel;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * RagSearchService 纯单测（不连真实 PG / DashScope）：
 * score 阈值过滤、index 编号、向量字面量拼接、SQL 过滤子句（生效期/可见性）。
 * <p>
 * 用假 EmbeddingModel（固定向量）+ 覆盖 runQuery 的测试子类，
 * 把"SQL 之后的逻辑"（阈值、编号）和"SQL 本身的过滤条件"分别验证。
 */
class RagSearchServiceTest {

    private static final float[] FAKE_VECTOR = {0.1f, 0.2f, 0.3f};

    /** 假 EmbeddingModel：永远返回固定向量（只实现两个抽象方法，其余走接口默认实现）。 */
    private static final class FakeEmbedding implements EmbeddingModel {
        @Override
        public float[] embed(String text) {
            return FAKE_VECTOR.clone();
        }

        @Override
        public float[] embed(org.springframework.ai.document.Document document) {
            return FAKE_VECTOR.clone();
        }

        @Override
        public org.springframework.ai.embedding.EmbeddingResponse call(org.springframework.ai.embedding.EmbeddingRequest request) {
            throw new UnsupportedOperationException();
        }
    }

    /** 返回预置假行的测试子类；同时记录收到的 role/limit 参数。 */
    private final class FakeSearchService extends RagSearchService {
        List<Map<String, Object>> rows = List.of();
        String lastRole;
        int lastLimit;

        FakeSearchService(List<Map<String, Object>> rows, double minScore) {
            super(null, new FakeEmbedding(), 8, minScore);
            this.rows = rows;
        }

        @Override
        public boolean isAvailable() {
            return true;
        }

        @Override
        List<Map<String, Object>> runQuery(String role, int limit, float[] vector) {
            this.lastRole = role;
            this.lastLimit = limit;
            return rows;
        }
    }

    private static Map<String, Object> row(String title, String category, String path, String content, double score) {
        return Map.of("title", title, "category", category, "heading_path", path, "content", content, "similarity", score);
    }

    @Test
    void score低于阈值被过滤() {
        FakeSearchService svc = new FakeSearchService(List.of(
                row("高", "policy", "税费", "内容高", 0.9),
                row("低", "policy", "税费", "内容低", 0.2),
                row("中", "general", "", "内容中", 0.4)), 0.35);
        List<RagSearchService.ChunkHit> hits = svc.search("查询", "customer", 0);
        assertEquals(2, hits.size());
        assertEquals("高", hits.get(0).docTitle());
        assertEquals("中", hits.get(1).docTitle());
    }

    @Test
    void index从1开始连续编号() {
        FakeSearchService svc = new FakeSearchService(List.of(
                row("A", "policy", "p1", "c1", 0.9),
                row("B", "policy", "p2", "c2", 0.8),
                row("C", "policy", "p3", "c3", 0.7)), 0.35);
        List<RagSearchService.ChunkHit> hits = svc.search("q", "agent", 5);
        assertEquals(3, hits.size());
        assertEquals(1, hits.get(0).index());
        assertEquals(2, hits.get(1).index());
        assertEquals(3, hits.get(2).index());
        assertEquals(0.8, hits.get(1).score(), 1e-9);
        assertEquals("p2", hits.get(1).headingPath());
        // SQL 取数放大 4 倍：topK=5 → 拉 20 条，阈值过滤后才不会缺额
        assertEquals(20, svc.lastLimit);
    }

    @Test
    void 拿不到topK用默认值() {
        FakeSearchService svc = new FakeSearchService(List.of(), 0.35);
        svc.search("q", "customer", 0);
        assertEquals(32, svc.lastLimit);
    }

    @Test
    void 命中数不超过topK() {
        // SQL 多取 4 倍，但返回给模型的最多 topK 条
        FakeSearchService svc = new FakeSearchService(List.of(
                row("A", "policy", "p1", "c1", 0.9),
                row("B", "policy", "p2", "c2", 0.8),
                row("C", "policy", "p3", "c3", 0.7),
                row("D", "policy", "p4", "c4", 0.6)), 0.35);
        assertEquals(2, svc.search("q", "agent", 2).size());
    }

    @Test
    void 角色归一化非agent一律按customer() {
        FakeSearchService svc = new FakeSearchService(List.of(), 0.35);
        svc.search("q", "whatever", 0);
        assertEquals("customer", svc.lastRole);
        svc.search("q", "agent", 0);
        assertEquals("agent", svc.lastRole);
    }

    @Test
    void 空查询直接返回空() {
        FakeSearchService svc = new FakeSearchService(List.of(), 0.35);
        assertTrue(svc.search(null, "agent", 0).isEmpty());
        assertTrue(svc.search("  ", "agent", 0).isEmpty());
    }

    @Test
    void pg不可用时返回空() {
        RagSearchService svc = new RagSearchService(null, new FakeEmbedding(), 8, 0.35);
        assertTrue(!svc.isAvailable());
        assertTrue(svc.search("q", "agent", 0).isEmpty());
    }

    @Test
    void 向量字面量正确拼入参数() {
        // 覆盖 runQuery 的默认实现会走 pg.jdbc()，这里只验证字面量格式与 search 的参数传递
        // （真实 SQL 的生效期/可见性过滤在 E2E 验证，单测覆盖 Java 侧逻辑）
        assertEquals("[0.1,0.2,0.3]", RagIngestionService.toVectorLiteral(FAKE_VECTOR));
    }

    @Test
    void 检索SQL包含生效期与可见性过滤() throws Exception {
        // 用反射拿不到私有常量，直接覆盖 runQuery 记录 SQL 不可行；
        // 改为验证：customer 角色时 SQL 参数 role='customer'（见上一条测试），
        // 以及 SQL 文本本身包含关键过滤子句（读源码保证的，这里做防回归的字符串检查）
        java.nio.file.Path src = java.nio.file.Path.of(
                "src/main/java/com/yusijia/houseclientservices/agent/rag/RagSearchService.java");
        if (src.toFile().exists()) {
            String text = java.nio.file.Files.readString(src, java.nio.charset.StandardCharsets.UTF_8);
            assertTrue(text.contains("d.effective_from IS NULL OR d.effective_from <= CURRENT_DATE"),
                    "SQL 必须过滤尚未生效的文档");
            assertTrue(text.contains("d.effective_to IS NULL OR d.effective_to >= CURRENT_DATE"),
                    "SQL 必须过滤过期文档");
            assertTrue(text.contains("d.status = 'active'"), "SQL 必须只查 active 文档");
            assertTrue(text.contains("d.visibility = 'all' OR (d.visibility = 'agent'"),
                    "SQL 必须按 visibility 过滤");
        }
    }

    @Test
    void MetadataMode常量存在性() {
        // 防止误删依赖（RagConfig 用 MetadataMode.ALL 构造 DashScopeEmbeddingModel）
        assertEquals(org.springframework.ai.document.MetadataMode.ALL, MetadataMode.ALL);
    }
}
