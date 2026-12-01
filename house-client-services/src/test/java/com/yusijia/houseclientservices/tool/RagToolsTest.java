package com.yusijia.houseclientservices.tool;

import com.yusijia.houseclientservices.agent.rag.RagSearchService;
import com.yusijia.houseclientservices.agent.rag.RagSearchService.ChunkHit;
import com.yusijia.houseclientservices.security.UserContext;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ToolContext;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * RagTools.searchKnowledge 返回格式测试（不起 Spring、不连 PG）：
 * 库未就绪文案 / 空结果文案 / 正常编号格式 / 拿不到 user 时按 customer。
 */
class RagToolsTest {

    private static final String NOT_READY = "知识库暂未就绪，本问题无法基于知识库回答。";
    private static final String NO_RESULT = "知识库中未检索到相关内容。禁止编造答案，应直接告知客户暂无该资料并建议联系置业顾问。";

    private static final class FakeSearchService extends RagSearchService {
        boolean available;
        List<ChunkHit> hits;
        String lastRole;

        FakeSearchService(boolean available, List<ChunkHit> hits) {
            super(null, null, 8, 0.35);
            this.available = available;
            this.hits = hits;
        }

        @Override
        public boolean isAvailable() {
            return available;
        }

        @Override
        public List<ChunkHit> search(String query, String userRole, int topK) {
            this.lastRole = userRole;
            return hits;
        }
    }

    private static ToolContext contextWith(UserContext user) {
        Map<String, Object> ctx = new HashMap<>();
        if (user != null) {
            ctx.put(ToolExecutionContext.KEY, new ToolExecutionContext(user, "conv-test"));
        }
        return new ToolContext(ctx);
    }

    private static final UserContext CUSTOMER = new UserContext(1L, "customer1", UserContext.ROLE_CUSTOMER, "客户一");
    private static final UserContext AGENT = new UserContext(2L, "agent1", UserContext.ROLE_AGENT, "坐席一");

    @Test
    void 库未就绪返回固定文案() {
        RagTools tools = new RagTools(new FakeSearchService(false, List.of()));
        String out = tools.searchKnowledge("南京二手房增值税怎么算", contextWith(CUSTOMER));
        assertEquals(NOT_READY, out);
    }

    @Test
    void 无命中返回拒答文案() {
        RagTools tools = new RagTools(new FakeSearchService(true, List.of()));
        String out = tools.searchKnowledge("不存在的问题", contextWith(CUSTOMER));
        assertEquals(NO_RESULT, out);
    }

    @Test
    void 正常结果带编号与文档名() {
        RagTools tools = new RagTools(new FakeSearchService(true, List.of(
                new ChunkHit(1, "南京二手住宅税费指引", "policy", "税费/增值税", "满2年免征增值税……", 0.82),
                new ChunkHit(2, "契税优惠政策", "policy", "税费/契税", "首套90平以下1%……", 0.71))));
        String out = tools.searchKnowledge("南京二手房增值税怎么算", contextWith(CUSTOMER));
        assertTrue(out.startsWith("【知识库检索结果】"), out);
        assertTrue(out.contains("[1] 《南京二手住宅税费指引》 | 分类:policy | 路径:税费/增值税 | 相似度:0.82"), out);
        assertTrue(out.contains("满2年免征增值税……"), out);
        assertTrue(out.contains("[2] 《契税优惠政策》 | 分类:policy | 路径:税费/契税 | 相似度:0.71"), out);
        assertTrue(out.indexOf("[1] ") < out.indexOf("[2] "), "编号应按顺序出现");
    }

    @Test
    void 空标题路径显示占位() {
        RagTools tools = new RagTools(new FakeSearchService(true, List.of(
                new ChunkHit(1, "无标题文档", "general", "", "正文", 0.9))));
        String out = tools.searchKnowledge("q", contextWith(CUSTOMER));
        assertTrue(out.contains("路径:（无标题）"), out);
    }

    @Test
    void 拿不到用户时按customer处理() {
        FakeSearchService svc = new FakeSearchService(true, List.of());
        RagTools tools = new RagTools(svc);
        // 完全没有 ToolContext
        tools.searchKnowledge("q", null);
        assertEquals("customer", svc.lastRole);
        // ToolContext 为空 Map
        tools.searchKnowledge("q", contextWith(null));
        assertEquals("customer", svc.lastRole);
        // customer 用户
        tools.searchKnowledge("q", contextWith(CUSTOMER));
        assertEquals("customer", svc.lastRole);
        // agent 用户
        tools.searchKnowledge("q", contextWith(AGENT));
        assertEquals("agent", svc.lastRole);
    }

    // ==================== 前置检索路径（混合检索用） ====================

    @Test
    void 前置检索按登录用户决定角色_不依赖ToolContext() {
        FakeSearchService svc = new FakeSearchService(true, List.of());
        RagTools tools = new RagTools(svc);
        tools.retrieve("q", null);
        assertEquals("customer", svc.lastRole);
        tools.retrieve("q", AGENT);
        assertEquals("agent", svc.lastRole);
        tools.retrieve("q", CUSTOMER);
        assertEquals("customer", svc.lastRole);
    }

    @Test
    void 前置检索库未就绪返回空列表() {
        FakeSearchService svc = new FakeSearchService(false, List.of(
                new ChunkHit(1, "不该返回", "policy", "", "正文", 0.9)));
        RagTools tools = new RagTools(svc);
        assertTrue(tools.retrieve("q", CUSTOMER).isEmpty());
    }

    @Test
    void 前置检索命中原样返回_供调用方判断top1分数() {
        List<ChunkHit> hits = List.of(
                new ChunkHit(1, "南京二手住宅税费指引", "policy", "税费/增值税", "满2年免征增值税……", 0.82),
                new ChunkHit(2, "契税优惠政策", "policy", "税费/契税", "首套90平以下1%……", 0.71));
        RagTools tools = new RagTools(new FakeSearchService(true, hits));
        List<ChunkHit> out = tools.retrieve("南京二手房增值税怎么算", CUSTOMER);
        assertEquals(2, out.size());
        assertEquals(0.82, out.get(0).score());
    }

    @Test
    void 前置检索与工具路径的格式化输出一致() {
        List<ChunkHit> hits = List.of(
                new ChunkHit(1, "南京二手住宅税费指引", "policy", "税费/增值税", "满2年免征增值税……", 0.82));
        FakeSearchService svc = new FakeSearchService(true, hits);
        RagTools tools = new RagTools(svc);
        String viaTool = tools.searchKnowledge("q", contextWith(CUSTOMER));
        String viaPrefetch = tools.format(hits);
        assertEquals(viaTool, viaPrefetch, "两条路径的引用编号格式必须一致");
    }
}
