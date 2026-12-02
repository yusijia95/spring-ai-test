package com.yusijia.houseclientservices.agent.rag;

import com.yusijia.houseclientservices.agent.rag.parse.DocumentParseException;
import com.yusijia.houseclientservices.agent.rag.parse.DocumentParserRouter;
import com.yusijia.houseclientservices.agent.rag.parse.ParsedDocument;
import com.yusijia.houseclientservices.db.PostgresDataSource;
import com.yusijia.houseclientservices.exception.BizException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.task.TaskRejectedException;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.sql.Date;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 知识库文档管理：上传（异步解析入库）、列表、归档、重建向量。
 * <p>
 * 为什么必须异步：5MB PDF 切 100~200 片，DashScope embed 每批 10~25 条、1~3 秒/批，
 * 单文件入库 10~20 秒。同步接口在网关/浏览器上必然超时，而且超时后用户不知道
 * 文档到底入没入库——所以接口只做"落一行 processing + 提交任务"，立刻返回 docId。
 * <p>
 * 状态机：
 * <pre>
 *   processing --解析+向量化成功--> active
 *        |
 *        +--解析失败/embedding 失败/切不出内容--> failed（error_message 给用户看）
 *   active --归档--> archived（同时删切片，避免 ivfflat 索引被下架文档稀释）
 * </pre>
 * 版本语义沿用 {@link RagIngestionService}：同 title 上传新内容时，旧 active 自动转 archived。
 */
public class RagDocumentAdminService {

    private static final Logger log = LoggerFactory.getLogger(RagDocumentAdminService.class);

    public static final String STATUS_PROCESSING = "processing";
    public static final String STATUS_ACTIVE = "active";
    public static final String STATUS_ARCHIVED = "archived";
    public static final String STATUS_FAILED = "failed";

    private static final int MAX_TITLE_LENGTH = 200;

    private final PostgresDataSource pg;
    private final RagIngestionService ingestion;
    private final DocumentParserRouter router;
    private final ThreadPoolTaskExecutor executor;
    private final long maxUploadBytes;

    public RagDocumentAdminService(PostgresDataSource pg, RagIngestionService ingestion,
                                   DocumentParserRouter router, ThreadPoolTaskExecutor executor,
                                   long maxUploadBytes) {
        this.pg = pg;
        this.ingestion = ingestion;
        this.router = router;
        this.executor = executor;
        this.maxUploadBytes = maxUploadBytes;
    }

    public boolean isAvailable() {
        return pg != null && pg.isAvailable() && ingestion.isAvailable();
    }

    // ==================== 上传 ====================

    /**
     * 上传请求。{@code bytes} 在方法返回后不再被使用（异步任务持有的是副本引用，
     * multipart 的临时文件此时已可回收）。
     */
    public record UploadRequest(String filename, String title, String category, String visibility,
                                LocalDate effectiveFrom, LocalDate effectiveTo,
                                byte[] bytes, String operator) {
    }

    public record UploadResult(long docId, String title, String status, String message, boolean duplicate) {
    }

    /**
     * 落库 + 提交异步任务。校验全部在提交前完成，校验失败直接 400，不留半截行。
     */
    public UploadResult upload(UploadRequest req) {
        if (!isAvailable()) {
            throw new BizException("知识库未就绪（PostgreSQL 不可用），请稍后重试");
        }
        byte[] bytes = req.bytes();
        if (bytes == null || bytes.length == 0) {
            throw new BizException("文件内容为空");
        }
        if (bytes.length > maxUploadBytes) {
            throw new BizException("文件大小 " + mb(bytes.length) + "MB 超过上限 " + mb(maxUploadBytes) + "MB");
        }
        // multipart 文件名修复必须在任何使用之前：Tomcat 按 ISO-8859-1 解 multipart 头部，
        // 中文文件名会变成乱码并原样存进 title
        String filename = fixMultipartFilename(req.filename());
        if (filename == null || filename.isBlank()) {
            throw new BizException("缺少文件名");
        }
        if (!router.supports(filename)) {
            throw new BizException("不支持的文件类型，当前支持：" + String.join("、", router.supportedExtensions()));
        }

        String title = resolveTitle(req.title(), filename);
        String hash = RagIngestionService.sha256(bytes);
        String format = extensionOf(filename);
        String visibility = blankTo(req.visibility(), "all");
        if (!"all".equals(visibility) && !"agent".equals(visibility)) {
            throw new BizException("visibility 只能是 all（客户可见）或 agent（仅坐席可见）");
        }

        // 幂等：同 title + 同内容已 active，直接返回，不重复 embed（不重复计费）
        List<Map<String, Object>> existing = pg.jdbc().queryForList(
                "SELECT id, status FROM rag_document WHERE title = ? AND content_hash = ?", title, hash);
        if (!existing.isEmpty()) {
            long docId = ((Number) existing.get(0).get("id")).longValue();
            String status = String.valueOf(existing.get(0).get("status"));
            if (STATUS_ACTIVE.equals(status)) {
                return new UploadResult(docId, title, status, "内容未变化，已存在同名同内容文档", true);
            }
            // 失败/归档过的旧行：复用同一行重试，避免 UNIQUE(title, content_hash) 冲突
            pg.jdbc().update("UPDATE rag_document SET status = ?, error_message = NULL, warning = NULL, "
                            + "source_filename = ?, file_format = ?, file_size = ?, uploaded_by = ?, updated_at = now() "
                            + "WHERE id = ?",
                    STATUS_PROCESSING, filename, format, (long) bytes.length, req.operator(), docId);
            submit(docId, bytes, filename, title);
            return new UploadResult(docId, title, STATUS_PROCESSING, "已重新提交解析", false);
        }

        // 同 title 的旧 active 版本转 archived（版本语义）
        int archived = pg.jdbc().update(
                "UPDATE rag_document SET status = ?, updated_at = now() WHERE title = ? AND status = ?",
                STATUS_ARCHIVED, title, STATUS_ACTIVE);
        if (archived > 0) {
            log.info("知识库版本切换: title={} 归档旧版本 {} 篇", title, archived);
        }

        long docId = pg.jdbc().queryForList("""
                        INSERT INTO rag_document
                          (title, category, visibility, effective_from, effective_to, content_hash,
                           status, source_filename, file_format, file_size, uploaded_by)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                        RETURNING id
                        """,
                Long.class, title,
                blankTo(req.category(), "general"),
                visibility,
                req.effectiveFrom(), req.effectiveTo(), hash,
                STATUS_PROCESSING, filename, format, (long) bytes.length, req.operator()).get(0);

        submit(docId, bytes, filename, title);
        log.info("知识库上传已受理: docId={}, title={}, format={}, size={}KB, operator={}",
                docId, title, format, bytes.length / 1024, req.operator());
        return new UploadResult(docId, title, STATUS_PROCESSING, "已提交解析，请轮询状态", false);
    }

    private void submit(long docId, byte[] bytes, String filename, String title) {
        try {
            executor.execute(() -> process(docId, bytes, filename, title));
        } catch (TaskRejectedException e) {
            markFailed(docId, "上传队列已满（同时处理的文档过多），请稍后重试");
            throw new BizException("上传队列已满，请稍后重试");
        }
    }

    /** 异步任务体：解析 → 写切片 → 置 active；任何异常都落到 failed，不能把行卡在 processing */
    void process(long docId, byte[] bytes, String filename, String title) {
        try {
            ParsedDocument parsed = router.parse(bytes, filename);
            if (parsed.isBlank()) {
                markFailed(docId, parsed.hasWarning() ? parsed.warning() : "文档中没有可入库的文字内容");
                return;
            }
            int chunks = ingestion.replaceDocumentContent(docId, parsed.text());
            if (chunks < 0) {
                markFailed(docId, "向量化失败（embedding 服务不可用或限流），请稍后重试");
                return;
            }
            if (chunks == 0) {
                markFailed(docId, "切分后没有有效内容（可能只有标题或空白）");
                return;
            }
            pg.jdbc().update("UPDATE rag_document SET status = ?, chunk_count = ?, warning = ?, "
                            + "error_message = NULL, updated_at = now() WHERE id = ?",
                    STATUS_ACTIVE, chunks, parsed.hasWarning() ? parsed.warning() : null, docId);
            log.info("知识库解析入库完成: docId={}, title={}, 切片={}, format={}, warning={}",
                    docId, title, chunks, parsed.format(), parsed.warning());
        } catch (DocumentParseException e) {
            markFailed(docId, e.userMessage());
        } catch (RuntimeException e) {
            log.warn("知识库解析入库异常: docId={}, title={}, error={}", docId, title, e.getMessage(), e);
            markFailed(docId, "入库失败：" + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
        }
    }

    private void markFailed(long docId, String reason) {
        try {
            pg.jdbc().update("DELETE FROM rag_chunk WHERE document_id = ?", docId);
            pg.jdbc().update("UPDATE rag_document SET status = ?, chunk_count = 0, error_message = ?, "
                    + "updated_at = now() WHERE id = ?", STATUS_FAILED, truncate(reason, 1000), docId);
            log.warn("知识库入库失败: docId={}, reason={}", docId, reason);
        } catch (RuntimeException e) {
            log.warn("知识库失败状态回写失败: docId={}, error={}", docId, e.getMessage());
        }
    }

    // ==================== 列表 / 归档 / 重建 ====================

    public record DocumentSummary(long id, String title, String category, String visibility, String status,
                                  String format, String sourceFilename, long fileSize, int chunkCount,
                                  String warning, String errorMessage, String uploadedBy,
                                  LocalDate effectiveFrom, LocalDate effectiveTo,
                                  String createdAt, String updatedAt) {
    }

    public List<DocumentSummary> list(String status, int limit) {
        if (!isAvailable()) {
            return List.of();
        }
        int max = limit > 0 ? Math.min(limit, 200) : 50;
        List<Object> args = new ArrayList<>();
        StringBuilder sql = new StringBuilder("""
                SELECT id, title, category, visibility, status, file_format, source_filename, file_size,
                       chunk_count, warning, error_message, uploaded_by, effective_from, effective_to,
                       created_at, updated_at
                FROM rag_document
                """);
        if (status != null && !status.isBlank()) {
            sql.append(" WHERE status = ?");
            args.add(status.trim());
        }
        sql.append(" ORDER BY created_at DESC LIMIT ?");
        args.add(max);

        List<Map<String, Object>> rows = pg.jdbc().queryForList(sql.toString(), args.toArray());
        List<DocumentSummary> result = new ArrayList<>(rows.size());
        for (Map<String, Object> row : rows) {
            result.add(new DocumentSummary(
                    ((Number) row.get("id")).longValue(),
                    str(row.get("title")),
                    str(row.get("category")),
                    str(row.get("visibility")),
                    str(row.get("status")),
                    str(row.get("file_format")),
                    str(row.get("source_filename")),
                    row.get("file_size") == null ? 0L : ((Number) row.get("file_size")).longValue(),
                    row.get("chunk_count") == null ? 0 : ((Number) row.get("chunk_count")).intValue(),
                    str(row.get("warning")),
                    str(row.get("error_message")),
                    str(row.get("uploaded_by")),
                    localDate(row.get("effective_from")),
                    localDate(row.get("effective_to")),
                    timestamp(row.get("created_at")),
                    timestamp(row.get("updated_at"))));
        }
        return result;
    }

    /**
     * 归档（下架）。同时删切片：检索本来就过滤 status='active'，
     * 但留着切片会让 ivfflat 索引被已下架内容稀释，召回质量随下架次数单调下降。
     * 恢复只能重新上传——原始文件本来就不入库。
     *
     * @return 是否命中了一篇非 archived 文档
     */
    public boolean archive(long docId) {
        if (!isAvailable()) {
            throw new BizException("知识库未就绪（PostgreSQL 不可用）");
        }
        int updated = pg.jdbc().update(
                "UPDATE rag_document SET status = ?, updated_at = now() WHERE id = ? AND status <> ?",
                STATUS_ARCHIVED, docId, STATUS_ARCHIVED);
        if (updated == 0) {
            return false;
        }
        pg.jdbc().update("DELETE FROM rag_chunk WHERE document_id = ?", docId);
        pg.jdbc().update("UPDATE rag_document SET chunk_count = 0 WHERE id = ?", docId);
        log.info("知识库文档已归档: docId={}", docId);
        return true;
    }

    /**
     * 重建向量（换 embedding 模型/维度后使用）。不重新解析——原始文件不保留。
     *
     * @return 重建的切片数；文档不存在/没有切片返回 0；失败 -1
     */
    public int reindex(long docId) {
        if (!isAvailable()) {
            throw new BizException("知识库未就绪（PostgreSQL 不可用）");
        }
        Integer exists = pg.jdbc().queryForObject(
                "SELECT count(*) FROM rag_document WHERE id = ? AND status <> ?", Integer.class, docId, STATUS_ARCHIVED);
        if (exists == null || exists == 0) {
            throw new BizException("文档不存在或已归档");
        }
        return ingestion.reindexEmbeddings(docId);
    }

    // ==================== 工具 ====================

    public List<String> supportedFormats() {
        return router.supportedExtensions();
    }

    /**
     * multipart 文件名编码修复。
     * <p>
     * Tomcat 按 ISO-8859-1 解析 multipart 头部，UTF-8 的中文文件名会变成
     * "每个字节一个 Latin-1 字符"的乱码（{@code 税费指引.md} → {@code ç¨�è´¹æ��å¼•.md}），
     * 而且会原样存进 {@code title}，检索结果里就全是乱码。
     * <p>
     * 判定：原串所有字符都 ≤ 0xFF（说明是字节被逐个当 Latin-1 字符）且按 UTF-8
     * 重新解释后没有替换字符，才认为是误码并修复；否则原样返回。
     * 纯 ASCII 文件名重解码后不变，所以这条路径对英文文件名无副作用。
     */
    static String fixMultipartFilename(String raw) {
        if (raw == null || raw.isBlank()) {
            return raw;
        }
        boolean latin1Only = raw.chars().allMatch(c -> c <= 0xFF);
        if (!latin1Only) {
            return raw;
        }
        String decoded = new String(raw.getBytes(java.nio.charset.StandardCharsets.ISO_8859_1),
                java.nio.charset.StandardCharsets.UTF_8);
        return decoded.indexOf('\uFFFD') >= 0 ? raw : decoded;
    }

    private static String resolveTitle(String title, String filename) {
        String candidate = title == null || title.isBlank()
                ? com.yusijia.houseclientservices.agent.rag.parse.DocumentParser.titleOf(filename)
                : title.trim();
        return truncate(candidate, MAX_TITLE_LENGTH);
    }

    private static String extensionOf(String filename) {
        return com.yusijia.houseclientservices.agent.rag.parse.DocumentParser.extensionOf(filename);
    }

    private static String blankTo(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value.trim();
    }

    private static String truncate(String value, int max) {
        if (value == null) {
            return null;
        }
        return value.length() <= max ? value : value.substring(0, max);
    }

    private static String str(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    private static LocalDate localDate(Object value) {
        if (value instanceof Date d) {
            return d.toLocalDate();
        }
        if (value instanceof LocalDate d) {
            return d;
        }
        return null;
    }

    private static String timestamp(Object value) {
        if (value instanceof Timestamp t) {
            return t.toInstant().toString();
        }
        return value == null ? null : String.valueOf(value);
    }

    private static String mb(long bytes) {
        return String.format(java.util.Locale.ROOT, "%.1f", bytes / 1024.0 / 1024.0);
    }
}
