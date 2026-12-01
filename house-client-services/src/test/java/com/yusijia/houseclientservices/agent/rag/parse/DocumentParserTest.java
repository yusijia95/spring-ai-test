package com.yusijia.houseclientservices.agent.rag.parse;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xslf.usermodel.XMLSlideShow;
import org.apache.poi.xslf.usermodel.XSLFSlide;
import org.apache.poi.xslf.usermodel.XSLFTextBox;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.apache.poi.xwpf.usermodel.XWPFTable;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.Charset;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 文档解析层测试。
 * <p>
 * 不依赖外部样本文件：Word/Excel/PPT/PDF 都用对应库<b>现场生成</b>再解析，
 * 这样测试跟着代码走，不会因为 fixtures 目录被清理而失效。
 * <p>
 * 重点覆盖两件容易出错的事：
 * <ol>
 *   <li>标题层级是否真的变成了 {@code #}（决定 chunk 的 heading_path 有没有值）</li>
 *   <li>编码/异常路径是否给出可读文案（GBK txt、扫描件 PDF、加密或改后缀的 Office 文件）</li>
 * </ol>
 */
class DocumentParserTest {

    // ==================== 通用工具 ====================

    @Test
    void 扩展名一律小写且不含点() {
        assertEquals("pdf", DocumentParser.extensionOf("a/b/税费指引.PDF"));
        assertEquals("docx", DocumentParser.extensionOf("C:\\docs\\合同.docx"));
        assertEquals("", DocumentParser.extensionOf("README"));
        assertEquals("", DocumentParser.extensionOf("trailing."));
        assertEquals("", DocumentParser.extensionOf(null));
    }

    @Test
    void 标题取文件名去扩展名_不含目录() {
        assertEquals("合同", DocumentParser.titleOf("C:\\a\\b\\合同.docx"));
        assertEquals("合同", DocumentParser.titleOf("合同.docx"));
        assertEquals("README", DocumentParser.titleOf("README"));
        assertEquals("未命名文档", DocumentParser.titleOf("   "));
        assertEquals("未命名文档", DocumentParser.titleOf(null));
    }

    @Test
    void normalize统一换行并压缩连续空行() {
        String raw = "第一段\r\n\r\n\r\n\r\n第二段\u0000　 尾部  \r\n";
        String text = DocumentParser.normalize(raw);
        assertEquals("第一段\n\n第二段  尾部", text);
    }

    @Test
    void 可读长度忽略空白() {
        // " 增 值 税 " 只有 3 个非空白字符
        assertEquals(3, DocumentParser.readableLength(" 增 值 税 "));
        assertEquals(0, DocumentParser.readableLength("   \n\t "));
        assertEquals(0, DocumentParser.readableLength(null));
    }

    // ==================== 标题识别 ====================

    @Test
    void 识别英文Word标题样式() {
        assertEquals(1, OfficeDocumentParser.headingLevel("Heading1", null));
        assertEquals(2, OfficeDocumentParser.headingLevel("Heading2", "heading 2"));
    }

    @Test
    void 识别中文标题样式() {
        assertEquals(1, OfficeDocumentParser.headingLevel(null, "标题 1"));
        assertEquals(3, OfficeDocumentParser.headingLevel(null, "標題 3"));
    }

    @Test
    void 识别WPS把styleId写成数字的情况() {
        assertEquals(2, OfficeDocumentParser.headingLevel("2", null));
    }

    @Test
    void 超过三级压到三级() {
        // chunkMarkdown 只认 1~3 个 #，4 个会被当正文
        assertEquals(3, OfficeDocumentParser.headingLevel("Heading4", null));
        assertEquals(3, OfficeDocumentParser.headingLevel(null, "标题 7"));
    }

    @Test
    void 普通正文样式不算标题() {
        assertEquals(0, OfficeDocumentParser.headingLevel("Normal", "正文"));
        assertEquals(0, OfficeDocumentParser.headingLevel(null, null));
        assertEquals(0, OfficeDocumentParser.headingLevel("", "  "));
    }

    // ==================== 纯文本 ====================

    @Test
    void markdown原样透传并保留层级() {
        String md = "# 税费指引\n\n## 增值税\n满2年免征。\n";
        ParsedDocument parsed = new PlainTextParser().parse(md.getBytes(Charset.forName("UTF-8")), "指引.md");
        assertEquals("md", parsed.format());
        assertTrue(parsed.text().startsWith("# 税费指引"));
        assertTrue(parsed.text().contains("## 增值税"));
        assertFalse(parsed.hasWarning());
    }

    @Test
    void GBK编码的txt不会变成乱码() {
        // Windows 上的中文 txt 大量是 GBK；按 UTF-8 硬读会整篇 U+FFFD
        byte[] gbk = "南京二手房增值税怎么算".getBytes(Charset.forName("GB18030"));
        ParsedDocument parsed = new PlainTextParser().parse(gbk, "说明.txt");
        assertEquals("南京二手房增值税怎么算", parsed.text());
    }

    @Test
    void html的标题转成markdown井号() {
        String html = "<html><body><h1>税费指引</h1>"
                + "<h2>增值税</h2>"
                + "<p>满2年免征<strong>增值税</strong>。</p>"
                + "</body></html>";
        ParsedDocument parsed = new PlainTextParser().parse(
                html.getBytes(Charset.forName("UTF-8")), "政策.html");
        assertTrue(parsed.text().contains("# 税费指引"), parsed.text());
        assertTrue(parsed.text().contains("## 增值税"), parsed.text());
        assertTrue(parsed.text().contains("满2年免征增值税"), parsed.text());
    }

    @Test
    void html实体正确解码() {
        String html = "<p>a &lt; b &amp;&amp; c &gt; d&nbsp;e</p>";
        assertEquals("a < b && c > d e", PlainTextParser.htmlToMarkdown(html).trim());
    }

    @Test
    void 空文件报错而不是返回空结果() {
        assertThrows(DocumentParseException.class,
                () -> new PlainTextParser().parse(new byte[0], "a.md"));
    }

    // ==================== Office ====================

    @Test
    void docx保留标题层级与表格() throws IOException {
        ParsedDocument parsed = new OfficeDocumentParser().parse(buildDocx(), "税费指引.docx");

        assertEquals("docx", parsed.format());
        assertEquals("税费指引", parsed.title());
        assertTrue(parsed.text().contains("# 南京二手住宅税费指引"), parsed.text());
        assertTrue(parsed.text().contains("满2年免征增值税"), parsed.text());
        // 表格转成 Markdown 表格，切片时能看出列含义
        assertTrue(parsed.text().contains("| 税种 | 税率 |"), parsed.text());
        assertTrue(parsed.text().contains("| 增值税 | 5% |"), parsed.text());
        assertFalse(parsed.hasWarning());
    }

    @Test
    void xlsx按工作表分节() throws IOException {
        ParsedDocument parsed = new OfficeDocumentParser().parse(buildXlsx(), "税率表.xlsx");

        assertTrue(parsed.text().contains("## 税费表"), parsed.text());
        assertTrue(parsed.text().contains("税种 | 税率"), parsed.text());
        assertTrue(parsed.text().contains("增值税 | 5%"), parsed.text());
    }

    @Test
    void pptx按页分节并抽取文本框() throws IOException {
        ParsedDocument parsed = new OfficeDocumentParser().parse(buildPptx(), "认购说明.pptx");

        assertTrue(parsed.text().contains("## 第1页"), parsed.text());
        assertTrue(parsed.text().contains("认购金 5000 元"), parsed.text());
    }

    @Test
    void 后缀与真实格式不符时给出可操作文案() {
        // 用 zip 冒充 docx：真实场景是 .doc 改了后缀
        byte[] notDocx = "PK\u0003\u0004broken".getBytes(Charset.forName("UTF-8"));
        DocumentParseException e = assertThrows(DocumentParseException.class,
                () -> new OfficeDocumentParser().parse(notDocx, "假文档.docx"));
        assertTrue(e.userMessage().contains(".docx"), e.userMessage());
    }

    @Test
    void 空Office文件报错() {
        assertThrows(DocumentParseException.class,
                () -> new OfficeDocumentParser().parse(new byte[0], "a.docx"));
    }

    // ==================== PDF ====================

    @Test
    void 有文本层的PDF能抽出文字() throws IOException {
        ParsedDocument parsed = new PdfDocumentParser().parse(buildPdf("VAT exemption after 2 years."), "policy.pdf");

        assertEquals("pdf", parsed.format());
        assertTrue(parsed.text().contains("VAT exemption after 2 years"), parsed.text());
        assertFalse(parsed.hasWarning());
    }

    @Test
    void 没有文本层的PDF给出扫描件警告而不是报错() throws IOException {
        // 只有空白页：解析"成功"但抽不到字，这才是扫描件的真实形态
        ParsedDocument parsed = new PdfDocumentParser().parse(buildEmptyPdf(), "scan.pdf");

        assertTrue(parsed.isBlank());
        assertTrue(parsed.hasWarning());
        assertTrue(parsed.warning().contains("扫描件"), parsed.warning());
    }

    @Test
    void 损坏的PDF报错() {
        byte[] broken = "%PDF-1.4 garbage".getBytes(Charset.forName("UTF-8"));
        assertThrows(DocumentParseException.class,
                () -> new PdfDocumentParser().parse(broken, "broken.pdf"));
    }

    // ==================== 路由 ====================

    @Test
    void 路由按扩展名分派到正确解析器() throws IOException {
        DocumentParserRouter router = router();

        assertEquals("md", router.parse("# 标题".getBytes(Charset.forName("UTF-8")), "a.md").format());
        assertEquals("docx", router.parse(buildDocx(), "a.docx").format());
        assertEquals("xlsx", router.parse(buildXlsx(), "a.xlsx").format());
        assertEquals("pdf", router.parse(buildPdf("hello"), "a.pdf").format());
    }

    @Test
    void 不支持的类型列出当前支持清单() {
        DocumentParserRouter router = router();
        DocumentParseException e = assertThrows(DocumentParseException.class,
                () -> router.parse(new byte[]{1, 2, 3}, "a.zip"));
        assertTrue(e.userMessage().contains(".zip"), e.userMessage());
        assertTrue(e.userMessage().contains("docx"), e.userMessage());
    }

    @Test
    void 支持清单汇总所有解析器且已排序() {
        DocumentParserRouter router = router();
        List<String> exts = router.supportedExtensions();

        assertTrue(exts.containsAll(List.of("pdf", "docx", "doc", "xlsx", "xls", "pptx", "ppt", "md", "txt", "html")));
        // TreeSet 排序：确保前端 accept 属性稳定
        assertEquals(exts.stream().sorted().toList(), exts);
        assertTrue(router.supports("A.PDF"));
        assertFalse(router.supports("a.zip"));
    }

    // ==================== 构造测试文件 ====================

    private static DocumentParserRouter router() {
        // 显式按顺序传入：Router 依赖的是"有哪些解析器"，不依赖 Spring 容器
        return new DocumentParserRouter(List.of(
                new PlainTextParser(), new PdfDocumentParser(), new OfficeDocumentParser()));
    }

    private static byte[] buildDocx() throws IOException {
        try (XWPFDocument doc = new XWPFDocument();
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            XWPFParagraph heading = doc.createParagraph();
            heading.setStyle("Heading1");
            heading.createRun().setText("南京二手住宅税费指引");

            XWPFParagraph body = doc.createParagraph();
            body.createRun().setText("满2年免征增值税。");

            XWPFTable table = doc.createTable(2, 2);
            table.getRow(0).getCell(0).setText("税种");
            table.getRow(0).getCell(1).setText("税率");
            table.getRow(1).getCell(0).setText("增值税");
            table.getRow(1).getCell(1).setText("5%");

            doc.write(out);
            return out.toByteArray();
        }
    }

    private static byte[] buildXlsx() throws IOException {
        try (XSSFWorkbook workbook = new XSSFWorkbook();
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet sheet = workbook.createSheet("税费表");
            Row header = sheet.createRow(0);
            header.createCell(0).setCellValue("税种");
            header.createCell(1).setCellValue("税率");
            Row data = sheet.createRow(1);
            data.createCell(0).setCellValue("增值税");
            data.createCell(1).setCellValue("5%");
            workbook.write(out);
            return out.toByteArray();
        }
    }

    private static byte[] buildPptx() throws IOException {
        try (XMLSlideShow show = new XMLSlideShow();
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            XSLFSlide slide = show.createSlide();
            XSLFTextBox box = slide.createTextBox();
            box.setText("认购金 5000 元，7 日内可退");
            show.write(out);
            return out.toByteArray();
        }
    }

    private static byte[] buildPdf(String content) throws IOException {
        try (PDDocument doc = new PDDocument();
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            PDPage page = new PDPage();
            doc.addPage(page);
            try (PDPageContentStream stream = new PDPageContentStream(doc, page)) {
                stream.beginText();
                stream.setFont(PDType1Font.HELVETICA, 12);
                stream.newLineAtOffset(50, 700);
                stream.showText(content);
                stream.endText();
            }
            doc.save(out);
            return out.toByteArray();
        }
    }

    private static byte[] buildEmptyPdf() throws IOException {
        try (PDDocument doc = new PDDocument();
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            doc.addPage(new PDPage());
            doc.save(out);
            return out.toByteArray();
        }
    }

    @Test
    void 解析结果不为null() throws IOException {
        assertNotNull(new OfficeDocumentParser().parse(buildDocx(), "a.docx"));
    }
}
