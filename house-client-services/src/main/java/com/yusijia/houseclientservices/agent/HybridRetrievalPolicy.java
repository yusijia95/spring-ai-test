package com.yusijia.houseclientservices.agent;

/**
 * 混合检索决策：内部知识库（RAG）与联网检索（Web Search）如何搭配。
 * <p>
 * 为什么需要策略而不是让两个技能各查各的：两个 SKILL.md 的描述存在天然重叠（"政策""贷款"
 * 既是公司口径也可能是公开信息），模型可能同时选中两者。若不统一裁决，会出现
 * "内部已查到权威答案，还白白发一次联网请求"，或者反过来"内部没查到，却没人补公开信息"。
 * <p>
 * 纯函数：不依赖 Spring、不读配置、不访问网络，便于覆盖全部组合。
 * <p>
 * 决策优先级：<b>内部资料够权威就跳过联网</b>。理由是公司口径必须以内部资料为准，
 * 外部网页内容不能替代；只有内部资料不足（没命中或分数偏低）时才用公开信息补。
 */
public final class HybridRetrievalPolicy {

    private HybridRetrievalPolicy() {
    }

    /** 本轮检索动作 */
    public enum Decision {
        /** 不需要任何检索 */
        NONE,
        /** 只查内部知识库（资料足够权威，或只有内部这条路径） */
        KNOWLEDGE_ONLY,
        /** 只查外部网页 */
        WEB_ONLY,
        /** 内部 + 外部都要：内部有命中但权威性不足，需要公开信息补齐 */
        HYBRID
    }

    /**
     * 计算本轮检索决策。
     *
     * @param knowledgeSelected 意图选择器是否选中了 knowledge 技能
     * @param knowledgeHasHit   内部检索是否有命中
     * @param knowledgeTopScore 内部检索最高分（无命中时传 0）
     * @param webSelected       意图选择器是否选中了 web-search 技能
     * @param sufficientScore   内部资料"足够权威"的分数阈值
     */
    public static Decision decide(boolean knowledgeSelected,
                                  boolean knowledgeHasHit,
                                  double knowledgeTopScore,
                                  boolean webSelected,
                                  double sufficientScore) {
        boolean knowledgeSufficient = knowledgeSelected
                && knowledgeHasHit
                && knowledgeTopScore >= sufficientScore;

        if (knowledgeSufficient) {
            // 内部资料够权威：即使 web 也被选中也跳过联网（省一次网络请求，且内部优先）
            return Decision.KNOWLEDGE_ONLY;
        }
        if (knowledgeSelected && webSelected) {
            return Decision.HYBRID;
        }
        if (knowledgeSelected) {
            // 只有内部这条路径：即使没命中也要走内部流程，
            // 由模型如实告知"内部资料未涵盖"，禁止用外部信息替代公司口径
            return Decision.KNOWLEDGE_ONLY;
        }
        if (webSelected) {
            return Decision.WEB_ONLY;
        }
        return Decision.NONE;
    }
}
