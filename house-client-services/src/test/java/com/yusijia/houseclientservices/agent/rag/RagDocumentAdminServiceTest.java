package com.yusijia.houseclientservices.agent.rag;

import com.yusijia.houseclientservices.agent.rag.parse.DocumentParser;
import com.yusijia.houseclientservices.agent.rag.parse.DocumentParserRouter;
import com.yusijia.houseclientservices.agent.rag.parse.PlainTextParser;
import com.yusijia.houseclientservices.exception.BizException;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 知识库上传的<b>前置校验</b>测试（不连 PG、不 embed、不起线程池）。
 * <p>
 * 校验必须发生在落库与提交异步任务之前：否则用户传个 30MB 的 zip，
 * 库里多一行 processing，后台任务再失败，前端要轮询好几秒才看到错误。
 * <p>
 * 状态流转（processing → active/failed）依赖真实 PG，放在 E2E 验证。
 */
class RagDocumentAdminServiceTest {

    private static final long MAX_BYTES = 1024 * 1024;

    /** 覆盖 isAvailable 的测试子类：pg/ingestion 传 null，校验路径不会用到它们。 */
    private static final class TestService extends RagDocumentAdminService {
        TestService() {
            super(null, null,
                    new DocumentParserRouter(List.<DocumentParser>of(new PlainTextParser())),
                    null, MAX_BYTES);
        }

        @Override
        public boolean isAvailable() {
            return true;
        }
    }

    private static RagDocumentAdminService.UploadRequest req(String filename, byte[] bytes) {
        return new RagDocumentAdminService.UploadRequest(
                filename, null, null, null, null, null, bytes, "agent1");
    }

    @Test
    void 空文件直接拒绝() {
        BizException e = assertThrows(BizException.class,
                () -> new TestService().upload(req("a.md", new byte[0])));
        assertTrue(e.getMessage().contains("为空"), e.getMessage());
    }

    @Test
    void 超过大小上限直接拒绝() {
        byte[] big = new byte[(int) MAX_BYTES + 1];
        BizException e = assertThrows(BizException.class,
                () -> new TestService().upload(req("a.md", big)));
        assertTrue(e.getMessage().contains("超过上限"), e.getMessage());
    }

    @Test
    void 不支持的类型直接拒绝并列出支持清单() {
        BizException e = assertThrows(BizException.class,
                () -> new TestService().upload(req("a.zip", "PK".getBytes(StandardCharsets.UTF_8))));
        assertTrue(e.getMessage().contains("不支持"), e.getMessage());
        assertTrue(e.getMessage().contains("md"), e.getMessage());
    }

    @Test
    void visibility只能是all或agent() {
        byte[] content = "# 标题\n内容".getBytes(StandardCharsets.UTF_8);
        BizException e = assertThrows(BizException.class,
                () -> new TestService().upload(new RagDocumentAdminService.UploadRequest(
                        "a.md", null, null, "public", null, null, content, "agent1")));
        assertTrue(e.getMessage().contains("visibility"), e.getMessage());
    }

    @Test
    void 支持格式来自解析器注册表() {
        List<String> formats = new TestService().supportedFormats();
        assertTrue(formats.contains("md"));
        assertTrue(formats.contains("txt"));
    }

    @Test
    void 文件哈希与文本哈希一致() {
        // 同一份内容的字节哈希必须等于文本哈希，否则上传幂等与 ingestMarkdown 幂等会打架
        String text = "南京二手房税费说明";
        assertEquals(RagIngestionService.sha256(text),
                RagIngestionService.sha256(text.getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void 修复multipart中文文件名乱码() {
        // Tomcat 按 ISO-8859-1 解 multipart 头部：UTF-8 字节被逐个当成 Latin-1 字符
        String garbled = new String("税费指引.md".getBytes(StandardCharsets.UTF_8),
                StandardCharsets.ISO_8859_1);
        assertEquals("税费指引.md", RagDocumentAdminService.fixMultipartFilename(garbled));
    }

    @Test
    void 正常Unicode文件名不被二次转码() {
        assertEquals("税费指引.md", RagDocumentAdminService.fixMultipartFilename("税费指引.md"));
        assertEquals("policy.pdf", RagDocumentAdminService.fixMultipartFilename("policy.pdf"));
        assertEquals(null, RagDocumentAdminService.fixMultipartFilename(null));
    }
}
