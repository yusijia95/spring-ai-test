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
            return "知识库暂未就绪，本问题无法基于知识库回答。";
        }
        List<RagSearchService.ChunkHit> hits = ragSearchService.search(query, role, 0);
        log.info("searchKnowledge query={}, role={}, hits={}", query, role, hits.size());
        if (hits.isEmpty()) {
            return "知识库中未检索到相关内容。禁止编造答案，应直接告知客户暂无该资料并建议联系置业顾问。";
        }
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
