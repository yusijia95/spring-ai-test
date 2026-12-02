package com.yusijia.houseclientservices.agent.rag.parse;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * DashScope OCR 客户端的纯单测：请求体拼装 + 响应解析 + 错误翻译。
 * <p>
 * 不发起真实 HTTP 请求（识别质量与限流由 E2E 验证），但这两块最容易写错：
 * data URL 少了前缀、字段路径取错（{@code text} vs {@code ocr_result.processed_text}）、
 * 把服务端错误当成"图片没有文字"。
 */
class DashScopeImageTextExtractorTest {

    private static final String URL = "https://example.invalid/ocr";

    private static DashScopeImageTextExtractor extractor(String apiKey) {
        return new DashScopeImageTextExtractor(apiKey, URL, "qwen-vl-ocr", 30);
    }

    @Test
    void 没有APIKey时不可用() {
        assertFalse(extractor("").isAvailable());
        assertFalse(extractor("   ").isAvailable());
        assertFalse(extractor(null).isAvailable());
        assertTrue(extractor("sk-test").isAvailable());
    }

    @Test
    void 不可用时extract直接报未启用() {
        DocumentParseException e = assertThrows(DocumentParseException.class,
                () -> extractor("").extract(new byte[]{1, 2, 3}, "image/png"));
        assertTrue(e.userMessage().contains("未启用"), e.userMessage());
    }

    @Test
    void 请求体包含模型与dataUrl() {
        byte[] bytes = "abc".getBytes(StandardCharsets.UTF_8);
        String payload = extractor("sk-test").buildPayload(bytes, "image/png");
        assertTrue(payload.contains("\"model\":\"qwen-vl-ocr\""), payload);
        assertTrue(payload.contains("data:image/png;base64,YWJj"), payload);
        assertTrue(payload.contains("\"role\":\"user\""), payload);
    }

    @Test
    void 解析通用text字段() {
        String body = """
                {"output":{"choices":[{"message":{"content":[{"text":"一、政策正文"}]}}]}}
                """;
        assertEquals("一、政策正文", DashScopeImageTextExtractor.parseText(body));
    }

    @Test
    void 解析qwenVlOcr专用字段() {
        String body = """
                {"output":{"choices":[{"message":{"content":[
                  {"ocr_result":{"processed_text":"南京市住房公积金管理中心"}}
                ]}}]}}
                """;
        assertEquals("南京市住房公积金管理中心", DashScopeImageTextExtractor.parseText(body));
    }

    @Test
    void 响应为空数组时返回空串() {
        String body = """
                {"output":{"choices":[{"message":{"content":[]}}]}}
                """;
        assertEquals("", DashScopeImageTextExtractor.parseText(body));
    }

    @Test
    void 服务端错误信息翻译成可读原因() {
        String body = """
                {"code":"InvalidApiKey","message":"Invalid API-key provided.","request_id":"x"}
                """;
        DocumentParseException e = assertThrows(DocumentParseException.class,
                () -> DashScopeImageTextExtractor.parseText(body));
        assertTrue(e.userMessage().contains("InvalidApiKey"), e.userMessage());
        assertTrue(e.userMessage().contains("Invalid API-key provided."), e.userMessage());
    }

    @Test
    void 空响应体直接报错而不是当成没有文字() {
        assertThrows(DocumentParseException.class, () -> DashScopeImageTextExtractor.parseText(""));
        assertThrows(DocumentParseException.class, () -> DashScopeImageTextExtractor.parseText(null));
        assertThrows(DocumentParseException.class, () -> DashScopeImageTextExtractor.parseText("not-json"));
    }
}
