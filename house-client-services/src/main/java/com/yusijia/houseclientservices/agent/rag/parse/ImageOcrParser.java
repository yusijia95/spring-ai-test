package com.yusijia.houseclientservices.agent.rag.parse;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import javax.imageio.ImageIO;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Locale;
import java.util.Set;

/**
 * 图片解析：{@code png / jpg / jpeg / webp / bmp / gif} → OCR 文字 → Markdown。
 * <p>
 * 真实公司资料里大量是"通知截图""政策照片""扫描件导出图"，这类文件没有文本层，
 * PDF 解析器只会给出"未提取到文本层"的警告。本解析器把它们接进同一条入库 pipeline：
 * 识别文字 → 加 {@code # 图片文字} 标题（让引用能显示定位路径）→ 交给切片与向量化。
 * <p>
 * 大图先压缩再送识别：DashScope 的 base64 请求体有上限（约 10MB），而上传接口允许 20MB，
 * 手机直出照片很容易超限并得到一句看不懂的 400。压缩到长边 {@value #MAX_DIMENSION}px
 * 对文字识别几乎没有损失（视觉模型自己也会降采样到 ~100 万像素）。
 */
@Component
public class ImageOcrParser implements DocumentParser {

    private static final Logger log = LoggerFactory.getLogger(ImageOcrParser.class);

    private static final Set<String> EXTS = Set.of("png", "jpg", "jpeg", "webp", "bmp", "gif");

    /**
     * 超过这个体积就先压缩。4MB 的 PNG/JPEG 转 base64 约 5.3MB，
     * 留出请求体余量给提示词与 JSON 结构。
     */
    static final long MAX_INLINE_BYTES = 4L * 1024 * 1024;

    /** 压缩后的长边上限：1600px 足够保住小字号，又远低于视觉模型的像素上限 */
    static final int MAX_DIMENSION = 1600;

    /**
     * 标题固定为"图片文字"而不是文件名：引用展示已经是 {@code 《文件名》 | 路径:...}，
     * 路径再重复一遍文件名没有信息量；标成"图片文字"能提示读者这段是 OCR 出来的。
     */
    private static final String HEADING = "图片文字";

    /** 少于这个字数就当作"没识别到内容"：单个标点或印章字没有入库价值 */
    private static final int MIN_READABLE_CHARS = 2;

    private final ImageTextExtractor extractor;

    public ImageOcrParser(ImageTextExtractor extractor) {
        this.extractor = extractor;
    }

    @Override
    public Set<String> extensions() {
        return EXTS;
    }

    @Override
    public ParsedDocument parse(byte[] bytes, String filename) {
        if (bytes == null || bytes.length == 0) {
            throw new DocumentParseException("图片内容为空");
        }
        String ext = DocumentParser.extensionOf(filename);
        String format = ext.isEmpty() ? "png" : ext;
        String title = DocumentParser.titleOf(filename);

        // 不可用时直接报原因：返回空文本会被上层当成"图片里没字"，用户只会反复换图片
        if (!extractor.isAvailable()) {
            throw new DocumentParseException("图片文字识别未启用（缺少视觉模型 API Key）。"
                    + "请配置 ALI_BAILIAN_KEY 后重启服务，或先把图片转成 Markdown/Word 再上传。");
        }

        Prepared prepared = prepare(bytes, format);
        String raw = extractor.extract(prepared.bytes(), prepared.mimeType());
        String text = DocumentParser.normalize(raw == null ? "" : raw);

        if (DocumentParser.readableLength(text) < MIN_READABLE_CHARS) {
            return new ParsedDocument(title, "", format,
                    "图片中未识别到文字。请确认图片清晰、文字方向正常，或改传可复制文字的文档。");
        }

        // 前缀一级标题：chunkMarkdown 会把标题行吃掉并写进 heading_path，正文内容不受影响
        String markdown = "# " + HEADING + "\n\n" + text;
        log.info("图片解析完成: file={}, format={}, 原图={}KB, 送识别={}KB, 文字={}字",
                filename, format, bytes.length / 1024, prepared.bytes().length / 1024, text.length());
        return ParsedDocument.of(title, markdown, format);
    }

    /** 压缩结果：字节与对应的 MIME（压缩成 JPEG 后 MIME 会变，不能沿用原扩展名） */
    record Prepared(byte[] bytes, String mimeType) {
    }

    /**
     * 按体积决定是否压缩。
     * <p>
     * 压缩失败（典型是 webp：JDK 自带 ImageIO 不认）时给出可操作提示，
     * 而不是把 20MB 原图发给云端换一个 400。
     */
    static Prepared prepare(byte[] bytes, String format) {
        String originalMime = mimeOf(format);
        if (bytes.length <= MAX_INLINE_BYTES) {
            return new Prepared(bytes, originalMime);
        }
        BufferedImage image;
        try {
            image = ImageIO.read(new ByteArrayInputStream(bytes));
        } catch (IOException e) {
            image = null;
        }
        if (image == null) {
            throw new DocumentParseException("图片体积过大（" + mb(bytes.length)
                    + "MB），且当前环境无法压缩该格式（." + format + "）。请先转成 JPG/PNG 后重新上传。");
        }
        BufferedImage scaled = scaleDown(image);
        boolean keepPng = "png".equals(format) || "gif".equals(format);
        String targetFormat = keepPng ? "png" : "jpg";
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try {
            // JPEG 不支持透明通道，带 alpha 的图直接写会抛异常或变黑底
            BufferedImage toWrite = "jpg".equals(targetFormat) ? toRgb(scaled) : scaled;
            ImageIO.write(toWrite, targetFormat, out);
        } catch (IOException e) {
            throw new DocumentParseException("图片压缩失败，请先转成 JPG/PNG 后重新上传。", e);
        }
        return new Prepared(out.toByteArray(), "png".equals(targetFormat) ? "image/png" : "image/jpeg");
    }

    private static BufferedImage scaleDown(BufferedImage source) {
        int width = source.getWidth();
        int height = source.getHeight();
        int longEdge = Math.max(width, height);
        if (longEdge <= MAX_DIMENSION) {
            return source;
        }
        double ratio = (double) MAX_DIMENSION / longEdge;
        int targetWidth = Math.max(1, (int) Math.round(width * ratio));
        int targetHeight = Math.max(1, (int) Math.round(height * ratio));

        int type = source.getColorModel().hasAlpha() ? BufferedImage.TYPE_INT_ARGB : BufferedImage.TYPE_INT_RGB;
        BufferedImage target = new BufferedImage(targetWidth, targetHeight, type);
        Graphics2D g = target.createGraphics();
        try {
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
            g.drawImage(source, 0, 0, targetWidth, targetHeight, null);
        } finally {
            g.dispose();
        }
        return target;
    }

    private static BufferedImage toRgb(BufferedImage source) {
        if (source.getType() == BufferedImage.TYPE_INT_RGB) {
            return source;
        }
        BufferedImage rgb = new BufferedImage(source.getWidth(), source.getHeight(), BufferedImage.TYPE_INT_RGB);
        Graphics2D g = rgb.createGraphics();
        try {
            g.drawImage(source, 0, 0, java.awt.Color.WHITE, null);
        } finally {
            g.dispose();
        }
        return rgb;
    }

    /** 扩展名 → MIME。未知扩展名按 png 处理（能走到这里说明扩展名在 {@link #EXTS} 里）。 */
    static String mimeOf(String format) {
        String ext = format == null ? "" : format.toLowerCase(Locale.ROOT);
        return switch (ext) {
            case "jpg", "jpeg" -> "image/jpeg";
            case "webp" -> "image/webp";
            case "bmp" -> "image/bmp";
            case "gif" -> "image/gif";
            default -> "image/png";
        };
    }

    private static String mb(long bytes) {
        return String.format(Locale.ROOT, "%.1f", bytes / 1024.0 / 1024.0);
    }
}
