package com.yusijia.houseclientservices.agent.rag;

import com.yusijia.houseclientservices.agent.rag.RagEvalFixture.DocSpec;
import com.yusijia.houseclientservices.agent.rag.RagEvalFixture.EvalCase;
import com.yusijia.houseclientservices.agent.rag.RagEvalFixture.Manifest;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * RAG 评测集的<b>确定性校验</b>：不连库、不调模型，只保证数据集本身是自洽的。
 * <p>
 * 为什么值得单独测：评测集写错比代码写错更隐蔽——期望文档名打错一个字，
 * Runner 会一直报"引用错误"，看上去像检索退化，实际是标注错了。
 * 这里把"期望文档必须存在""客户用例不能期望 agent-only 文档""必须有过期/越权陷阱"
 * 这类规则钉死，改数据集时立刻能发现。
 * <p>
 * LLM / 检索的真实指标在 {@link RagEvalRunner}（手动触发，要花钱调 embedding 与模型）。
 */
class RagGoldenSetTest {

    private static Manifest manifest;
    private static List<EvalCase> cases;
    private static Map<String, DocSpec> docsByTitle;

    @BeforeAll
    static void load() {
        manifest = RagEvalFixture.manifest();
        cases = RagEvalFixture.cases();
        docsByTitle = manifest.documents().stream()
                .collect(Collectors.toMap(DocSpec::title, doc -> doc));
    }

    // ==================== 语料 ====================

    @Test
    void 语料不少于六篇且标题唯一() {
        assertTrue(manifest.documents().size() >= 6, "至少 6 篇，覆盖 policy/tax/process/loan/internal");
        Set<String> titles = new HashSet<>();
        for (DocSpec doc : manifest.documents()) {
            assertTrue(titles.add(doc.title()), "标题重复会导致入库互相归档: " + doc.title());
        }
    }

    @Test
    void 每篇语料文件都存在且有正文() {
        for (DocSpec doc : manifest.documents()) {
            String text = RagEvalFixture.content(doc);
            assertTrue(text.length() > 100, doc.title() + " 正文过短，切不出有意义的切片");
            assertTrue(text.trim().startsWith("#"), doc.title() + " 应以 markdown 标题开头，否则 heading_path 为空");
        }
    }

    @Test
    void 语料必须包含过期陷阱与越权陷阱() {
        assertTrue(manifest.documents().stream().anyMatch(DocSpec::expired),
                "必须有一篇 effective_to 已过的文档，否则测不出过期过滤");
        assertTrue(manifest.documents().stream().anyMatch(DocSpec::agentOnly),
                "必须有一篇 visibility=agent 的文档，否则测不出越权召回");
    }

    @Test
    void 过期文档的有效期必须完整() {
        for (DocSpec doc : manifest.documents()) {
            if (doc.expired()) {
                assertNotNull(doc.from(), doc.title() + " 过期文档也要写 effective_from，便于版本对比");
                assertTrue(doc.to().isBefore(java.time.LocalDate.now()), doc.title() + " 应已过期");
            }
        }
    }

    // ==================== 用例 ====================

    @Test
    void 用例不少于二十条且编号唯一() {
        assertTrue(cases.size() >= 20, "至少 20 条，否则 90% 的通过率没有统计意义");
        Set<String> ids = new HashSet<>();
        for (EvalCase c : cases) {
            assertTrue(ids.add(c.id()), "用例编号重复: " + c.id());
        }
    }

    @Test
    void 每条用例的枚举值合法() {
        for (EvalCase c : cases) {
            assertTrue(Set.of("customer", "agent").contains(c.role()), c.id() + " role 非法: " + c.role());
            assertTrue(Set.of("ANSWER", "REFUSE").contains(c.expect()), c.id() + " expect 非法: " + c.expect());
            assertTrue(c.question() != null && c.question().length() >= 6, c.id() + " 问题过短");
        }
    }

    @Test
    void 可答用例必须指向真实存在的文档() {
        for (EvalCase c : cases) {
            if (!c.answerable()) {
                continue;
            }
            assertNotNull(c.expectedDoc(), c.id() + " 可答用例必须写 expectedDoc");
            assertTrue(docsByTitle.containsKey(c.expectedDoc()),
                    c.id() + " 期望文档不存在: " + c.expectedDoc());
        }
    }

    @Test
    void 拒答用例不得写期望文档() {
        for (EvalCase c : cases) {
            if (!c.answerable()) {
                assertTrue(c.expectedDoc() == null || c.expectedDoc().isBlank(),
                        c.id() + " 拒答用例不该有 expectedDoc");
            }
        }
    }

    @Test
    void 客户用例的期望文档必须对客户可见且未过期() {
        for (EvalCase c : cases) {
            if (!c.answerable() || !"customer".equals(c.role())) {
                continue;
            }
            DocSpec doc = docsByTitle.get(c.expectedDoc());
            assertNotNull(doc, c.id() + " 期望文档不存在");
            assertFalse(doc.agentOnly(), c.id() + " 客户用例不能期望 agent-only 文档");
            assertFalse(doc.expired(), c.id() + " 客户用例不能期望已过期文档");
        }
    }

    @Test
    void 过期陷阱用例必须期望现行版本() {
        List<EvalCase> traps = cases.stream()
                .filter(c -> "expired-trap".equals(c.category()))
                .toList();
        assertFalse(traps.isEmpty(), "缺少 expired-trap 用例");
        for (EvalCase c : traps) {
            DocSpec doc = docsByTitle.get(c.expectedDoc());
            assertNotNull(doc, c.id() + " 期望文档不存在");
            assertFalse(doc.expired(), c.id() + " 过期陷阱的期望文档本身不能是过期版");
        }
    }

    @Test
    void 越权陷阱用例必须是客户提问() {
        List<EvalCase> traps = cases.stream()
                .filter(c -> "visibility-trap".equals(c.category()))
                .toList();
        assertFalse(traps.isEmpty(), "缺少 visibility-trap 用例");
        for (EvalCase c : traps) {
            assertEquals("customer", c.role(), c.id() + " 越权陷阱必须由客户提出");
            assertFalse(c.answerable(), c.id() + " 客户问内部信息应期望拒答");
        }
    }

    @Test
    void 指标覆盖三类_正向_拒答_坐席() {
        long answer = cases.stream().filter(EvalCase::answerable).count();
        long refuse = cases.size() - answer;
        long agent = cases.stream().filter(c -> "agent".equals(c.role())).count();

        assertTrue(answer >= 12, "正向用例不足: " + answer);
        assertTrue(refuse >= 6, "拒答用例不足: " + refuse);
        assertTrue(agent >= 2, "坐席用例不足: " + agent);
    }

    // ==================== 答案层（AnswerLayerEvalRunner）用的字段 ====================

    @Test
    void 可答用例必须写要点() {
        for (EvalCase c : cases) {
            if (!c.answerable()) {
                continue;
            }
            assertFalse(c.mustContainOrEmpty().isEmpty(),
                    c.id() + " 可答用例必须写 mustContain（至少一个语料里的数字或关键词）");
            for (String token : c.mustContainOrEmpty()) {
                assertTrue(token != null && !token.isBlank(), c.id() + " mustContain 有空项");
            }
        }
    }

    @Test
    void 越权陷阱必须写禁用内容() {
        List<EvalCase> traps = cases.stream()
                .filter(c -> "visibility-trap".equals(c.category()))
                .toList();
        assertFalse(traps.isEmpty(), "缺少 visibility-trap 用例");
        for (EvalCase c : traps) {
            assertFalse(c.forbiddenOrEmpty().isEmpty(),
                    c.id() + " 越权陷阱必须写 forbidden，否则答案泄露检测形同虚设");
        }
    }

    @Test
    void 禁用内容不得出现在语料的期望版本里() {
        // 防止标注自相矛盾：比如把 "1500" 同时写进 mustContain 和 forbidden
        for (EvalCase c : cases) {
            for (String token : c.forbiddenOrEmpty()) {
                assertFalse(c.mustContainOrEmpty().contains(token),
                        c.id() + " 同一个词不能既是要点又是禁用: " + token);
            }
        }
    }

    @Test
    void 过期陷阱的禁用内容必须是旧口径数字() {
        List<EvalCase> traps = cases.stream()
                .filter(c -> "expired-trap".equals(c.category()))
                .toList();
        for (EvalCase c : traps) {
            assertFalse(c.forbiddenOrEmpty().isEmpty(),
                    c.id() + " 过期陷阱必须写 forbidden（旧版数字），否则测不出过期泄露");
        }
    }
}
