package com.yusijia.houseclientservices.agent.rag.parse;

import org.apache.pdfbox.io.MemoryUsageSetting;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.Set;

/**
 * PDF 文本层解析（PDFBox）。
 * <p>
 * <b>只适用于有文本层的 PDF</b>。扫描件、图片型 PDF、纯图财务报表抽出来是空的，
 * 这时不报错而是返回 {@code warning}，让上传者知道"文件本身没问题，是它没有可抽取的文字"。
 * OCR 是另一条链路（视觉模型），不在这里兜底——混在一起会让"为什么这个 PDF 解析很慢"无法解释。
 * <p>
 * 不做版面还原：表格会被拍平成一行行文字，多栏排版可能错序。这是文本层抽取的固有上限，
 * 需要精确版式的场景应该上传 Markdown/Word 而不是 PDF。
 */
@Component
public class PdfDocumentParser implements DocumentParser {

    private static final Set<String> EXTS = Set.of("pdf");

    /** 单次解析最多读这么多页：防止几百页的手册把上传请求拖成分钟级 */
    private static final int MAX_PAGES = 500;

    /** 文本上限，超过截断（2M 字符 ≈ 几百页，已远超合理知识库文档） */
    private static final int MAX_CHARS = 2_000_000;

    /** 解析时允许用的堆内存；超出的部分 PDFBox 会落到临时文件 */
    private static final long MAX_MEMORY_BYTES = 64L * 1024 * 1024;

    @Override
    public Set<String> extensions() {
        return EXTS;
    }

    @Override
    public ParsedDocument parse(byte[] bytes, String filename) {
        if (bytes == null || bytes.length == 0) {
            throw new DocumentParseException("文件内容为空");
        }
        String title = DocumentParser.titleOf(filename);
        try (PDDocument doc = PDDocument.load(new java.io.ByteArrayInputStream(bytes), "",
                MemoryUsageSetting.setupMixed(MAX_MEMORY_BYTES))) {
            int pages = doc.getNumberOfPages();
            if (pages <= 0) {
                return new ParsedDocument(title, "", "pdf", "PDF 没有任何页面，无法入库。");
            }

            PDFTextStripper stripper = new PDFTextStripper();
            // 按坐标排序能显著缓解多栏 PDF 的错序，但会让纯文本 PDF 的换行更碎，权衡后保留
            stripper.setSortByPosition(true);
            stripper.setEndPage(Math.min(pages, MAX_PAGES));

            String text = DocumentParser.normalize(stripper.getText(doc));
            if (text.length() > MAX_CHARS) {
                text = text.substring(0, MAX_CHARS);
            }

            String warning = null;
            if (DocumentParser.readableLength(text) < 20) {
                warning = "PDF 未提取到文本层，可能是扫描件或图片型 PDF。"
                        + "请上传可复制文字的版本，或提供 Markdown/Word 原文。";
            } else if (pages > MAX_PAGES) {
                warning = "PDF 共 " + pages + " 页，本次仅解析前 " + MAX_PAGES + " 页。";
            }
            return new ParsedDocument(title, text, "pdf", warning);
        } catch (IOException e) {
            String msg = e.getMessage() == null ? "" : e.getMessage();
            String lower = msg.toLowerCase(java.util.Locale.ROOT);
            if (lower.contains("password") || lower.contains("encrypt")) {
                throw new DocumentParseException("PDF 已加密，无法解析。请先解除密码保护后重新上传。", e);
            }
            throw new DocumentParseException("PDF 解析失败：" + msg, e);
        }
    }
}
