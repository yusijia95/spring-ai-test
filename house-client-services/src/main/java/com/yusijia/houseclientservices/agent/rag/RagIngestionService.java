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
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] bytes = digest.digest(input.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(bytes);
        } catch (Exception e) {
            return Integer.toHexString(input.hashCode());
        }
    }

    private static String shortHash(String hash) {
        return hash.length() > 12 ? hash.substring(0, 12) : hash;
    }

    private static boolean hasText(String s) {
        return s != null && !s.isBlank();
    }
}
