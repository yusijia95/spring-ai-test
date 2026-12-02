package com.yusijia.houseclientservices.exception;
import com.yusijia.houseclientservices.security.AccessDeniedException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.util.Map;

/**
 * 全局异常 -> HTTP 状态码。
 * <p>
 * 权限拒绝（未登录/无权限/会话归属不符）-> 403，业务校验失败 -> 400，
 * 其余 -> 500。骨架阶段只翻译状态码与一句话，详细报错不直接回显给前端
 * （避免把 SQL/堆栈泄漏出去）。
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    @ExceptionHandler(AccessDeniedException.class)
    public ResponseEntity<Map<String, String>> accessDenied(AccessDeniedException e) {
        log.info("auth: 访问被拒 {}", e.getMessage());
        return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of("error", e.getMessage()));
    }

    @ExceptionHandler(BizException.class)
    public ResponseEntity<Map<String, String>> biz(BizException e) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(Map.of("error", e.getMessage()));
    }

    /**
     * 文档解析失败属于"用户传的文件有问题"，不是服务端错误，回 400 + 可操作文案。
     * 典型：加密 PDF、.doc 改了后缀、扫描件没有文字层。
     */
    @ExceptionHandler(com.yusijia.houseclientservices.agent.rag.parse.DocumentParseException.class)
    public ResponseEntity<Map<String, String>> parseFailed(
            com.yusijia.houseclientservices.agent.rag.parse.DocumentParseException e) {
        log.info("文档解析失败: {}", e.userMessage());
        return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(Map.of("error", e.userMessage()));
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<Map<String, String>> other(Exception e) {
        log.error("未处理异常", e);
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                .body(Map.of("error", "服务内部错误，请稍后重试"));
    }
}
