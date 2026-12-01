package com.yusijia.houseclientservices.agent.rag.parse;

import org.apache.poi.hslf.usermodel.HSLFShape;
import org.apache.poi.hslf.usermodel.HSLFSlide;
import org.apache.poi.hslf.usermodel.HSLFSlideShow;
import org.apache.poi.hslf.usermodel.HSLFTextShape;
import org.apache.poi.hwpf.HWPFDocument;
import org.apache.poi.hwpf.extractor.WordExtractor;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.xslf.usermodel.XMLSlideShow;
import org.apache.poi.xslf.usermodel.XSLFGroupShape;
import org.apache.poi.xslf.usermodel.XSLFShape;
import org.apache.poi.xslf.usermodel.XSLFSlide;
import org.apache.poi.xslf.usermodel.XSLFTextShape;
import org.apache.poi.xwpf.usermodel.IBodyElement;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.apache.poi.xwpf.usermodel.XWPFStyle;
import org.apache.poi.xwpf.usermodel.XWPFStyles;
import org.apache.poi.xwpf.usermodel.XWPFTable;
import org.apache.poi.xwpf.usermodel.XWPFTableCell;
import org.apache.poi.xwpf.usermodel.XWPFTableRow;
import org.springframework.stereotype.Component;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Office 文档解析：{@code docx/doc}（Word）、{@code xlsx/xls}（Excel）、{@code pptx/ppt}（PPT）。
 * <p>
 * 关键设计：<b>把 Word 的 Heading 样式还原成 Markdown 的 {@code #}</b>。
 * 不这么做的话，一份"第三章 / 3.1 增值税"的 Word 在切片时 heading_path 全是空的，
 * 答案只能引用到《文件名》，用户没法定位条款——引用可追溯这项验收就退化成了"文档级"。
 * <p>
 * 格式差异与妥协：
 * <ul>
 *   <li>{@code docx}：走 XWPF，能拿到段落样式名 → 标题层级完整</li>
 *   <li>{@code doc}：HWPF 抽纯文本，样式信息拿不到 → 全文平铺（老格式的已知代价）</li>
 *   <li>{@code xlsx/xls}：每个工作表一个 {@code ##}，行内单元格用 {@code |} 分隔</li>
 *   <li>{@code pptx/ppt}：每页一个 {@code ##}，只取文本框</li>
 * </ul>
 * 文档里的图片一律不处理（docx 内嵌图、PPT 图片页都抽不出文字）——OCR 是独立链路。
 */
@Component
public class OfficeDocumentParser implements DocumentParser {

    private static final Set<String> EXTS = Set.of("docx", "doc", "xlsx", "xls", "pptx", "ppt");

    private static final int MAX_CHARS = 2_000_000;

    /** 单个工作表最多取这么多行，防止几十万行的台账把内存和 embed 费用打爆 */
    private static final int MAX_SHEET_ROWS = 2000;

    /** Heading 1 / 标题 1 / 標題 1 */
    private static final Pattern HEADING_PATTERN =
            Pattern.compile("(?:heading|标题|標題)\\s*([1-9])");

    @Override
    public Set<String> extensions() {
        return EXTS;
    }

    @Override
    public ParsedDocument parse(byte[] bytes, String filename) {
        if (bytes == null || bytes.length == 0) {
            throw new DocumentParseException("文件内容为空");
        }
        String ext = DocumentParser.extensionOf(filename);
        String title = DocumentParser.titleOf(filename);
        try {
            String text = switch (ext) {
                case "docx" -> docx(bytes);
                case "doc" -> doc(bytes);
                case "xlsx" -> xlsx(bytes);
                case "xls" -> xls(bytes);
                case "pptx" -> pptx(bytes);
                case "ppt" -> ppt(bytes);
                default -> throw new DocumentParseException("不支持的文件类型：." + ext);
            };
            text = DocumentParser.normalize(text);
            if (text.length() > MAX_CHARS) {
                text = text.substring(0, MAX_CHARS);
            }
            String warning = null;
            if (DocumentParser.readableLength(text) < 20) {
                warning = "未提取到文字内容（可能是纯图片的文档）。请上传包含文字说明的版本。";
            } else if ("doc".equals(ext) || "ppt".equals(ext)) {
                warning = "老版 ." + ext + " 格式无法保留标题层级，引用只能定位到文档级。"
                        + "如需条款级引用，建议另存为 ." + ("doc".equals(ext) ? "docx" : "pptx") + " 后重新上传。";
            }
            return new ParsedDocument(title, text, ext, warning);
        } catch (DocumentParseException e) {
            throw e;
        } catch (Exception e) {
            throw new DocumentParseException(officeError(ext, e), e);
        }
    }

    // ==================== Word ====================

    private static String docx(byte[] bytes) throws IOException {
        try (XWPFDocument doc = new XWPFDocument(new ByteArrayInputStream(bytes))) {
            XWPFStyles styles = doc.getStyles();
            StringBuilder sb = new StringBuilder();
            for (IBodyElement element : doc.getBodyElements()) {
                if (element instanceof XWPFParagraph paragraph) {
                    appendParagraph(sb, paragraph, styles);
                } else if (element instanceof XWPFTable table) {
                    appendTable(sb, table);
                }
            }
            return sb.toString();
        }
    }

    private static void appendParagraph(StringBuilder sb, XWPFParagraph paragraph, XWPFStyles styles) {
        String text = paragraph.getText();
        if (text == null || text.isBlank()) {
            return;
        }
        int level = headingLevel(paragraph.getStyle(), styleNameOf(styles, paragraph.getStyle()));
        String trimmed = text.trim();
        if (level > 0) {
            sb.append("#".repeat(level)).append(' ').append(trimmed).append("\n\n");
        } else {
            sb.append(trimmed).append('\n');
        }
    }

    private static String styleNameOf(XWPFStyles styles, String styleId) {
        if (styles == null || styleId == null) {
            return null;
        }
        try {
            XWPFStyle style = styles.getStyle(styleId);
            return style == null ? null : style.getName();
        } catch (RuntimeException e) {
            // 样式表损坏不应该让整篇文档解析失败，退化为"不是标题"
            return null;
        }
    }

    /** Word 表格转 Markdown 表格：切片时能看出"哪一行对应哪一列"，比拍平成一行好读 */
    private static void appendTable(StringBuilder sb, XWPFTable table) {
        List<XWPFTableRow> rows = table.getRows();
        if (rows.isEmpty()) {
            return;
        }
        sb.append('\n');
        boolean headerWritten = false;
        for (XWPFTableRow row : rows) {
            List<String> cells = new ArrayList<>();
            for (XWPFTableCell cell : row.getTableCells()) {
                String cellText = cell.getText() == null ? "" : cell.getText().trim().replace('\n', ' ');
                cells.add(cellText.replace("|", "\\|"));
            }
            if (cells.stream().allMatch(String::isEmpty)) {
                continue;
            }
            sb.append("| ").append(String.join(" | ", cells)).append(" |\n");
            if (!headerWritten) {
                sb.append('|');
                for (int i = 0; i < cells.size(); i++) {
                    sb.append(" --- |");
                }
                sb.append('\n');
                headerWritten = true;
            }
        }
        sb.append('\n');
    }

    private static String doc(byte[] bytes) throws IOException {
        try (HWPFDocument doc = new HWPFDocument(new ByteArrayInputStream(bytes));
             WordExtractor extractor = new WordExtractor(doc)) {
            return extractor.getText();
        }
    }

    // ==================== Excel ====================

    private static String xlsx(byte[] bytes) throws IOException {
        try (Workbook workbook = new org.apache.poi.xssf.usermodel.XSSFWorkbook(
                new ByteArrayInputStream(bytes))) {
            return sheets(workbook);
        }
    }

    private static String xls(byte[] bytes) throws IOException {
        try (Workbook workbook = new org.apache.poi.hssf.usermodel.HSSFWorkbook(
                new ByteArrayInputStream(bytes))) {
            return sheets(workbook);
        }
    }

    /**
     * 表格转"每行一条、单元格用 | 分隔"的纯文本。
     * <p>
     * 不转 Markdown 表格语法：Excel 常有大段空白单元格，强行补分隔行会让切片里全是
     * {@code | | | |}，既占 embedding 预算又没有信息量。
     */
    private static String sheets(Workbook workbook) {
        StringBuilder sb = new StringBuilder();
        DataFormatter formatter = new DataFormatter();
        for (int i = 0; i < workbook.getNumberOfSheets(); i++) {
            if (workbook.isSheetHidden(i)) {
                continue;
            }
            Sheet sheet = workbook.getSheetAt(i);
            sb.append("## ").append(sheet.getSheetName()).append("\n\n");
            int count = 0;
            for (Row row : sheet) {
                if (count++ >= MAX_SHEET_ROWS) {
                    sb.append("（表格过长，仅保留前 ").append(MAX_SHEET_ROWS).append(" 行）\n");
                    break;
                }
                List<String> cells = new ArrayList<>();
                for (Cell cell : row) {
                    cells.add(formatter.formatCellValue(cell).trim());
                }
                String line = String.join(" | ", cells).trim();
                // 整行都是空单元格时不输出，避免产生大量只含分隔符的噪声切片
                if (!line.isBlank() && !line.replace("|", "").isBlank()) {
                    sb.append(line).append('\n');
                }
            }
            sb.append('\n');
        }
        return sb.toString();
    }

    // ==================== PowerPoint ====================

    private static String pptx(byte[] bytes) throws IOException {
        try (XMLSlideShow show = new XMLSlideShow(new ByteArrayInputStream(bytes))) {
            StringBuilder sb = new StringBuilder();
            int page = 1;
            for (XSLFSlide slide : show.getSlides()) {
                sb.append("## 第").append(page++).append("页\n\n");
                for (XSLFShape shape : slide.getShapes()) {
                    appendPptxShape(sb, shape);
                }
                sb.append('\n');
            }
            return sb.toString();
        }
    }

    private static void appendPptxShape(StringBuilder sb, XSLFShape shape) {
        if (shape instanceof XSLFTextShape textShape) {
            String text = textShape.getText();
            if (text != null && !text.isBlank()) {
                sb.append(text.trim()).append('\n');
            }
        } else if (shape instanceof XSLFGroupShape group) {
            // 组合形状里的文字默认拿不到，必须递归
            for (XSLFShape child : group.getShapes()) {
                appendPptxShape(sb, child);
            }
        }
    }

    private static String ppt(byte[] bytes) throws IOException {
        try (HSLFSlideShow show = new HSLFSlideShow(new ByteArrayInputStream(bytes))) {
            StringBuilder sb = new StringBuilder();
            int page = 1;
            for (HSLFSlide slide : show.getSlides()) {
                sb.append("## 第").append(page++).append("页\n\n");
                for (HSLFShape shape : slide.getShapes()) {
                    if (shape instanceof HSLFTextShape textShape) {
                        String text = textShape.getText();
                        if (text != null && !text.isBlank()) {
                            sb.append(text.trim()).append('\n');
                        }
                    }
                }
                sb.append('\n');
            }
            return sb.toString();
        }
    }

    // ==================== 标题识别（纯函数，可单测） ====================

    /**
     * 从样式 id 与样式名推断标题级别，返回 1~3；不是标题返回 0。
     * <p>
     * 三个来源都要看，因为同一份"标题 1"在不同软件里长得不一样：
     * <ul>
     *   <li>英文 Word：styleId={@code Heading1}，name={@code heading 1}</li>
     *   <li>中文 Word：styleId={@code Heading1}，name={@code 标题 1}</li>
     *   <li>WPS：styleId 直接就是 {@code 1}，name={@code 标题 1}</li>
     * </ul>
     * 超过 3 级的标题压到 3 级——{@code chunkMarkdown} 只认 1~3 个 {@code #}，
     * 4 个及以上的会被当成正文，反而把 "####" 留在切片里。
     */
    static int headingLevel(String styleId, String styleName) {
        for (String candidate : new String[]{styleId, styleName}) {
            if (candidate == null || candidate.isBlank()) {
                continue;
            }
            String normalized = candidate.toLowerCase(Locale.ROOT).trim();
            Matcher matcher = HEADING_PATTERN.matcher(normalized);
            if (matcher.find()) {
                return Math.min(Integer.parseInt(matcher.group(1)), 3);
            }
            if (normalized.matches("[1-9]")) {
                return Math.min(Integer.parseInt(normalized), 3);
            }
        }
        return 0;
    }

    /**
     * 把底层异常翻译成能直接给上传者看的文案。
     * 最常见的三种：加密、后缀名与真实格式不符（.doc 改了后缀当 .docx）、真损坏。
     */
    private static String officeError(String ext, Exception e) {
        String message = e.getMessage() == null ? "" : e.getMessage();
        String lower = message.toLowerCase(Locale.ROOT);
        String simpleName = e.getClass().getSimpleName();
        if (lower.contains("encrypt") || lower.contains("password")) {
            return "." + ext + " 文件已加密（设置了打开密码），请解除保护后重新上传。";
        }
        if (simpleName.contains("NotOfficeXml") || simpleName.contains("InvalidFormat")
                || lower.contains("not a zip") || lower.contains("ooxml")) {
            return "文件格式与扩展名不符（可能已损坏，或实际是 .doc/.xls 改了后缀）。"
                    + "请用 Office 另存为 ." + ext + " 后重试。";
        }
        return "." + ext + " 解析失败：" + (message.isBlank() ? simpleName : message);
    }
}
