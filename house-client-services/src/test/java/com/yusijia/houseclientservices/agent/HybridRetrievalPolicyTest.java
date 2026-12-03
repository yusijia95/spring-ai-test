package com.yusijia.houseclientservices.agent;

import com.yusijia.houseclientservices.agent.HybridRetrievalPolicy.Decision;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 混合检索决策纯函数测试：覆盖"内部检索是否执行 × 是否有命中 × 是否够权威 × 是否有 web 需求"
 * 的组合，以及本次修复的核心场景——只选中 web-search 时也要先查内部。
 * <p>
 * 第一参数是"内部检索是否真的跑了"，不是"是否选中 knowledge 技能"：
 * 早期实现只在选中 knowledge 时查内部，导致问句不带"公司/内部"限定词时被外部网页顶替。
 */
class HybridRetrievalPolicyTest {

    private static final double SUFFICIENT = 0.55;

    @Test
    void 内部够权威时只走知识库_即使只选中了web() {
        // 修复的核心场景：选择器判给 web-search，但内部文档分数很高 → 不能联网
        assertEquals(Decision.KNOWLEDGE_ONLY,
                HybridRetrievalPolicy.decide(true, true, 0.82, true, SUFFICIENT));
    }

    @Test
    void 内部命中但分数不足_且web选中_走混合() {
        assertEquals(Decision.HYBRID,
                HybridRetrievalPolicy.decide(true, true, 0.40, true, SUFFICIENT));
    }

    @Test
    void 内部命中但分数不足_且无web需求_只走知识库() {
        assertEquals(Decision.KNOWLEDGE_ONLY,
                HybridRetrievalPolicy.decide(true, true, 0.40, false, SUFFICIENT));
    }

    @Test
    void 内部查过但没有命中_且web选中_只走联网() {
        assertEquals(Decision.WEB_ONLY,
                HybridRetrievalPolicy.decide(true, false, 0d, true, SUFFICIENT));
    }

    @Test
    void 内部查过但没有命中_且web未选中_仍走知识库路径由模型如实告知() {
        // 公司口径问题不能用外部信息替代，所以不升级成 HYBRID
        assertEquals(Decision.KNOWLEDGE_ONLY,
                HybridRetrievalPolicy.decide(true, false, 0d, false, SUFFICIENT));
    }

    @Test
    void 只选中web时走联网() {
        assertEquals(Decision.WEB_ONLY,
                HybridRetrievalPolicy.decide(false, false, 0d, true, SUFFICIENT));
    }

    @Test
    void 都没选中时不检索() {
        assertEquals(Decision.NONE,
                HybridRetrievalPolicy.decide(false, false, 0d, false, SUFFICIENT));
    }

    @Test
    void 未做内部检索时命中分数不参与决策() {
        // 前置检索关掉的情况下，即使有陈旧的高分也不能判成 KNOWLEDGE_ONLY
        assertEquals(Decision.WEB_ONLY,
                HybridRetrievalPolicy.decide(false, true, 0.99, true, SUFFICIENT));
        assertEquals(Decision.NONE,
                HybridRetrievalPolicy.decide(false, true, 0.99, false, SUFFICIENT));
    }

    @Test
    void 分数恰好等于阈值视为够权威() {
        assertEquals(Decision.KNOWLEDGE_ONLY,
                HybridRetrievalPolicy.decide(true, true, SUFFICIENT, true, SUFFICIENT));
    }

    // ==================== 弱命中兜底 ====================

    @Test
    void 弱命中且未选联网时需要兜底补联网() {
        assertTrue(HybridRetrievalPolicy.needsWeakHitWebFallback(true, true, 0.40, SUFFICIENT));
    }

    @Test
    void 够权威的命中不需要兜底() {
        assertFalse(HybridRetrievalPolicy.needsWeakHitWebFallback(true, true, 0.82, SUFFICIENT));
        // 恰好等于阈值同样不兜底
        assertFalse(HybridRetrievalPolicy.needsWeakHitWebFallback(true, true, SUFFICIENT, SUFFICIENT));
    }

    @Test
    void 没命中或没查内部都不兜底() {
        assertFalse(HybridRetrievalPolicy.needsWeakHitWebFallback(true, false, 0d, SUFFICIENT));
        assertFalse(HybridRetrievalPolicy.needsWeakHitWebFallback(false, true, 0.40, SUFFICIENT));
    }

    @Test
    void 兜底后走混合检索_保留内部资料同时补联网() {
        // 兜底的最终目的：decision 从 KNOWLEDGE_ONLY 变成 HYBRID
        boolean fallback = HybridRetrievalPolicy.needsWeakHitWebFallback(true, true, 0.40, SUFFICIENT);
        assertTrue(fallback);
        assertEquals(Decision.HYBRID,
                HybridRetrievalPolicy.decide(true, true, 0.40, fallback, SUFFICIENT));
    }
}
