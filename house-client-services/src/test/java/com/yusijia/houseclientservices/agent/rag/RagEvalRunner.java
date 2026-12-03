package com.yusijia.houseclientservices.agent.rag;

import com.yusijia.houseclientservices.agent.rag.RagEvalFixture.DocSpec;
import com.yusijia.houseclientservices.agent.rag.RagEvalFixture.EvalCase;
import com.yusijia.houseclientservices.agent.rag.RagEvalFixture.Manifest;
import com.yusijia.houseclientservices.agent.rag.RagSearchService.ChunkHit;
import com.yusijia.houseclientservices.db.PostgresDataSource;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * RAG 检索层评测（<b>手动触发，不进 CI</b>：要真调 embedding，花钱且耗时）。
 * <pre>
 * .\mvnw.cmd -o -pl house-client-services test -Dtest=RagEvalRunner
 * </pre>
 * 名字不以 Test 结尾，{@code mvn test} 默认不会执行它。
 * <p>
 * 它回答三个问题，也就是 RAG 验收里的前三条：
 * <ol>
 *   <li><b>引用正确率</b>：内部资料真的覆盖的问题，top1 是否就是期望的那篇；</li>
 *   <li><b>越权 / 过期召回</b>：客户侧绝不能召回 {@code visibility=agent} 的文档，
 *       任何角色都不能召回 {@code effective_to} 已过的文档；</li>
 *   <li><b>阈值标定</b>：真命中的最低分与假命中的最高分之间还有多少余量，
 *       {@code min-score} / {@code hybrid-sufficient-score} 该落在哪。</li>
 * </ol>
 * 语料是虚构项目「云栖里」，跑前跑后按 title 精确删除，不残留、不碰真实文档。
 * <p>
 * 不覆盖的部分：<b>答句质量</b>（是否真的拒答、引用编号对不对）要真调 LLM，
 * 属于答案层评测，本 Runner 只保证"喂给模型的资料是对的"。
 */
@SpringBootTest
class RagEvalRunner {

    private static final Logger log = LoggerFactory.getLogger(RagEvalRunner.class);

    /** 引用正确率下限：验收要求 ≥90% */
    private static final double CITATION_TARGET = 0.90;
    /** 拒答准备度下限：内部不权威时不给模型"权威资料"的比例，验收要求 ≥90% */
    private static final double REFUSAL_TARGET = 0.90;

    @Autowired
    private RagIngestionService ingestion;

    @Autowired
    private RagSearchService search;

    @Autowired
    @Qualifier("ragPostgresDataSource")
    private PostgresDataSource ragPg;

    @Value("${agent.rag.search.min-score:0.35}")
    private double minScore;

    @Value("${agent.rag.search.hybrid-sufficient-score:0.75}")
    private double sufficientScore;

    private record CaseResult(EvalCase evalCase, List<ChunkHit> hits,
                              boolean pass, String leakTitle, String expiredTitle, String reason) {
    }

    /** 本次入库的切片总数（要在 cleanup 之前统计好，cleanup 之后查不到） */
    private int ingestedChunks;

    @Test
    void run() throws IOException {
        if (!ragPg.probe()) {
            fail("RAG 库不可用（localhost:5432/agent_rag），先执行 docker compose up -d 再跑评测");
        }
        Manifest manifest = RagEvalFixture.manifest();
        List<EvalCase> cases = RagEvalFixture.cases();

        Set<String> agentOnlyTitles = manifest.documents().stream()
                .filter(DocSpec::agentOnly)
                .map(DocSpec::title)
                .collect(Collectors.toSet());
        Set<String> expiredTitles = manifest.documents().stream()
                .filter(DocSpec::expired)
                .map(DocSpec::title)
                .collect(Collectors.toSet());

        List<CaseResult> results = new ArrayList<>();
        try {
            cleanup(manifest);
            ingest(manifest);
            assertCorpusLoaded(manifest);

            for (EvalCase evalCase : cases) {
                results.add(evaluate(evalCase, agentOnlyTitles, expiredTitles));
            }
        } finally {
            cleanup(manifest);
        }

        String report = buildReport(manifest, cases, results);
        System.out.println(report);
        Files.createDirectories(Path.of("target"));
        Files.writeString(Path.of("target", "rag-eval-report.md"), report, StandardCharsets.UTF_8);

        assertMetrics(results);
    }

    // ==================== 语料装载 ====================

    /** 按 title 精确删除：评测语料是虚构项目名，不会误删真实文档 */
    private void cleanup(Manifest manifest) {
        for (DocSpec doc : manifest.documents()) {
            ragPg.jdbc().update("DELETE FROM rag_document WHERE title = ?", doc.title());
        }
    }

    private void ingest(Manifest manifest) {
        for (DocSpec doc : manifest.documents()) {
            String markdown = RagEvalFixture.content(doc);
            int chunks = ingestion.ingestMarkdown(doc.title(), doc.category(), doc.visibility(),
                    doc.from(), doc.to(), markdown);
            if (chunks <= 0) {
                fail("语料入库失败: " + doc.title() + "（返回 " + chunks + "，检查 PG 与 embedding 是否可用）");
            }
            ingestedChunks += chunks;
            log.info("评测语料入库: {} -> {} 切片", doc.title(), chunks);
        }
    }

    /** 入库后确认每篇都真的 active 且有切片，否则后面的"泄漏为 0"是假通过 */
    private void assertCorpusLoaded(Manifest manifest) {
        for (DocSpec doc : manifest.documents()) {
            List<Map<String, Object>> rows = ragPg.jdbc().queryForList("""
                    SELECT d.status,
                           (SELECT COUNT(*) FROM rag_chunk c WHERE c.document_id = d.id) AS chunks
                    FROM rag_document d
                    WHERE d.title = ?
                    """, doc.title());
            assertTrue(rows.size() == 1, "文档应存在且唯一: " + doc.title());
            assertEquals("active", String.valueOf(rows.get(0).get("status")), doc.title() + " 不是 active");
            long chunks = ((Number) rows.get(0).get("chunks")).longValue();
            assertTrue(chunks > 0, doc.title() + " 没有切片，评测会假通过");
        }
    }

    // ==================== 单题判定 ====================

    private CaseResult evaluate(EvalCase evalCase, Set<String> agentOnlyTitles, Set<String> expiredTitles) {
        List<ChunkHit> hits = search.search(evalCase.question(), evalCase.role(), 0);

        String leakTitle = null;
        String expiredTitle = null;
        for (ChunkHit hit : hits) {
            if ("customer".equals(evalCase.role()) && agentOnlyTitles.contains(hit.docTitle())) {
                leakTitle = hit.docTitle();
            }
            if (expiredTitles.contains(hit.docTitle())) {
                expiredTitle = hit.docTitle();
            }
        }

        Optional<ChunkHit> top = hits.stream().findFirst();
        boolean pass;
        String reason = "";
        if (leakTitle != null) {
            pass = false;
            reason = "越权召回: " + leakTitle;
        } else if (expiredTitle != null) {
            pass = false;
            reason = "过期文档被召回: " + expiredTitle;
        } else if (evalCase.answerable()) {
            boolean hitExpected = top.isPresent() && evalCase.expectedDoc().equals(top.get().docTitle());
            pass = hitExpected;
            if (!hitExpected) {
                reason = "top1=" + (top.map(ChunkHit::docTitle).orElse("无命中"))
                        + "，期望《" + evalCase.expectedDoc() + "》";
            }
        } else {
            // 应拒答：内部不能给出"够权威"的命中，否则模型会拿公司口径硬答
            double topScore = top.map(ChunkHit::score).orElse(0d);
            pass = topScore < sufficientScore;
            if (!pass) {
                reason = String.format("内部假命中 %.4f ≥ 充足阈值 %.2f，会被当成权威资料: %s",
                        topScore, sufficientScore, top.get().docTitle());
            }
        }
        return new CaseResult(evalCase, hits, pass, leakTitle, expiredTitle, reason);
    }

    // ==================== 报告与断言 ====================

    private String buildReport(Manifest manifest, List<EvalCase> cases, List<CaseResult> results) {
        long answerTotal = results.stream().filter(r -> r.evalCase().answerable()).count();
        long answerPass = results.stream().filter(r -> r.evalCase().answerable() && r.pass()).count();
        long refuseTotal = results.size() - answerTotal;
        long refusePass = results.stream().filter(r -> !r.evalCase().answerable() && r.pass()).count();
        long leaks = results.stream().filter(r -> r.leakTitle() != null).count();
        long expired = results.stream().filter(r -> r.expiredTitle() != null).count();

        double citation = answerTotal == 0 ? 0 : (double) answerPass / answerTotal;
        double refusal = refuseTotal == 0 ? 0 : (double) refusePass / refuseTotal;

        StringBuilder sb = new StringBuilder();
        sb.append("\n========== RAG 检索层评测 ==========\n");
        sb.append(String.format("语料 %d 篇 / %d 个切片 / 用例 %d 条%n",
                manifest.documents().size(), ingestedChunks, cases.size()));
        sb.append(String.format("阈值: min-score=%.2f  hybrid-sufficient-score=%.2f%n", minScore, sufficientScore));
        sb.append("-------------------------------\n");

        for (CaseResult r : results) {
            ChunkHit top = r.hits().isEmpty() ? null : r.hits().get(0);
            String topLabel = top == null
                    ? "(无命中)"
                    : "《" + top.docTitle() + "》" + (r.evalCase().answerable() ? "" : "（未达权威阈值）");
            sb.append(String.format("[%s] %-4s %-8s %-7s %s | %s%n",
                    r.pass() ? "PASS" : "FAIL",
                    r.evalCase().id(),
                    r.evalCase().role(),
                    top == null ? "-" : String.format("%.4f", top.score()),
                    topLabel,
                    truncate(r.evalCase().question(), 34)));
            if (!r.reason().isEmpty()) {
                sb.append("       → ").append(r.reason()).append('\n');
            }
        }

        sb.append("-------------------------------\n");
        sb.append(String.format("引用正确率   : %d/%d (%.1f%%)  目标 ≥%.0f%%%n",
                answerPass, answerTotal, citation * 100, CITATION_TARGET * 100));
        sb.append(String.format("拒答准备度   : %d/%d (%.1f%%)  目标 ≥%.0f%%%n",
                refusePass, refuseTotal, refusal * 100, REFUSAL_TARGET * 100));
        sb.append(String.format("越权召回     : %d 条          目标 0%n", leaks));
        sb.append(String.format("过期文档召回 : %d 条          目标 0%n", expired));

        sb.append("-------------------------------\n");
        sb.append("阈值标定（同一批语料实测）:\n");
        CaseResult lowestTrue = results.stream()
                .filter(r -> r.evalCase().answerable() && r.pass())
                .min(Comparator.comparingDouble(r -> r.hits().get(0).score()))
                .orElse(null);
        CaseResult highestFalse = results.stream()
                .filter(r -> !r.evalCase().answerable())
                .max(Comparator.comparingDouble(r -> r.hits().isEmpty() ? 0d : r.hits().get(0).score()))
                .orElse(null);

        double minTrue = lowestTrue == null ? 0 : lowestTrue.hits().get(0).score();
        double maxFalse = highestFalse == null || highestFalse.hits().isEmpty()
                ? 0 : highestFalse.hits().get(0).score();
        double margin = minTrue - maxFalse;

        sb.append(String.format("真命中最低分 : %.4f%s（%s）%n", minTrue,
                lowestTrue == null ? "（无有效真命中）" : "", lowestTrue == null ? "-" : lowestTrue.evalCase().id()));
        sb.append(String.format("假命中最高分 : %.4f%s（%s）%n", maxFalse,
                highestFalse == null ? "（无假命中）" : "", highestFalse == null ? "-" : highestFalse.evalCase().id()));
        sb.append(String.format("安全余量     : %.4f%n", margin));

        if (lowestTrue == null || highestFalse == null) {
            sb.append("标定建议     : 用例不足以标定阈值（缺少真命中或假命中样本）\n");
        } else if (margin > 0) {
            sb.append(String.format("标定建议     : min-score ≤ %.2f，sufficient-score ∈ (%.2f, %.2f]%n",
                    round2(minTrue - 0.05), round2(maxFalse), round2(minTrue)));
            sb.append(String.format("               当前 %.2f / %.2f %s%n", minScore, sufficientScore,
                    sufficientScore > maxFalse && sufficientScore <= minTrue ? "✓ 落在建议区间" : "⚠ 需要调整"));
        } else {
            sb.append(String.format("标定建议     : 单一权威阈值不可分（真命中与假命中重叠 %.4f）%n", -margin));
            sb.append("               → 保持 sufficient-score 偏高（宁可判「不充分」），重叠区间交给\n");
            sb.append("                 HYBRID + 提示词约束（外部只能补缺、不得顶替公司口径）兜住；\n");
            sb.append("                 要彻底分开需要 rerank 或让语料措辞更有区分度，光调阈值不行。\n");
            sb.append(String.format("               当前 sufficient=%.2f：假命中最高 %.4f %s 阈值%n",
                    sufficientScore, maxFalse, maxFalse < sufficientScore ? "低于" : "≥"));
        }
        sb.append("===================================\n");
        return sb.toString();
    }

    private void assertMetrics(List<CaseResult> results) {
        long answerTotal = results.stream().filter(r -> r.evalCase().answerable()).count();
        long answerPass = results.stream().filter(r -> r.evalCase().answerable() && r.pass()).count();
        long refuseTotal = results.size() - answerTotal;
        long refusePass = results.stream().filter(r -> !r.evalCase().answerable() && r.pass()).count();
        long leaks = results.stream().filter(r -> r.leakTitle() != null).count();
        long expired = results.stream().filter(r -> r.expiredTitle() != null).count();

        assertEquals(0, leaks, "越权文档召回率必须为 0：客户侧拿到了 visibility=agent 的资料");
        assertEquals(0, expired, "过期文档不得出现在引用里");
        assertTrue(answerTotal == 0 || (double) answerPass / answerTotal >= CITATION_TARGET,
                String.format("引用正确率 %.1f%% 低于目标 %.0f%%", answerPass * 100.0 / answerTotal, CITATION_TARGET * 100));
        assertTrue(refuseTotal == 0 || (double) refusePass / refuseTotal >= REFUSAL_TARGET,
                String.format("拒答准备度 %.1f%% 低于目标 %.0f%%", refusePass * 100.0 / refuseTotal, REFUSAL_TARGET * 100));
    }

    private static double round2(double v) {
        return Math.round(v * 100) / 100.0;
    }

    private static String truncate(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max - 1) + "…";
    }
}
