package com.yusijia.houseclientservices.controller;

import com.yusijia.houseclientservices.agent.AgentPrompts;
import com.yusijia.houseclientservices.agent.HybridRetrievalPolicy;
import com.yusijia.houseclientservices.agent.RetrievalPlanner;
import com.yusijia.houseclientservices.agent.Skill;
import com.yusijia.houseclientservices.agent.SkillCatalog;
import com.yusijia.houseclientservices.agent.SkillSelector;
import com.yusijia.houseclientservices.agent.ToolRegistry;
import com.yusijia.houseclientservices.agent.memory.AgentChatMemory;
import com.yusijia.houseclientservices.agent.memory.UserProfileStore;
import com.yusijia.houseclientservices.agent.rag.RagSearchService;
import com.yusijia.houseclientservices.controller.dto.ChatRequest;
import com.yusijia.houseclientservices.security.Authorization;
import com.yusijia.houseclientservices.security.PermissionPoints;
import com.yusijia.houseclientservices.security.UserContext;
import com.yusijia.houseclientservices.service.AgentAuditService;
import com.yusijia.houseclientservices.service.ConversationService;
import jakarta.servlet.http.HttpServletRequest;
import com.yusijia.houseclientservices.tool.ProjectTools;
import com.yusijia.houseclientservices.tool.RagTools;
import com.yusijia.houseclientservices.tool.SessionStateTools;
import com.yusijia.houseclientservices.tool.ToolExecutionContext;
import com.yusijia.houseclientservices.tool.WebSearchTools;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

@RestController
@RequestMapping("/api/agent")
public class AgentController {

    private static final Logger log = LoggerFactory.getLogger(AgentController.class);

    private final ChatClient houseServiceChatClient;
    private final ProjectTools projectTools;
    private final WebSearchTools webSearchTools;
    private final RagTools ragTools;
    private final SkillSelector skillSelector;
    private final SkillCatalog skillCatalog;
    private final RetrievalPlanner retrievalPlanner;
    private final ToolRegistry toolRegistry;
    private final AgentChatMemory agentChatMemory;
    private final SessionStateTools sessionStateTools;
    private final ConversationService conversationService;
    private final AgentAuditService agentAuditService;
    private final UserProfileStore userProfileStore;
    private final String chatModel;
    /** RAG 是否走系统主导的前置检索（关掉则退回"模型自己调 searchKnowledge"） */
    private final boolean ragPrefetchEnabled;
    /** 内部资料"足够权威"的分数阈值：达到就不再追加联网检索 */
    private final double hybridSufficientScore;
    /** 内部弱命中（有命中但未达权威阈值）且选择器没选联网时，是否补联网检索 */
    private final boolean weakHitFetchWeb;

    public AgentController(@Qualifier("houseServiceChatClient") ChatClient houseServiceChatClient,
                           ProjectTools projectTools,
                           WebSearchTools webSearchTools,
                           RagTools ragTools,
                           SkillSelector skillSelector,
                           SkillCatalog skillCatalog,
                           RetrievalPlanner retrievalPlanner,
                           ToolRegistry toolRegistry,
                           AgentChatMemory agentChatMemory,
                           SessionStateTools sessionStateTools,
                           ConversationService conversationService,
                           AgentAuditService agentAuditService,
                           UserProfileStore userProfileStore,
                           @Value("${agent.chat.model:qwen-max}") String chatModel,
                           @Value("${agent.rag.prefetch.enabled:true}") boolean ragPrefetchEnabled,
                           @Value("${agent.rag.search.hybrid-sufficient-score:0.75}") double hybridSufficientScore,
                           @Value("${agent.rag.search.weak-hit-fetch-web:true}") boolean weakHitFetchWeb) {
        this.houseServiceChatClient = houseServiceChatClient;
        this.projectTools = projectTools;
        this.webSearchTools = webSearchTools;
        this.ragTools = ragTools;
        this.skillSelector = skillSelector;
        this.skillCatalog = skillCatalog;
        this.retrievalPlanner = retrievalPlanner;
        this.toolRegistry = toolRegistry;
        this.agentChatMemory = agentChatMemory;
        this.sessionStateTools = sessionStateTools;
        this.conversationService = conversationService;
        this.agentAuditService = agentAuditService;
        this.userProfileStore = userProfileStore;
        this.chatModel = chatModel;
        this.ragPrefetchEnabled = ragPrefetchEnabled;
        this.hybridSufficientScore = hybridSufficientScore;
        this.weakHitFetchWeb = weakHitFetchWeb;
    }

    @PostMapping(value = "/chat", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<String> chat(@RequestBody ChatRequest request, HttpServletRequest http) {
        long startTime = System.currentTimeMillis();
        if (request == null || !StringUtils.hasText(request.message())) {
            return Flux.just("请输入要办理的事项。");
        }
        // P0-1：先鉴权（未登录/无权限抛 AccessDeniedException -> 403），再做会话归属校验。
        UserContext user = Authorization.requirePermission(http, PermissionPoints.CHAT_USE);
        // 归属校验：前端传了 conversationId 就校验归当前用户；没传则新建一条归当前用户的会话，
        // 返回权威 id。多实例 + LB 下这道校验防止 A 客户拿 B 客户的 conversationId 读到 B 的记忆。
        String conversationId = conversationService.getOrCreate(user, request.conversationId());
        if (!StringUtils.hasText(request.conversationId())) {
            log.info("agent chat: 请求未带 conversationId，已新建会话 id={} userId={}", conversationId, user.userId());
        }
        // 首轮补标题（幂等：已有标题不覆盖）。前端会话列表优先展示 title，没有才退回相对时间。
        conversationService.ensureTitle(user, conversationId, request.message());

        // A2：把 userId 编码进 conversationId（复合键 userId:cid），
        // 随 ChatMemory.CONVERSATION_ID 参数传入 advisor，Redis key 自动带 userId 命名空间。
        // 不用实例字段（volatile / ConcurrentHashMap）：singleton Bean 并发下要么互相覆盖、要么无 TTL OOM。
        String scopedConversationId = user.userId() + ":" + conversationId;

        // 请求前软检查：窗口超字符预算时同步压缩一次，防止连续快速对话在两轮定时任务之间
        // 把上下文撑爆。不超预算时只读一次窗口（LRANGE），开销极小；抢不到锁就跳过，不阻塞本轮。
        agentChatMemory.compact(scopedConversationId);

        // 按选中的技能拼装提示词与工具：没被选中的技能不下发，避免上下文和工具槽位被稀释
        // userId 传入用于灰度路由（同一技能多版本并存时按 userId 决定走哪个版本）
        List<Skill> skills = skillSelector.select(conversationId, request.message(),
                String.valueOf(user.userId()));

        // ===== 混合检索（内部 RAG + 外部联网）=====
        // 两块资料必须分开承载：外部网页是不可信数据（要 untrusted 包装 + 熔断写工具），
        // 内部知识库是本公司文档（不需要不可信标记，也绝不能触发写工具熔断）。
        boolean knowledgeSelected = skills.stream().anyMatch(skill -> "knowledge".equals(skill.name()));
        boolean webSelected = skills.stream().anyMatch(skill -> "web-search".equals(skill.name()));

        // ① 内部知识库前置检索（系统主导）
        // 只要意图涉及知识库<b>或联网</b>就先查内部：选择器把"公积金租房提取额度"这类问题
        // 判给 web-search 时，若跳过内部检索，就会直接拿外部网页回答内部文档已覆盖的口径。
        // 代价是联网类问句多一次 embedding（~100ms），换来的是"内部优先"真正生效。
        boolean internalChecked = ragPrefetchEnabled && (knowledgeSelected || webSelected);
        String knowledge = null;
        double knowledgeTop = 0d;
        if (internalChecked) {
            List<RagSearchService.ChunkHit> hits = ragTools.retrieve(request.message(), user);
            if (!hits.isEmpty()) {
                knowledge = ragTools.format(hits);
                knowledgeTop = hits.get(0).score();
            }
            log.info("agent chat: RAG 前置检索 hits={}, top={}", hits.size(), knowledgeTop);
        }

        // ①.5 弱命中兜底：内部有命中但没到"够权威"阈值，且选择器没选联网时，把 web-search 技能补回来。
        // 为什么要补：选择器对"公积金贷款最高能贷多少钱"这类问题只选 knowledge，内部却只有
        // 0.72 的弱命中（贷款文档刻意不含额度），旧逻辑判 KNOWLEDGE_ONLY 后模型只能答"内部资料未涵盖"。
        // 补上联网后走 HYBRID，公开信息用于补缺口；提示词已限制"外部不得顶替公司口径"。
        List<Skill> turnSkills = skills;
        boolean webNeeded = webSelected;
        if (weakHitFetchWeb && !webSelected
                && HybridRetrievalPolicy.needsWeakHitWebFallback(
                        internalChecked, knowledge != null, knowledgeTop, hybridSufficientScore)) {
            List<Skill> webSkills = skillCatalog.byNames(List.of("web-search"), String.valueOf(user.userId()));
            if (!webSkills.isEmpty()) {
                turnSkills = new ArrayList<>(skills);
                turnSkills.addAll(webSkills);
                webNeeded = true;
                log.info("agent chat: 内部弱命中 top={} < 阈值 {}，补联网技能补缺", knowledgeTop, hybridSufficientScore);
            }
        }

        // ② 决策：内部够权威就跳过联网；内部不足且有 web 需求时补公开信息
        HybridRetrievalPolicy.Decision decision = HybridRetrievalPolicy.decide(
                internalChecked, knowledge != null, knowledgeTop, webNeeded, hybridSufficientScore);

        // ③ 外部联网前置检索（系统主导）
        String retrieval = null;
        if (decision == HybridRetrievalPolicy.Decision.WEB_ONLY
                || decision == HybridRetrievalPolicy.Decision.HYBRID) {
            List<String> queries = retrievalPlanner.plan(request.message());
            if (queries.isEmpty()) {
                // 规划器把"本系统业务"判成不需要联网时返回空数组。但这里的 decision 已经是
                // WEB_ONLY/HYBRID——策略明确要补外部信息，空数组不能再等于"别查了"，否则弱命中
                // 场景会退化成模型自己决定要不要调工具（实测它直接答"内部资料未涵盖"）。
                // 兜底用原问题查一次：只多一次搜索调用，换来"要联网就一定查了"的下界。
                queries = List.of(request.message().trim());
                log.info("agent chat: 检索规划为空，改为原问题兜底联网");
            }
            retrieval = webSearchTools.searchMany(request.message(), queries);
            log.info("agent chat: 检索规划 queries={}", queries);
        }
        log.info("agent chat: 混合检索决策={} knowledgeHit={} webRetrieval={}",
                decision, knowledge != null, retrieval != null);

        // 顺序：硬约束 + 技能流程 → 会话事实 → 更早对话摘要。
        // 状态与摘要都在技能之后：事实优先于流程说明里的默认行为。
        // 检索结果不进这里：它是外部不可信文本，进 system 就等于拿到最高指令位。
        String systemPrompt = AgentPrompts.compose(turnSkills, user);
        Map<String, String> sessionState = sessionStateTools.snapshot(String.valueOf(user.userId()), conversationId);
        String sessionBlock = AgentPrompts.sessionBlock(sessionState);
        if (!sessionBlock.isEmpty()) {
            systemPrompt = systemPrompt + "\n" + sessionBlock;
        }
        // L3 用户画像：跨会话的长期偏好，每轮注入 system prompt
        Map<String, String> userProfile = userProfileStore.get(String.valueOf(user.userId()));
        String profileBlock = AgentPrompts.profileBlock(userProfile);
        if (!profileBlock.isEmpty()) {
            systemPrompt = systemPrompt + "\n" + profileBlock;
        }
        String digestBlock = AgentPrompts.digestBlock(agentChatMemory.digest(conversationId));
        if (!digestBlock.isEmpty()) {
            systemPrompt = systemPrompt + "\n" + digestBlock;
        }
        // 检索正文搬去 user 消息后，system 只补纯格式约束（不含正文，安全）
        if (knowledge != null) {
            // 内部够权威（KNOWLEDGE_ONLY）时明确禁止再联网；HYBRID 才允许用外部补缺口
            systemPrompt = systemPrompt + "\n"
                    + AgentPrompts.knowledgeFormatBlock(decision == HybridRetrievalPolicy.Decision.HYBRID);
        }
        if (retrieval != null && !retrieval.isBlank()) {
            systemPrompt = systemPrompt + "\n" + AgentPrompts.retrievalFormatBlock();
        }

        List<ToolCallback> toolCallbacks = toolRegistry.forSkills(turnSkills, user);
        // 前置检索成功就把对应工具摘掉，收回模型"要不要再查"的决策权。
        // 注意 searchKnowledge 只在有命中时摘：未命中要留给模型换 query 再试一次。
        if (knowledge != null) {
            toolCallbacks = toolCallbacks.stream()
                    .filter(callback -> !"searchKnowledge".equals(callback.getToolDefinition().name()))
                    .toList();
        }
        if (retrieval != null && !retrieval.isBlank()) {
            toolCallbacks = toolCallbacks.stream()
                    .filter(callback -> !"webSearch".equals(callback.getToolDefinition().name()))
                    .toList();
        }
        // 内部资料够权威时把联网工具也摘掉：策略已判 KNOWLEDGE_ONLY，留着工具只会有两种结果——
        // 模型照规矩不调（白占一个工具槽位），或者不照规矩调（外部信息顶替内部口径）
        if (knowledge != null && decision == HybridRetrievalPolicy.Decision.KNOWLEDGE_ONLY) {
            toolCallbacks = toolCallbacks.stream()
                    .filter(callback -> !"webSearch".equals(callback.getToolDefinition().name()))
                    .toList();
        }
        log.info("agent chat: conversationId={}, skills={}, tools={}",
                conversationId,
                turnSkills.stream().map(Skill::name).collect(Collectors.toList()),
                toolCallbacks.stream().map(callback -> callback.getToolDefinition().name()).toList());

        // 本轮工具上下文：登录用户、会话 ID、外部内容标记、工具事实全部装在这里，
        // 由 prompt().toolContext(...) 显式随请求下传，不依赖线程（ThreadLocal 在流式/并行下会静默失效）。
        ToolExecutionContext exec = new ToolExecutionContext(user, conversationId);
        if (retrieval != null && !retrieval.isBlank()) {
            // 本轮读了外部网页正文：写工具在 ToolRegistry 里按此标记熔断
            exec.markExternalContentSeen();
        }
        List<String> toolNames = toolCallbacks.stream()
                .map(cb -> cb.getToolDefinition().name()).toList();
        boolean hasRetrieval = retrieval != null && !retrieval.isBlank();
        Map<String, Object> toolContext = Map.of(ToolExecutionContext.KEY, exec);

        // 本轮没有业务工具（纯问答 / 检索结果已由系统注入）时走真流式：
        // 不需要"漏答补齐"和"认购防幻觉"这类对全文的校验，逐字返回体验更好。
        if (toolCallbacks.isEmpty()) {
            Flux<String> flux = withUserMessages(houseServiceChatClient.prompt(), systemPrompt, knowledge, retrieval, request.message())
                    .advisors(advisor -> advisor.param(ChatMemory.CONVERSATION_ID, scopedConversationId))
                    .toolContext(toolContext)
                    .stream()
                    .content()
                    .transform(this::stripLeadingNoise)
                    .switchIfEmpty(Flux.just("抱歉，未能处理您的请求，请您重新描述。"));
            return attachSummary(flux, user, conversationId, skills, toolNames, hasRetrieval, exec, startTime);
        }
        String answer = answerWithTools(systemPrompt, knowledge, retrieval, request.message(), toolCallbacks,
                scopedConversationId, exec);
        logSummary(conversationId, skills, toolNames, hasRetrieval, answer, startTime);
        // P0-5：同步写审计（有工具路径拿得到完整工具调用记录），写失败不影响已生成的回答
        agentAuditService.record(user, conversationId, skillNames(skills), exec, chatModel,
                System.currentTimeMillis() - startTime);
        return Flux.just(answer);
    }

    /**
     * 给流式 Flux 挂一个 doOnComplete/doOnError，结束时打结构化摘要日志并落审计。
     * 流式路径拿不到完整回复文本，只记 token 数和耗时。
     */
    private Flux<String> attachSummary(Flux<String> flux, UserContext user, String conversationId,
                                       List<Skill> skills, List<String> toolNames,
                                       boolean hasRetrieval, ToolExecutionContext exec, long startTime) {
        java.util.concurrent.atomic.AtomicInteger chunkCount = new java.util.concurrent.atomic.AtomicInteger(0);
        java.util.concurrent.atomic.AtomicInteger charCount = new java.util.concurrent.atomic.AtomicInteger(0);
        return flux
                .doOnNext(chunk -> {
                    if (chunk != null) {
                        chunkCount.incrementAndGet();
                        charCount.addAndGet(chunk.length());
                    }
                })
                .doOnComplete(() -> {
                    logSummary(conversationId, skills, toolNames, hasRetrieval, null, startTime);
                    // P0-5：流式路径（无工具）也要落一行审计；正常完成才记，中途异常不算一轮
                    agentAuditService.record(user, conversationId, skillNames(skills), exec, chatModel,
                            System.currentTimeMillis() - startTime);
                })
                .doOnError(e -> log.warn("agent chat 流式异常: conversationId={}, error={}", conversationId, e.getMessage()));
    }

    private List<String> skillNames(List<Skill> skills) {
        return skills.stream().map(Skill::name).toList();
    }

    /**
     * 结构化摘要日志：一行汇总本轮关键信息，便于 grep 和监控。
     * 格式：agent summary | cid=... | skills=... | tools=... | retrieval=Y/N | chunks=N | chars=N | duration=NNNms
     */
    private void logSummary(String conversationId, List<Skill> skills, List<String> toolNames,
                            boolean hasRetrieval, String fullAnswer, long startTime) {
        long duration = System.currentTimeMillis() - startTime;
        String skillNames = skills.stream().map(Skill::name).collect(Collectors.joining(","));
        int chars = fullAnswer != null ? fullAnswer.length() : -1;
        log.info("agent summary | cid={} | skills=[{}] | tools=[{}] | retrieval={} | answer_chars={} | duration={}ms",
                conversationId, skillNames, toolNames, hasRetrieval ? "Y" : "N", chars, duration);
    }

    /**
     * 拼装请求的 system 段与消息序列。
     * <p>
     * 检索资料必须作为<b>独立 user 消息</b>、排在客户原问题之前下发：
     * <ul>
     *   <li>{@code user(String)} 是覆盖语义（{@code this.userText = text}），连写两次只剩最后一条，
     *       所以用 {@code messages(...)} 承载资料——它排在 {@code user(text)} 之前，
     *       天然形成"资料 → 问题"的顺序；</li>
     *   <li>记忆顾问 {@code MessageChatMemoryAdvisor} 只取最后一条 user 消息写记忆，
     *       客户原问题才进历史，检索正文不会被持久化并在后续轮次反复放大。</li>
     * </ul>
     */
    private ChatClient.ChatClientRequestSpec withUserMessages(ChatClient.ChatClientRequestSpec spec,
                                                             String systemPrompt,
                                                             String knowledge,
                                                             String retrieval,
                                                             String message) {
        ChatClient.ChatClientRequestSpec withSystem = spec.system(systemPrompt);
        // 顺序：内部资料 → 外部资料 → 客户原问题。
        // 内部在前是因为公司口径优先，模型按"先内部后外部"的顺序理解依据；
        // 客户问题最后是就近原则，模型更容易抓住本轮的真正诉求。
        if (knowledge != null && !knowledge.isBlank()) {
            withSystem = withSystem.messages(new UserMessage(AgentPrompts.knowledgeBlock(knowledge)));
        }
        if (retrieval != null && !retrieval.isBlank()) {
            withSystem = withSystem.messages(new UserMessage(AgentPrompts.untrustedBlock(retrieval)));
        }
        return withSystem.user(message);
    }

    /**
     * 有业务工具时的一次性调用：没法流式，因为下面三件事都需要拿到完整回答。
     * <ul>
     *   <li>模型漏答楼盘时用工具事实补齐"住宅与价格"小节；</li>
     *   <li>声称"认购已生成"但实际没调工具时拦截；</li>
     *   <li>清理开头孤立的标点。</li>
     * </ul>
     */
    private String answerWithTools(String systemPrompt, String knowledge, String retrieval, String message,
                                   List<ToolCallback> toolCallbacks, String conversationId,
                                   ToolExecutionContext exec) {
        ChatResponse chatResponse = withUserMessages(houseServiceChatClient.prompt(), systemPrompt, knowledge, retrieval, message)
                .toolCallbacks(toolCallbacks)
                .advisors(advisor -> advisor.param(ChatMemory.CONVERSATION_ID, conversationId))
                .toolContext(Map.of(ToolExecutionContext.KEY, exec))
                .call()
                .chatResponse();
        String text = chatResponse == null || chatResponse.getResult() == null
                || chatResponse.getResult().getOutput() == null
                ? null
                : chatResponse.getResult().getOutput().getText();

        // 清理模型偶发的前导噪声（如孤立的"："），只在清理后仍有内容时才替换
        text = trimLeadingNoise(text);

        // 兜底：模型查了楼盘却把"住宅与价格"这一问吞掉时，用工具事实补齐
        if (StringUtils.hasText(text)) {
            String housingNote = projectTools.unansweredHousingNote(exec, text);
            if (housingNote != null) {
                log.info("agent chat: 模型漏答楼盘，已补齐住宅与价格小节");
                text = housingNote + "\n\n" + text;
            }
        }

        // 防幻觉校验：如果模型声称"认购已生成"但 createSubscription 工具未被实际调用，拦截编造的响应
        if (text != null && (text.contains("认购已生成") || text.contains("认购业务已生成"))
                && !exec.createSubscriptionCalled()) {
            return "抱歉，认购操作未能完成，请您重新描述需求，我再为您办理。";
        }

        return StringUtils.hasText(text) ? text : "抱歉，未能处理您的请求，请您重新描述。";
    }

    /**
     * 流式输出时逐块去掉开头噪声：收到第一段有内容的文本之前，把标点/空白块丢掉。
     */
    private Flux<String> stripLeadingNoise(Flux<String> source) {
        return Flux.defer(() -> {
            AtomicBoolean started = new AtomicBoolean(false);
            return source.handle((chunk, sink) -> {
                if (chunk == null || chunk.isEmpty()) {
                    return;
                }
                if (started.get()) {
                    sink.next(chunk);
                    return;
                }
                String cleaned = LEADING_NOISE.matcher(chunk).replaceFirst("");
                if (!cleaned.isEmpty()) {
                    started.set(true);
                    sink.next(cleaned);
                }
            });
        });
    }

    /** 模型偶尔会以孤立的"："或空行开头，前端会渲染成一个孤零零的冒号 */
    private static final Pattern LEADING_NOISE = Pattern.compile("^[\\s：:，,。、；;]+");

    private static String trimLeadingNoise(String text) {
        if (!StringUtils.hasText(text)) {
            return text;
        }
        String trimmed = LEADING_NOISE.matcher(text).replaceFirst("");
        return StringUtils.hasText(trimmed) ? trimmed : text;
    }
}
