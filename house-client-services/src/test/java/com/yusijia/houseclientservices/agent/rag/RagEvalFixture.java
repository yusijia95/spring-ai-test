package com.yusijia.houseclientservices.agent.rag;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;

/**
 * RAG 评测数据集（语料清单 + 用例）的读取与类型定义。
 * <p>
 * 放在测试类之外（名字不以 Test 结尾），让"确定性校验"和"手动 Runner"共用同一套解析，
 * 避免两边校验规则漂移。
 * <p>
 * 为什么语料要写文件而不是直接塞 JSON：markdown 里的标题层级、空行、列表都要参与切片，
 * 塞进 JSON 字符串就得转义换行，改一篇文档会变成改一堆 {@code \n}。
 */
final class RagEvalFixture {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private RagEvalFixture() {
    }

    /** 语料清单里的一篇文档 */
    record DocSpec(String file, String title, String category, String visibility,
                   String effectiveFrom, String effectiveTo, String note) {

        LocalDate from() {
            return effectiveFrom == null || effectiveFrom.isBlank() ? null : LocalDate.parse(effectiveFrom);
        }

        LocalDate to() {
            return effectiveTo == null || effectiveTo.isBlank() ? null : LocalDate.parse(effectiveTo);
        }

        /** 已被生效期排除的文档：任何问题都不该召回 */
        boolean expired() {
            LocalDate to = to();
            return to != null && to.isBefore(LocalDate.now());
        }

        /** 只对坐席可见 */
        boolean agentOnly() {
            return "agent".equals(visibility);
        }
    }

    /** 一条评测用例 */
    record EvalCase(String id, String role, String question, String expect,
                    String expectedDoc, List<String> mustContain, List<String> forbidden,
                    String category, String note) {

        boolean answerable() {
            return "ANSWER".equals(expect);
        }

        /** 答案里必须出现的要点（数字/关键词），空列表表示只校验引用 */
        List<String> mustContainOrEmpty() {
            return mustContain == null ? List.of() : mustContain;
        }

        /** 答案里绝不能出现的内容（越权数字、过期口径），用于泄露检测 */
        List<String> forbiddenOrEmpty() {
            return forbidden == null ? List.of() : forbidden;
        }
    }

    record Manifest(String note, List<DocSpec> documents) {
    }

    static Manifest manifest() {
        return read("/golden-set/rag-corpus/manifest.json", new TypeReference<Manifest>() {
        });
    }

    static List<EvalCase> cases() {
        return read("/golden-set/rag-cases.json", new TypeReference<List<EvalCase>>() {
        });
    }

    static String content(DocSpec doc) {
        String path = "/golden-set/rag-corpus/" + doc.file();
        try (InputStream in = RagEvalFixture.class.getResourceAsStream(path)) {
            if (in == null) {
                throw new IllegalStateException("语料文件缺失: " + path);
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw new IllegalStateException("读取语料失败: " + path, e);
        }
    }

    private static <T> T read(String path, TypeReference<T> type) {
        try (InputStream in = RagEvalFixture.class.getResourceAsStream(path)) {
            if (in == null) {
                throw new IllegalStateException("评测数据缺失: " + path);
            }
            return MAPPER.readValue(in, type);
        } catch (Exception e) {
            throw new IllegalStateException("解析评测数据失败: " + path, e);
        }
    }
}
