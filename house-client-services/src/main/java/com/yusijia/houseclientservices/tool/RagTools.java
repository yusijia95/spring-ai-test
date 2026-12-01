package com.yusijia.houseclientservices.tool;

import com.yusijia.houseclientservices.agent.rag.RagSearchService;
import com.yusijia.houseclientservices.security.UserContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 知识库检索工具（RAG）。
 * <p>
 * 政策/税费/优惠/贷款/物业规则等"公司口径"类问题必须走这里，禁止模型凭记忆回答。
 * 返回带 [1][2] 编号的片段，模型在答案末尾引用编号（引用回填的依据）。
 * <p>
 * 降级策略：知识库未就绪/检索异常/无命中都返回**给模型看的文案**而不是抛异常——
 * 工具返回的异常会让客户拿到报错，而文案还能被模型转述成"暂无该资料"。
 */
@Component
public class RagTools {

    private static final Logger log = LoggerFactory.getLogger(RagTools.class);

    /** 给模型看的降级文案：不抛异常，让模型能转述成"暂无该资料" */
    private static final String NOT_READY = "知识库暂未就绪，本问题无法基于知识库回答。";
    private static final String NO_RESULT = "知识库中未检索到相关内容。禁止编造答案，应直接告知客户暂无该资料并建议联系置业顾问。";

    private final RagSearchService ragSearchService;

    public RagTools(RagSearchService ragSearchService) {
        this.ragSearchService = ragSearchService;
    }

    @Tool(description = "检索公司知识库（楼盘政策、税费规则、优惠活动、贷款政策、物业/交房规则等内部资料）。"
            + "回答政策/税费/价格口径类问题前必须先调用本工具，禁止凭记忆回答。")
    public String searchKnowledge(
            @ToolParam(description = "检索问题，用客户原话或提炼后的关键问题，如\"南京二手房增值税怎么算\"") String query,
            ToolContext toolContext) {
        String role = resolveRole(toolContext);
        if (!ragSearchService.isAvailable()) {
            return NOT_READY;
        }
        List<RagSearchService.ChunkHit> hits = ragSearchService.search(query, role, 0);
        log.info("searchKnowledge query={}, role={}, hits={}", query, role, hits.size());
        if (hits.isEmpty()) {
            return NO_RESULT;
        }
        return format(hits);
    }

    /**
     * 系统主导的前置检索入口（混合检索用）：不依赖 {@link ToolContext}，角色由登录用户决定。
     * <p>
     * 与 {@link #searchKnowledge(String, ToolContext)} 的分工：这个方法是"系统主导"的路径，
     * 检索结果由调用方拼进 prompt，回答那一轮不再给模型 searchKnowledge 工具；
     * {@code searchKnowledge} 保留为模型自主调用的路径（前置检索未命中时仍会下发）。
     *
     * @return 命中片段（按相似度降序）；库未就绪或异常时返回空列表，由调用方决定怎么表达
     */
    public List<RagSearchService.ChunkHit> retrieve(String query, UserContext user) {
        if (!ragSearchService.isAvailable()) {
            return List.of();
        }
        String role = user != null && user.isAgent() ? "agent" : "customer";
        List<RagSearchService.ChunkHit> hits = ragSearchService.search(query, role, 0);
        log.info("retrieve(prefetch) query={}, role={}, hits={}", query, role, hits.size());
        return hits == null ? List.of() : hits;
    }

    /**
     * 把命中片段格式化成给模型看的文本（带 [1][2] 编号，供引用回填）。
     * 工具路径与前置检索路径共用，保证两条路的引用编号语义一致。
     */
    public String format(List<RagSearchService.ChunkHit> hits) {
        StringBuilder sb = new StringBuilder("【知识库检索结果】\n");
        for (RagSearchService.ChunkHit hit : hits) {
            sb.append('[').append(hit.index()).append("] ")
                    .append('《').append(hit.docTitle()).append("》")
                    .append(" | 分类:").append(hit.category())
                    .append(" | 路径:").append(hit.headingPath().isEmpty() ? "（无标题）" : hit.headingPath())
                    .append(" | 相似度:").append(String.format("%.2f", hit.score()))
                    .append('\n')
                    .append(hit.content())
                    .append("\n\n");
        }
        return sb.toString().trim();
    }

    private String resolveRole(ToolContext toolContext) {
        ToolExecutionContext exec = ToolExecutionContext.of(toolContext);
        UserContext user = exec != null ? exec.user() : null;
        // 拿不到用户时按 customer 处理（最严：只能看到 visibility='all' 的文档）
        return user != null && user.isAgent() ? "agent" : "customer";
    }
}
