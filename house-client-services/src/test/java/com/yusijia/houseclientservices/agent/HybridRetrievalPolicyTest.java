package com.yusijia.houseclientservices.agent;

import com.yusijia.houseclientservices.agent.HybridRetrievalPolicy.Decision;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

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
}
