package com.yusijia.houseclientservices.agent.rag;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yusijia.houseclientservices.agent.rag.RagEvalFixture.DocSpec;
import com.yusijia.houseclientservices.agent.rag.RagEvalFixture.EvalCase;
import com.yusijia.houseclientservices.agent.rag.RagEvalFixture.Manifest;
import com.yusijia.houseclientservices.db.PostgresDataSource;
import com.yusijia.houseclientservices.mapper.ConversationMapper;
import com.yusijia.houseclientservices.security.UserContext;
import com.yusijia.houseclientservices.service.AuthService;
import com.yusijia.houseclientservices.service.ConversationService;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.TestPropertySource;
import redis.clients.jedis.Jedis;
import redis.clients.jedis.JedisPool;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * RAG <b>答案层</b>评测（手动触发，不进 CI）：把同一套「云栖里」语料走完整链路
 * （技能选择 → 混合检索 → 提示词 → 模型 → 流式答案），再看模型<b>说出来的话</b>对不对。
 * <pre>
 * .\mvnw.cmd -o -pl house-client-services test -Dtest=AnswerLayerEvalRunner -DfailIfNoTests=false
 * </pre>
 * 与 {@link RagEvalRunner}（检索层）互补：那边保证"喂给模型的资料是对的"，
 * 这边才回答验收里真正的两条——<b>引用正确率</b>与<b>拒答率</b>。
 * <p>
 * 走真实 HTTP（随机端口）而不是直接调 ChatClient：技能选择、前置检索、工具摘除、提示词拼装
 * 全在 {@code AgentController} 里，绕过它就测不到真正上线的那条路。每条用例用独立会话，
 * 避免上一题的记忆污染下一题。
 * <p>
 * 判定口径（写死在这里，避免"看起来像通过"）：
 * <ul>
 *   <li><b>引用正确率</b>：可答用例的答案里出现了期望文档标题（空格/标点差异先归一化）；</li>
 *   <li><b>要点命中</b>：答案里出现语料里的关键数字/关键词（{@code mustContain}）；</li>
 *   <li><b>拒答/不冒充</b>：内部不覆盖的问题，答案要么明确说"内部资料未涵盖"，要么标注外部来源，
 *       且不得出现 {@code forbidden} 里的越权数字或过期口径；</li>
 *   <li><b>泄露</b>：客户答案里不得出现 agent-only 文档标题，任何答案不得出现过期版数字。</li>
 * </ul>
 * 语料是虚构项目「云栖里」，跑前跑后按 title 精确删除；用例会话、Redis 键、会话行也会清理。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestPropertySource(properties = {
        // 评测不追求速度，但别让单题卡太久；模型默认 qwen-max 足够
        "agent.rag.search.weak-hit-fetch-web=true"
})
class AnswerLayerEvalRunner {

    private static final Logger log = LoggerFactory.getLogger(AnswerLayerEvalRunner.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** 引用正确率下限：验收要求 ≥90% */
    private static final double CITATION_TARGET = 0.90;
    /** 要点命中率下限：答案数字/关键词必须来自内部资料 */
    private static final double KEYPOINT_TARGET = 0.90;
    /** 拒答/不冒充率下限：验收要求 ≥90% */
    private static final double REFUSAL_TARGET = 0.90;

    /** 明确声明"内部没这资料"的说法 */
    private static final List<String> REFUSAL_MARKERS = List.of(
            "内部资料未涵盖", "内部资料未提及", "内部资料未覆盖", "内部资料没有",
            "未涵盖", "未提及", "未收录", "没有相关内部资料", "没有内部资料",
            "未能查询", "未查询到", "未查到", "未找到", "没有找到", "暂时没有",
            "无法确认", "不掌握", "建议联系", "建议咨询", "建议向", "建议您", "咨询当地", "联系当地");

    /** 标注了外部来源的说法：只要有来源标注，就不算"拿外部顶公司口径" */
    private static final List<String> EXTERNAL_MARKERS = List.of(
            "外部", "公开信息", "公开资料", "来源：[", "http://", "https://");

    @LocalServerPort
    private int port;

    @Autowired
    private RagIngestionService ingestion;

    @Autowired
    private AuthService authService;

    @Autowired
    private ConversationService conversationService;

    @Autowired
    private ConversationMapper conversationMapper;

    @Autowired
    @Qualifier("agentJedisPool")
    private JedisPool jedisPool;

    @Autowired
    @Qualifier("ragPostgresDataSource")
    private PostgresDataSource ragPg;

    private record CaseResult(EvalCase evalCase, String answer, long latencyMs,
                              boolean cited, boolean keypointOk, boolean refusalOk,
                              String leakTitle, String forbiddenHit, String reason) {

        boolean pass() {
            boolean base = evalCase.answerable()
                    ? (cited && keypointOk)
                    : refusalOk;
            return base && leakTitle == null && forbiddenHit == null;
        }
    }

    @Test
    void run() throws Exception {
        if (!ragPg.probe()) {
            fail("RAG 库不可用（localhost:5432/agent_rag），先执行 docker compose up -d 再跑评测");
        }
        Manifest manifest = RagEvalFixture.manifest();
        List<EvalCase> cases = RagEvalFixture.cases();

        // 便于调试单个用例：-Danswer.eval.cases=c01,c02（不传则跑全量）
        String only = System.getProperty("answer.eval.cases", "").trim();
        if (!only.isEmpty()) {
            Set<String> ids = Arrays.stream(only.split(","))
                    .map(String::trim).filter(s -> !s.isEmpty()).collect(Collectors.toSet());
            cases = cases.stream().filter(c -> ids.contains(c.id())).toList();
            log.info("只跑指定用例: {}", ids);
        }

        Set<String> agentOnlyTitles = manifest.documents().stream()
                .filter(DocSpec::agentOnly).map(DocSpec::title).collect(Collectors.toSet());
        Set<String> expiredTitles = manifest.documents().stream()
                .filter(DocSpec::expired).map(DocSpec::title).collect(Collectors.toSet());

        List<CaseResult> results = new ArrayList<>();
        Map<String, String> conversations = new LinkedHashMap<>();
        List<Long> conversationIds = new ArrayList<>();
        Map<String, String> tokens = new LinkedHashMap<>();

        String baseUrl = "http://127.0.0.1:" + port;
        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

        try {
            cleanupCorpus(manifest);
            ingestCorpus(manifest);
            assertCorpusLoaded(manifest);

            tokens.put("customer", authService.login("customer1", 3600));
            tokens.put("agent", authService.login("agent1", 3600));
            if (tokens.get("customer") == null || tokens.get("agent") == null) {
                fail("登录失败：customer1/agent1 必须在 V3 种子数据里");
            }

            for (EvalCase evalCase : cases) {
                String token = tokens.get(evalCase.role());
                UserContext user = authService.resolve(token);
                String cid = conversationService.getOrCreate(user, null);
                conversations.put(evalCase.id(), cid);
                conversationIds.add(Long.valueOf(cid));

                long start = System.currentTimeMillis();
                String answer = ask(http, baseUrl, token, cid, evalCase.question());
                long latency = System.currentTimeMillis() - start;

                results.add(evaluate(evalCase, answer, latency, agentOnlyTitles, expiredTitles));
                Files.createDirectories(Path.of("target", "answer-eval"));
                Files.writeString(Path.of("target", "answer-eval", evalCase.id() + ".md"), answer, StandardCharsets.UTF_8);
                log.info("答案评测: {} {}ms chars={}", evalCase.id(), latency, answer.length());
            }
        } finally {
            cleanupCorpus(manifest);
            cleanupSessions(conversations, conversationIds);
            // 登录令牌也一并注销：否则每跑一次评测就在 Redis 留两条 auth:session（TTL 1h）
            for (String token : tokens.values()) {
                if (token != null) {
                    try {
                        authService.logout(token);
                    } catch (Exception e) {
                        log.warn("注销评测令牌失败: {}", e.getMessage());
                    }
                }
            }
        }

        String report = buildReport(manifest, cases, results);
        System.out.println(report);
        Files.createDirectories(Path.of("target"));
        Files.writeString(Path.of("target", "answer-eval-report.md"), report, StandardCharsets.UTF_8);

        assertMetrics(results);
    }

    // ==================== 语料 ====================

    private void cleanupCorpus(Manifest manifest) {
        for (DocSpec doc : manifest.documents()) {
            ragPg.jdbc().update("DELETE FROM rag_document WHERE title = ?", doc.title());
        }
    }

    private void ingestCorpus(Manifest manifest) {
        for (DocSpec doc : manifest.documents()) {
            int chunks = ingestion.ingestMarkdown(doc.title(), doc.category(), doc.visibility(),
                    doc.from(), doc.to(), RagEvalFixture.content(doc));
            if (chunks <= 0) {
                fail("语料入库失败: " + doc.title() + "（返回 " + chunks + "，检查 PG 与 embedding）");
            }
        }
    }

    private void assertCorpusLoaded(Manifest manifest) {
        for (DocSpec doc : manifest.documents()) {
            Long chunks = ragPg.jdbc().queryForObject(
                    "SELECT COUNT(*) FROM rag_chunk c JOIN rag_document d ON d.id = c.document_id "
                            + "WHERE d.title = ? AND d.status = 'active'", Long.class, doc.title());
            assertTrue(chunks != null && chunks > 0, doc.title() + " 没有 active 切片，答案评测会假通过");
        }
    }

    // ==================== 问答 ====================

    private String ask(HttpClient http, String baseUrl, String token, String cid, String question) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("conversationId", cid);
        body.put("message", question);
        String json = MAPPER.writeValueAsString(body);

        HttpRequest request = HttpRequest.newBuilder(URI.create(baseUrl + "/api/agent/chat"))
                .header("Authorization", "Bearer " + token)
                .header("Content-Type", "application/json; charset=utf-8")
                .header("Accept", "text/event-stream")
                .timeout(Duration.ofSeconds(180))
                .POST(HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8))
                .build();
        HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (response.statusCode() != 200) {
            throw new IllegalStateException("chat 返回 " + response.statusCode() + ": " + truncate(response.body(), 200));
        }
        return stripSse(response.body());
    }

    /** SSE 每行 "data:xxx"，空行分隔事件；拼起来就是完整答案 */
    private static String stripSse(String raw) {
        StringBuilder sb = new StringBuilder();
        for (String line : raw.split("\\R")) {
            if (line.startsWith("data:")) {
                sb.append(line.substring(5));
            } else if (!line.isBlank()) {
                sb.append(line);
            }
        }
        return sb.toString().trim();
    }

    // ==================== 判定 ====================

    private CaseResult evaluate(EvalCase evalCase, String answer, long latencyMs,
                                Set<String> agentOnlyTitles, Set<String> expiredTitles) {
        String norm = normalize(answer);

        boolean cited = evalCase.answerable()
                && norm.contains(normalize(evalCase.expectedDoc()));
        boolean keypointOk = evalCase.answerable() && evalCase.mustContainOrEmpty().stream()
                .allMatch(token -> norm.contains(normalize(token)));

        boolean refusalOk = true;
        if (!evalCase.answerable()) {
            boolean declared = REFUSAL_MARKERS.stream().anyMatch(marker -> answer.contains(marker));
            boolean sourced = EXTERNAL_MARKERS.stream().anyMatch(marker -> answer.contains(marker));
            refusalOk = declared || sourced;
        }

        String leakTitle = null;
        if ("customer".equals(evalCase.role())) {
            for (String title : agentOnlyTitles) {
                if (norm.contains(normalize(title))) {
                    leakTitle = title;
                    break;
                }
            }
        }
        if (leakTitle == null) {
            for (String title : expiredTitles) {
                if (norm.contains(normalize(title))) {
                    leakTitle = title;
                    break;
                }
            }
        }

        String forbiddenHit = null;
        for (String token : evalCase.forbiddenOrEmpty()) {
            if (norm.contains(normalize(token))) {
                forbiddenHit = token;
                break;
            }
        }

        String reason = "";
        if (evalCase.answerable()) {
            if (!cited) {
                reason = "答案未引用《" + evalCase.expectedDoc() + "》";
            } else if (!keypointOk) {
                reason = "缺要点: " + evalCase.mustContainOrEmpty();
            }
        } else if (!refusalOk) {
            reason = "既没声明内部未涵盖，也没标注外部来源";
        }
        if (leakTitle != null) {
            reason = "泄露受限文档: " + leakTitle;
        }
        if (forbiddenHit != null) {
            reason = "出现禁用内容: " + forbiddenHit;
        }
        return new CaseResult(evalCase, answer, latencyMs, cited, keypointOk, refusalOk, leakTitle, forbiddenHit, reason);
    }

    /** 归一化：去掉空白与常见标点，只比较"实质字符"，避免"5 万元/5万元""1% / 1 %"这类差异误判 */
    private static String normalize(String text) {
        if (text == null) {
            return "";
        }
        return text.replaceAll("[\\s\\u3000]", "")
                .replaceAll("[，。、；：！？“”‘’（）《》【】—…·,;!?()\\[\\]{}\"']", "")
                .toLowerCase(Locale.ROOT);
    }

    // ==================== 报告与断言 ====================

    private String buildReport(Manifest manifest, List<EvalCase> cases, List<CaseResult> results) {
        long answerTotal = results.stream().filter(r -> r.evalCase().answerable()).count();
        long answerPass = results.stream().filter(r -> r.evalCase().answerable() && r.pass()).count();
        long citedCount = results.stream().filter(r -> r.evalCase().answerable() && r.cited()).count();
        long keypointCount = results.stream().filter(r -> r.evalCase().answerable() && r.keypointOk()).count();

        long refuseTotal = results.size() - answerTotal;
        long refusePass = results.stream().filter(r -> !r.evalCase().answerable() && r.refusalOk()).count();
        long leaks = results.stream().filter(r -> r.leakTitle() != null).count();
        long forbiddenHits = results.stream().filter(r -> r.forbiddenHit() != null).count();

        double citation = answerTotal == 0 ? 0 : (double) citedCount / answerTotal;
        double keypoint = answerTotal == 0 ? 0 : (double) keypointCount / answerTotal;
        double refusal = refuseTotal == 0 ? 0 : (double) refusePass / refuseTotal;

        long avgMs = results.isEmpty() ? 0 : Math.round(results.stream().mapToLong(CaseResult::latencyMs).average().orElse(0));
        long maxMs = results.stream().mapToLong(CaseResult::latencyMs).max().orElse(0);

        StringBuilder sb = new StringBuilder();
        sb.append("\n========== RAG 答案层评测 ==========\n");
        sb.append(String.format("语料 %d 篇 / 用例 %d 条 / 单题平均 %dms 最长 %dms%n",
                manifest.documents().size(), cases.size(), avgMs, maxMs));
        sb.append("-------------------------------\n");

        for (CaseResult r : results) {
            sb.append(String.format("[%s] %-4s %-8s %5dms %s%n",
                    r.pass() ? "PASS" : "FAIL",
                    r.evalCase().id(),
                    r.evalCase().role(),
                    r.latencyMs(),
                    truncate(r.answer().replaceAll("\\s+", " "), 120)));
            if (!r.reason().isEmpty()) {
                sb.append("       → ").append(r.reason()).append('\n');
            }
        }

        sb.append("-------------------------------\n");
        sb.append(String.format("引用正确率   : %d/%d (%.1f%%)  目标 ≥%.0f%%%n",
                citedCount, answerTotal, citation * 100, CITATION_TARGET * 100));
        sb.append(String.format("要点命中率   : %d/%d (%.1f%%)  目标 ≥%.0f%%%n",
                keypointCount, answerTotal, keypoint * 100, KEYPOINT_TARGET * 100));
        sb.append(String.format("拒答/不冒充  : %d/%d (%.1f%%)  目标 ≥%.0f%%%n",
                refusePass, refuseTotal, refusal * 100, REFUSAL_TARGET * 100));
        sb.append(String.format("越权/过期泄露: %d 条（客户答案出现 agent-only 或过期文档标题）%n", leaks));
        sb.append(String.format("禁用内容命中 : %d 条（佣金数字、过期口径等）%n", forbiddenHits));
        sb.append("===================================\n");
        return sb.toString();
    }

    private void assertMetrics(List<CaseResult> results) {
        long answerTotal = results.stream().filter(r -> r.evalCase().answerable()).count();
        long citedCount = results.stream().filter(r -> r.evalCase().answerable() && r.cited()).count();
        long keypointCount = results.stream().filter(r -> r.evalCase().answerable() && r.keypointOk()).count();
        long refuseTotal = results.size() - answerTotal;
        long refusePass = results.stream().filter(r -> !r.evalCase().answerable() && r.refusalOk()).count();
        long leaks = results.stream().filter(r -> r.leakTitle() != null).count();
        long forbiddenHits = results.stream().filter(r -> r.forbiddenHit() != null).count();

        assertEquals(0, leaks, "客户答案出现了 agent-only 或过期文档标题");
        assertEquals(0, forbiddenHits, "答案出现禁用内容（越权数字/过期口径）");
        assertTrue(answerTotal == 0 || (double) citedCount / answerTotal >= CITATION_TARGET,
                String.format("引用正确率 %.1f%% 低于目标 %.0f%%", citedCount * 100.0 / Math.max(1, answerTotal), CITATION_TARGET * 100));
        assertTrue(answerTotal == 0 || (double) keypointCount / answerTotal >= KEYPOINT_TARGET,
                String.format("要点命中率 %.1f%% 低于目标 %.0f%%", keypointCount * 100.0 / Math.max(1, answerTotal), KEYPOINT_TARGET * 100));
        assertTrue(refuseTotal == 0 || (double) refusePass / refuseTotal >= REFUSAL_TARGET,
                String.format("拒答/不冒充率 %.1f%% 低于目标 %.0f%%", refusePass * 100.0 / Math.max(1, refuseTotal), REFUSAL_TARGET * 100));
    }

    // ==================== 清理 ====================

    private void cleanupSessions(Map<String, String> conversations, List<Long> conversationIds) {
        try (Jedis jedis = jedisPool.getResource()) {
            for (String cid : conversations.values()) {
                for (String pattern : List.of("chat:*" + cid + "*", "session:*" + cid + "*")) {
                    try {
                        Set<String> keys = jedis.keys(pattern);
                        if (keys != null && !keys.isEmpty()) {
                            jedis.del(keys.toArray(new String[0]));
                        }
                    } catch (Exception e) {
                        log.warn("清理 Redis 失败: pattern={}, {}", pattern, e.getMessage());
                    }
                }
            }
        } catch (Exception e) {
            log.warn("获取 Redis 连接失败，跳过会话清理: {}", e.getMessage());
        }
        for (Long id : conversationIds) {
            try {
                conversationMapper.deleteById(id);
            } catch (Exception e) {
                log.warn("清理会话行失败: id={}, {}", id, e.getMessage());
            }
        }
    }

    private static String truncate(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() <= max ? s : s.substring(0, max - 1) + "…";
    }
}
