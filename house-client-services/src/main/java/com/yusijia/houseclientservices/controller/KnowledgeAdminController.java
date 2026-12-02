package com.yusijia.houseclientservices.controller;

import com.yusijia.houseclientservices.agent.rag.RagDocumentAdminService;
import com.yusijia.houseclientservices.security.Authorization;
import com.yusijia.houseclientservices.security.PermissionPoints;
import com.yusijia.houseclientservices.security.UserContext;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 知识库文档管理（上传 / 列表 / 归档 / 重建向量）。
 * <p>
 * 全部端点要求 {@link PermissionPoints#RAG_KNOWLEDGE_WRITE}（仅坐席）：
 * 检索是"读公司口径"，写入是"改公司口径"，客户能改就等于 RAG 答案不可信。
 * <p>
 * 上传是<b>异步</b>：接口只返回 {@code processing} 的 docId，前端轮询
 * {@code GET /documents} 看状态。同步解析 + 向量化单文件要 10~20 秒，必然超时。
 * <p>
 * 端点：
 * <ul>
 *   <li>{@code GET    /api/agent/knowledge/formats} — 支持的扩展名（给前端 accept）</li>
 *   <li>{@code POST   /api/agent/knowledge/documents} — multipart 上传</li>
 *   <li>{@code GET    /api/agent/knowledge/documents} — 列表（可按 status 过滤）</li>
 *   <li>{@code DELETE /api/agent/knowledge/documents/{id}} — 归档（下架并删切片）</li>
 *   <li>{@code POST   /api/agent/knowledge/documents/{id}/reindex} — 重建向量</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/agent/knowledge")
public class KnowledgeAdminController {

    private final RagDocumentAdminService adminService;

    public KnowledgeAdminController(RagDocumentAdminService adminService) {
        this.adminService = adminService;
    }

    private UserContext requireWrite(HttpServletRequest http) {
        return Authorization.requirePermission(http, PermissionPoints.RAG_KNOWLEDGE_WRITE);
    }

    /** 支持的文件类型。前端用它渲染 accept 与提示文案，避免"后端支持了前端不让选"。 */
    @GetMapping("/formats")
    public ResponseEntity<Map<String, Object>> formats(HttpServletRequest http) {
        requireWrite(http);
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("extensions", adminService.supportedFormats());
        resp.put("available", adminService.isAvailable());
        return ResponseEntity.ok(resp);
    }

    /**
     * 上传并异步入库。
     *
     * @param visibility {@code all}（客户可见）/ {@code agent}（仅坐席可见），默认 all
     * @return 202 + docId/status=processing；同内容已存在时 200 + duplicate=true
     */
    @PostMapping(value = "/documents", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<Map<String, Object>> upload(
            @RequestParam("file") MultipartFile file,
            @RequestParam(required = false) String title,
            @RequestParam(required = false) String category,
            @RequestParam(required = false) String visibility,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate effectiveFrom,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate effectiveTo,
            HttpServletRequest http) throws IOException {
        UserContext user = requireWrite(http);
        RagDocumentAdminService.UploadResult result = adminService.upload(
                new RagDocumentAdminService.UploadRequest(
                        file.getOriginalFilename(), title, category, visibility,
                        effectiveFrom, effectiveTo, file.getBytes(), user.username()));

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("docId", result.docId());
        resp.put("title", result.title());
        resp.put("status", result.status());
        resp.put("message", result.message());
        resp.put("duplicate", result.duplicate());
        return ResponseEntity.status(result.duplicate() ? HttpStatus.OK : HttpStatus.ACCEPTED).body(resp);
    }

    /** 文档列表（默认最近 50 条）。status 可选：processing/active/archived/failed。 */
    @GetMapping("/documents")
    public ResponseEntity<List<RagDocumentAdminService.DocumentSummary>> list(
            @RequestParam(required = false) String status,
            @RequestParam(defaultValue = "50") int limit,
            HttpServletRequest http) {
        requireWrite(http);
        return ResponseEntity.ok(adminService.list(status, limit));
    }

    /** 归档（下架）。幂等：已归档的返回 archived=false。 */
    @DeleteMapping("/documents/{id}")
    public ResponseEntity<Map<String, Object>> archive(@PathVariable long id, HttpServletRequest http) {
        requireWrite(http);
        boolean archived = adminService.archive(id);
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("docId", id);
        resp.put("archived", archived);
        resp.put("message", archived ? "已归档" : "文档不存在或已归档");
        return ResponseEntity.ok(resp);
    }

    /**
     * 重建向量（换 embedding 模型/维度后用）。
     * <p>
     * 不重新解析：原始文件不入库，只存切片。要改内容请重新上传。
     */
    @PostMapping("/documents/{id}/reindex")
    public ResponseEntity<Map<String, Object>> reindex(@PathVariable long id, HttpServletRequest http) {
        requireWrite(http);
        int chunks = adminService.reindex(id);
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("docId", id);
        resp.put("chunks", chunks);
        resp.put("message", chunks >= 0 ? "向量已重建" : "重建失败，请查看服务日志");
        return ResponseEntity.ok(resp);
    }
}
