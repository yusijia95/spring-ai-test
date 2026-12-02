package com.yusijia.houseclientservices.agent.rag;

import com.yusijia.houseclientservices.db.PostgresDataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.embedding.EmbeddingModel;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

/**
 * RAG 入库 pipeline：Markdown 文档 → 切分（带标题路径）→ 向量化 → 幂等 upsert。
 * <p>
 * 版本化：同 title 的新版本会 archive 旧版本；检索只查 active。
 * 幂等：内容 sha256 没变直接跳过，不重复 embed（不重复计费）。
 * 失败回滚：embed 中途失败时把刚插的 document + chunk 删掉，不留半截文档。
 * <p>
 * 旁路能力：PG 不可用时静默跳过，不抛异常。
 */
public class RagIngestionService {

    private static final Logger log = LoggerFactory.getLogger(RagIngestionService.class);

    private final PostgresDataSource pg;
    private final EmbeddingModel embeddingModel;
    private final int maxChars;
    private final int overlapChars;

    public RagIngestionService(PostgresDataSource pg, EmbeddingModel embeddingModel,
                               int maxChars, int overlapChars) {
        this.pg = pg;
        this.embeddingModel = embeddingModel;
        this.maxChars = Math.max(maxChars, 100);
        this.overlapChars = Math.max(overlapChars, 0);
    }

    public boolean isAvailable() {
        return pg != null && pg.isAvailable();
    }

    /**
     * 入库一篇 Markdown 文档。
     *
     * @return 写入的切片数；内容未变（幂等跳过）返回 0；PG 不可用或失败返回 -1
     */
    public int ingestMarkdown(String title, String category, String visibility,
                              LocalDate effectiveFrom, LocalDate effectiveTo, String markdown) {
        if (!isAvailable() || !hasText(title) || !hasText(markdown)) {
            return -1;
        }
        String hash = sha256(markdown);
        try {
            // 幂等：同 title 且内容没变且 active → 跳过
            List<Long> sameHash = pg.jdbc().queryForList(
                    "SELECT id FROM rag_document WHERE title = ? AND content_hash = ? AND status = 'active'",
                    Long.class, title, hash);
            if (!sameHash.isEmpty()) {
                log.info("RAG 入库跳过（内容未变）: title={}", title);
                return 0;
            }
            // 新版本：archive 旧版本
            pg.jdbc().update("UPDATE rag_document SET status = 'archived', updated_at = now() WHERE title = ? AND status = 'active'", title);
            int docId = pg.jdbc().queryForList(
                    "INSERT INTO rag_document (title, category, visibility, effective_from, effective_to, content_hash) "
                            + "VALUES (?, ?, ?, ?, ?, ?) RETURNING id",
                    Integer.class, title,
                    category == null ? "general" : category,
                    visibility == null ? "all" : visibility,
                    effectiveFrom, effectiveTo, hash).get(0);

            List<Chunk> chunks = chunkMarkdown(markdown, maxChars, overlapChars);
            if (chunks.isEmpty()) {
                // 空文档：不留主表孤儿
                pg.jdbc().update("DELETE FROM rag_document WHERE id = ?", docId);
                return 0;
            }

            // 批量 embed；失败时整篇回滚（embedding 429/超时是主要失败模式）
            List<String> texts = new ArrayList<>(chunks.size());
            for (Chunk chunk : chunks) {
                texts.add(chunk.content());
            }
            List<float[]> vectors;
            try {
                vectors = embeddingModel.embed(texts);
            } catch (RuntimeException e) {
                rollback(docId);
                log.warn("RAG 入库失败（embedding 异常），已回滚: title={}, error={}", title, e.getMessage());
                return -1;
            }
            for (int i = 0; i < chunks.size(); i++) {
                pg.jdbc().update(
                        "INSERT INTO rag_chunk (document_id, chunk_no, heading_path, content, embedding) VALUES (?, ?, ?, ?, ?::vector)",
                        docId, i + 1, chunks.get(i).headingPath(), chunks.get(i).content(), toVectorLiteral(vectors.get(i)));
            }
            log.info("RAG 入库完成: title={}, 切片={}, hash={}", title, chunks.size(), shortHash(hash));
            return chunks.size();
        } catch (RuntimeException e) {
            log.warn("RAG 入库失败: title={}, error={}", title, e.getMessage());
            return -1;
        }
    }

    private void rollback(int docId) {
        try {
            pg.jdbc().update("DELETE FROM rag_document WHERE id = ?", docId);
        } catch (RuntimeException e) {
            log.warn("RAG 回滚失败: docId={}, error={}", docId, e.getMessage());
        }
    }

    // ==================== 上传入口（异步）专用 ====================

    /**
     * 把解析后的文本写入<b>已存在</b>的文档行（上传流程里 document 由管理服务先建成
     * {@code processing}，解析完成后再回填内容）。
     * <p>
     * 与 {@link #ingestMarkdown} 的分工：后者是"整篇文档"语义（自己建行、自己 archive 旧版本），
     * 前者是"行已存在，只写切片"，因为上传接口必须在解析前就返回 docId 给前端轮询。
     * <p>
     * 顺序很关键：<b>先 embed 再删旧 chunk</b>。反过来一旦 embed 失败（429/超时是常态），
     * 旧内容已经被删掉，这篇文档就从知识库里凭空消失了。
     *
     * @return 写入的切片数；文本为空返回 0；PG 不可用或失败返回 -1
     */
    public int replaceDocumentContent(long docId, String markdown) {
        if (!isAvailable() || !hasText(markdown)) {
            return -1;
        }
        List<Chunk> chunks = chunkMarkdown(markdown, maxChars, overlapChars);
        if (chunks.isEmpty()) {
            return 0;
        }
        List<String> texts = new ArrayList<>(chunks.size());
        for (Chunk chunk : chunks) {
            texts.add(chunk.content());
        }
        List<float[]> vectors;
        try {
            vectors = embeddingModel.embed(texts);
        } catch (RuntimeException e) {
            log.warn("RAG 写入失败（embedding 异常）: docId={}, error={}", docId, e.getMessage());
            return -1;
        }
        try {
            pg.jdbc().update("DELETE FROM rag_chunk WHERE document_id = ?", docId);
            for (int i = 0; i < chunks.size(); i++) {
                pg.jdbc().update(
                        "INSERT INTO rag_chunk (document_id, chunk_no, heading_path, content, embedding) "
                                + "VALUES (?, ?, ?, ?, ?::vector)",
                        docId, i + 1, chunks.get(i).headingPath(), chunks.get(i).content(),
                        toVectorLiteral(vectors.get(i)));
            }
            pg.jdbc().update(
                    "UPDATE rag_document SET chunk_count = ?, updated_at = now() WHERE id = ?",
                    chunks.size(), docId);
            log.info("RAG 写入完成: docId={}, 切片={}", docId, chunks.size());
            return chunks.size();
        } catch (RuntimeException e) {
            log.warn("RAG 写入失败: docId={}, error={}", docId, e.getMessage());
            return -1;
        }
    }

    /**
     * 重建一篇文档的向量：用已有切片原文重新 embed，<b>不重新解析</b>。
     * <p>
     * 适用场景只有一个——换 embedding 模型/维度。原始文件不入库（只存切片），
     * 所以"重新解析"必须重新上传，不能靠这个方法。
     *
     * @return 重建的切片数；没有切片返回 0；失败返回 -1
     */
    public int reindexEmbeddings(long docId) {
        if (!isAvailable()) {
            return -1;
        }
        try {
            List<Map<String, Object>> rows = pg.jdbc().queryForList(
                    "SELECT chunk_no, content FROM rag_chunk WHERE document_id = ? ORDER BY chunk_no", docId);
            if (rows.isEmpty()) {
                return 0;
            }
            List<String> texts = new ArrayList<>(rows.size());
            for (Map<String, Object> row : rows) {
                texts.add(String.valueOf(row.get("content")));
            }
            List<float[]> vectors = embeddingModel.embed(texts);
            for (int i = 0; i < rows.size(); i++) {
                pg.jdbc().update("UPDATE rag_chunk SET embedding = ?::vector WHERE document_id = ? AND chunk_no = ?",
                        toVectorLiteral(vectors.get(i)), docId, ((Number) rows.get(i).get("chunk_no")).intValue());
            }
            pg.jdbc().update("UPDATE rag_document SET updated_at = now() WHERE id = ?", docId);
            log.info("RAG 向量重建完成: docId={}, 切片={}", docId, rows.size());
            return rows.size();
        } catch (RuntimeException e) {
            log.warn("RAG 向量重建失败: docId={}, error={}", docId, e.getMessage());
            return -1;
        }
    }

    // ==================== 切分（纯函数，可单测） ====================

    /**
     * 切分参数：
     *
     * @param md       Markdown 原文
     * @param maxChars 单片最大字符数
     * @param overlap  相邻切片重叠字符数
     */
    public record Chunk(String headingPath, String content) {
    }

    /**
     * 按 Markdown 标题切节，节内超长再按句号/换行切，相邻片重叠 overlap 字符。
     * <p>
     * 标题路径取祖先标题用 / 拼接（如"税费/增值税/普通住宅"），给检索结果当定位线索。
     * 第一个非标题内容（前言）的 headingPath 为空串。
     */
    static List<Chunk> chunkMarkdown(String md, int maxChars, int overlap) {
        List<Chunk> result = new ArrayList<>();
        if (md == null || md.isBlank()) {
            return result;
        }
        maxChars = Math.max(maxChars, 100);
        overlap = Math.max(overlap, 0);
        // 解析出（headingPath, sectionText）序列；h3[i] 记第 i+1 级标题的当前值
        List<String[]> sections = new ArrayList<>();
        String[] h3 = {"", "", ""};
        StringBuilder section = new StringBuilder();
        for (String line : md.replace("\r\n", "\n").split("\n", -1)) {
            int level = headingLevel(line);
            if (level > 0) {
                if (section.length() > 0) {
                    sections.add(new String[]{pathOf(h3), section.toString()});
                    section.setLength(0);
                }
                // 当前级标题更新，更深层级作废（# A 之后不会再出现 A 下的 ##）
                for (int i = level; i < 3; i++) {
                    h3[i] = "";
                }
                h3[level - 1] = line.substring(level).trim();
            } else {
                section.append(line).append('\n');
            }
        }
        if (section.length() > 0) {
            sections.add(new String[]{pathOf(h3), section.toString()});
        }
        for (String[] s : sections) {
            String text = s[1].trim();
            if (text.isEmpty()) {
                continue;
            }
            if (text.length() <= maxChars) {
                result.add(new Chunk(s[0], text));
            } else {
                result.addAll(splitLong(s[0], text, maxChars, overlap));
            }
        }
        return result;
    }

    private static int headingLevel(String line) {
        int n = 0;
        while (n < line.length() && line.charAt(n) == '#') {
            n++;
        }
        // "# title"：# 后必须有空格才算标题（避免匹配代码里的 #include 之类）
        return n >= 1 && n <= 3 && n < line.length() && line.charAt(n) == ' ' ? n : 0;
    }

    private static String pathOf(String[] h3) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 3; i++) {
            if (h3[i] == null || h3[i].isEmpty()) {
                break;
            }
            if (sb.length() > 0) {
                sb.append('/');
            }
            sb.append(h3[i]);
        }
        return sb.toString();
    }

    /** 超长节：优先在句号/换行处断句，每片 <= maxChars，相邻片尾部重叠 overlap 字符 */
    private static List<Chunk> splitLong(String headingPath, String text, int maxChars, int overlap) {
        List<Chunk> parts = new ArrayList<>();
        int start = 0;
        int len = text.length();
        while (start < len) {
            int end = Math.min(start + maxChars, len);
            if (end < len) {
                // 在 [end - maxChars/2, end] 内找最近的句子边界（。！？.!?\n），找不到就硬切
                int boundary = -1;
                for (int i = end; i > start + maxChars / 2; i--) {
                    char c = text.charAt(i);
                    if (c == '。' || c == '！' || c == '？' || c == '.' || c == '!' || c == '?' || c == '\n') {
                        boundary = i + 1;
                        break;
                    }
                }
                if (boundary > start) {
                    end = boundary;
                }
            }
            String piece = text.substring(start, end).trim();
            if (!piece.isEmpty()) {
                parts.add(new Chunk(headingPath, piece));
            }
            if (end >= len) {
                break;
            }
            // 下一片起点：回退 overlap 个字符，保证重叠
            start = Math.max(start + 1, end - overlap);
        }
        return parts;
    }

    // ==================== 向量字面量 ====================

    static String toVectorLiteral(float[] vector) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < vector.length; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(vector[i]);
        }
        return sb.append(']').toString();
    }

    static String sha256(String input) {
        return sha256(input.getBytes(StandardCharsets.UTF_8));
    }

    /** 文件字节的哈希（上传幂等用；与文本哈希分开，避免把二进制当 UTF-8 读） */
    static String sha256(byte[] bytes) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(bytes));
        } catch (Exception e) {
            return Integer.toHexString(java.util.Arrays.hashCode(bytes));
        }
    }

    private static String shortHash(String hash) {
        return hash.length() > 12 ? hash.substring(0, 12) : hash;
    }

    private static boolean hasText(String s) {
        return s != null && !s.isBlank();
    }
}
