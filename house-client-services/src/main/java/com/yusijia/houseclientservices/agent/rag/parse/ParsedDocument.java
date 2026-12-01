package com.yusijia.houseclientservices.agent.rag.parse;

/**
 * 解析结果：一篇上传文档抽出来的纯文本 + 元信息。
 * <p>
 * 只承载"谁来用"需要的字段，不掺解析器的中间状态：
 * <ul>
 *   <li>{@code text}：已经归一化的 Markdown 风格文本（解析器负责把标题变成 {@code #}，
 *       这样 {@code RagIngestionService.chunkMarkdown} 才能切出 heading_path）</li>
 *   <li>{@code warning}：解析成功但质量有疑点时的提示（典型：扫描版 PDF 抽不出文字），
 *       给前端展示，不影响入库</li>
 * </ul>
 * 解析失败一律抛 {@link DocumentParseException}，不返回半截对象——
 * 否则调用方要判断"text 为空是没文字还是解析挂了"，很容易写错。
 */
public record ParsedDocument(String title, String text, String format, String warning) {

    /** 首尾空白与 NUL 已经在解析器里清掉；这里只做"能否入库"的判定 */
    public boolean isBlank() {
        return text == null || text.isBlank();
    }

    public boolean hasWarning() {
        return warning != null && !warning.isBlank();
    }

    /** 无警告的常规结果 */
    public static ParsedDocument of(String title, String text, String format) {
        return new ParsedDocument(title, text, format, null);
    }
}
