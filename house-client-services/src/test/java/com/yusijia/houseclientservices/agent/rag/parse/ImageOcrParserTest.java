package com.yusijia.houseclientservices.agent.rag.parse;

import org.junit.jupiter.api.Test;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 图片解析器单测（假 OCR，不联网、不烧额度）。
 * <p>
 * 覆盖的是"解析器自己的责任"：扩展名注册、未启用时的可读报错、
 * Markdown 前缀、空结果转警告、异常透传、大图压缩后的 MIME 变更。
 * 真实识别质量由 E2E 验证（上传真图片 → active）。
 */
class ImageOcrParserTest {

    private static final byte[] PNG = {(byte) 0x89, 'P', 'N', 'G', 1, 2, 3};

    private static final class FakeExtractor implements ImageTextExtractor {
        private boolean available = true;
        private String result = "";
        private RuntimeException error;
        private String lastMime;

        @Override
        public boolean isAvailable() {
            return available;
        }

        @Override
        public String extract(byte[] imageBytes, String mimeType) {
            this.lastMime = mimeType;
            if (error != null) {
                throw error;
            }
            return result;
        }
    }

    @Test
    void 注册六种图片格式() {
        ImageOcrParser parser = new ImageOcrParser(new FakeExtractor());
        assertEquals(Set.of("png", "jpg", "jpeg", "webp", "bmp", "gif"), parser.extensions());
    }

    @Test
    void 空文件直接拒绝() {
        ImageOcrParser parser = new ImageOcrParser(new FakeExtractor());
        DocumentParseException e = assertThrows(DocumentParseException.class,
                () -> parser.parse(new byte[0], "a.png"));
        assertTrue(e.userMessage().contains("为空"), e.userMessage());
    }

    @Test
    void OCR未启用时报出可操作原因() {
        FakeExtractor extractor = new FakeExtractor();
        extractor.available = false;
        ImageOcrParser parser = new ImageOcrParser(extractor);
        DocumentParseException e = assertThrows(DocumentParseException.class,
                () -> parser.parse(PNG, "通知.png"));
        assertTrue(e.userMessage().contains("未启用"), e.userMessage());
        assertTrue(e.userMessage().contains("ALI_BAILIAN_KEY"), e.userMessage());
    }

    @Test
    void 识别结果加上图片文字标题() {
        FakeExtractor extractor = new FakeExtractor();
        extractor.result = "一、连续缴存满3个月可提取。\n\n二、租房提取上限1800元。";
        ImageOcrParser parser = new ImageOcrParser(extractor);

        ParsedDocument doc = parser.parse(PNG, "公积金通知.png");

        assertEquals("公积金通知", doc.title());
        assertEquals("png", doc.format());
        assertFalse(doc.hasWarning());
        assertTrue(doc.text().startsWith("# 图片文字"), doc.text());
        assertTrue(doc.text().contains("连续缴存满3个月可提取"), doc.text());
        // MIME 由扩展名决定，传给 OCR 用于拼 data URL
        assertEquals("image/png", extractor.lastMime);
    }

    @Test
    void jpeg扩展名映射到imageJpeg() {
        FakeExtractor extractor = new FakeExtractor();
        extractor.result = "认购须知正文内容";
        new ImageOcrParser(extractor).parse(PNG, "photo.JPEG");
        assertEquals("image/jpeg", extractor.lastMime);
    }

    @Test
    void 没识别到文字返回警告而不是异常() {
        FakeExtractor extractor = new FakeExtractor();
        extractor.result = "   ";
        ImageOcrParser parser = new ImageOcrParser(extractor);

        ParsedDocument doc = parser.parse(PNG, "空白图.png");

        assertTrue(doc.isBlank());
        assertTrue(doc.hasWarning());
        assertTrue(doc.warning().contains("未识别到文字"), doc.warning());
    }

    @Test
    void 识别服务异常原样透传给上层() {
        FakeExtractor extractor = new FakeExtractor();
        extractor.error = new DocumentParseException("图片文字识别服务限流（免费额度可能已用尽），请稍后重试。");
        ImageOcrParser parser = new ImageOcrParser(extractor);

        DocumentParseException e = assertThrows(DocumentParseException.class,
                () -> parser.parse(PNG, "a.png"));
        assertTrue(e.userMessage().contains("限流"), e.userMessage());
    }

    @Test
    void 扩展名到MIME的映射() {
        assertEquals("image/jpeg", ImageOcrParser.mimeOf("jpg"));
        assertEquals("image/jpeg", ImageOcrParser.mimeOf("jpeg"));
        assertEquals("image/webp", ImageOcrParser.mimeOf("webp"));
        assertEquals("image/bmp", ImageOcrParser.mimeOf("bmp"));
        assertEquals("image/gif", ImageOcrParser.mimeOf("gif"));
        assertEquals("image/png", ImageOcrParser.mimeOf("png"));
        assertEquals("image/png", ImageOcrParser.mimeOf(null));
    }

    @Test
    void 小图不压缩原样送识别() {
        ImageOcrParser.Prepared prepared = ImageOcrParser.prepare(PNG, "png");
        assertEquals("image/png", prepared.mimeType());
        assertEquals(PNG.length, prepared.bytes().length);
    }

    @Test
    void 超过体积上限的图片压缩后转JPEG() throws Exception {
        // BMP 不压缩：1600×900×3 ≈ 4.3MB，刚好越过 4MB 阈值，且解码很快
        BufferedImage image = new BufferedImage(1600, 900, BufferedImage.TYPE_INT_RGB);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(image, "bmp", out);
        byte[] bmp = out.toByteArray();
        assertTrue(bmp.length > ImageOcrParser.MAX_INLINE_BYTES, "样本应超过阈值: " + bmp.length);

        ImageOcrParser.Prepared prepared = ImageOcrParser.prepare(bmp, "bmp");

        assertEquals("image/jpeg", prepared.mimeType());
        assertTrue(prepared.bytes().length < bmp.length);
        // 输出必须是能再次解码的真实图片，不能只是"字节变小了"
        assertTrue(ImageIO.read(new java.io.ByteArrayInputStream(prepared.bytes())) != null);
    }

    @Test
    void 超大webp无法本地压缩时给出转换建议() {
        byte[] fake = new byte[(int) ImageOcrParser.MAX_INLINE_BYTES + 16];
        DocumentParseException e = assertThrows(DocumentParseException.class,
                () -> ImageOcrParser.prepare(fake, "webp"));
        assertTrue(e.userMessage().contains("无法压缩"), e.userMessage());
        assertTrue(e.userMessage().contains("JPG"), e.userMessage());
    }

    @Test
    void 阈值内的宽图不重编码保持原尺寸() throws Exception {
        // 3000×600 的纯色 PNG 体积很小：体积阈值内不压缩，避免无谓的 CPU 开销
        BufferedImage wide = new BufferedImage(3000, 600, BufferedImage.TYPE_INT_RGB);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(wide, "png", out);
        assertTrue(out.size() < ImageOcrParser.MAX_INLINE_BYTES);

        ImageOcrParser.Prepared prepared = ImageOcrParser.prepare(out.toByteArray(), "png");
        BufferedImage decoded = ImageIO.read(new java.io.ByteArrayInputStream(prepared.bytes()));
        assertEquals(3000, decoded.getWidth());
    }

    @Test
    void 标题取文件名并去掉目录与扩展名() {
        FakeExtractor extractor = new FakeExtractor();
        extractor.result = "正文";
        ParsedDocument doc = new ImageOcrParser(extractor).parse(PNG, "dir/公告.jpg");
        assertEquals("公告", doc.title());
        assertEquals("jpg", doc.format());
        assertTrue(doc.text().contains("正文"));
    }
}
