package com.yusijia.houseclientservices.agent;

import com.yusijia.houseclientservices.agent.HybridRetrievalPolicy.Decision;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 混合检索决策纯函数测试：覆盖 knowledge / web 选中的全部组合，
 * 以及"内部资料是否够权威"这条分界线。
 */
class HybridRetrievalPolicyTest {

    private static final double SUFFICIENT = 0.55;

    @Test
    void 内部够权威时只走知识库_即使web也被选中() {
        assertEquals(Decision.KNOWLEDGE_ONLY,
                HybridRetrievalPolicy.decide(true, true, 0.82, true, SUFFICIENT));
    }

    @Test
    void 内部命中但分数不足_且web选中_走混合() {
        assertEquals(Decision.HYBRID,
                HybridRetrievalPolicy.decide(true, true, 0.40, true, SUFFICIENT));
    }

    @Test
    void 内部无命中_且web选中_走混合() {
        assertEquals(Decision.HYBRID,
                HybridRetrievalPolicy.decide(true, false, 0d, true, SUFFICIENT));
    }

    @Test
    void 内部无命中_且web未选中_仍走知识库路径由模型如实告知() {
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
    void 未选中knowledge时其命中分数不影响决策() {
        // knowledge 没选中，即便传了高分也不应判为 KNOWLEDGE_ONLY
        assertEquals(Decision.WEB_ONLY,
                HybridRetrievalPolicy.decide(false, true, 0.99, true, SUFFICIENT));
    }

    @Test
    void 分数恰好等于阈值视为够权威() {
        assertEquals(Decision.KNOWLEDGE_ONLY,
                HybridRetrievalPolicy.decide(true, true, SUFFICIENT, true, SUFFICIENT));
    }
}
