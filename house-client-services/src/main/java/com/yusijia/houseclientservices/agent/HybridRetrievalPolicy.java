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
 * <p>
 * <b>第一参数是"内部检索是否真的跑了"，不是"意图选择器是否选中 knowledge"。</b>
 * 早期版本只在选中 knowledge 技能时才做内部前置检索，结果是：问句不带"公司/我们"
 * 这类限定词时选择器会选 web-search，内部完全没查，直接拿外部网页回答内部可覆盖的问题
 * （实测"公积金租房提取额度上限是多少"被 66law/政府网顶替）。现在只要意图涉及
 * knowledge 或 web-search 都会先查内部，让本策略用<b>真实命中分数</b>裁决，而不是靠猜。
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
        /** 只查外部网页（内部查过但没有命中） */
        WEB_ONLY,
        /** 内部 + 外部都要：内部有命中但权威性不足，需要公开信息补齐 */
        HYBRID
    }

    /**
     * 内部弱命中时是否该补联网：内部查过、有命中，但最高分没到"够权威"阈值，
     * 而意图选择器又没选 web-search。
     * <p>
     * 这类问题内部资料沾边却答不全（实测"公积金贷款最高能贷多少钱"拿到贷款文档 0.72 分，
     * 文档里却刻意没有额度），旧逻辑判 KNOWLEDGE_ONLY 后只能答"内部资料未涵盖"。
     * 补联网走 HYBRID 才是正确形态：公开信息补缺口，提示词禁止它顶替公司口径。
     * <p>
     * 抽成静态方法是为了让调用方（AgentController）不必自己拼条件，也便于单测覆盖边界。
     */
    public static boolean needsWeakHitWebFallback(boolean internalChecked,
                                                  boolean knowledgeHasHit,
                                                  double knowledgeTopScore,
                                                  double sufficientScore) {
        return internalChecked && knowledgeHasHit && knowledgeTopScore < sufficientScore;
    }

    /**
     * 计算本轮检索决策。
     *
     * @param internalChecked   本轮是否执行了内部检索（前置检索开关为真且意图涉及知识库/联网）
     * @param knowledgeHasHit   内部检索是否有命中
     * @param knowledgeTopScore 内部检索最高分（无命中时传 0）
     * @param webSelected       意图选择器是否选中了 web-search 技能
     * @param sufficientScore   内部资料"足够权威"的分数阈值
     */
    public static Decision decide(boolean internalChecked,
                                  boolean knowledgeHasHit,
                                  double knowledgeTopScore,
                                  boolean webSelected,
                                  double sufficientScore) {
        boolean knowledgeSufficient = internalChecked
                && knowledgeHasHit
                && knowledgeTopScore >= sufficientScore;

        if (knowledgeSufficient) {
            // 内部资料够权威：即使 web 也被选中也跳过联网（省一次网络请求，且内部优先）
            return Decision.KNOWLEDGE_ONLY;
        }
        if (internalChecked && knowledgeHasHit) {
            // 内部有命中但权威性不足：有 web 需求就补公开信息
            return webSelected ? Decision.HYBRID : Decision.KNOWLEDGE_ONLY;
        }
        if (internalChecked && !knowledgeHasHit) {
            // 内部查过、没有资料：只剩外部这条路径
            return webSelected ? Decision.WEB_ONLY : Decision.KNOWLEDGE_ONLY;
        }
        if (webSelected) {
            return Decision.WEB_ONLY;
        }
        return Decision.NONE;
    }
}
