package com.yusijia.houseclientservices.agent.rag.parse;

import org.springframework.stereotype.Component;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 纯文本类解析：{@code md} / {@code txt} / {@code html} / {@code htm}。
 * <p>
 * Markdown 原样透传（它本身就是下游要的格式）；HTML 做轻量转换，把 {@code <h1>}
 * 变成 {@code #}，好让标题层级传到 chunk 的 heading_path。
 * <p>
 * 不引 Jsoup：这里只需要"抽文字 + 保留标题层级"，不需要 CSS 选择器或 DOM 遍历，
 * 多一个依赖只为几十行正则不划算（Tika 的方案已经因为离线缺包被排除）。
 */
@Component
public class PlainTextParser implements DocumentParser {

    private static final Set<String> EXTS = Set.of("md", "markdown", "txt", "text", "html", "htm");

    /** 标题提取要在去标签之前做，否则层级信息一起被冲掉 */
    private static final Pattern H_OPEN = Pattern.compile("(?is)<h([1-3])[^>]*>(.*?)</h\\1>");
    private static final Pattern SCRIPT_STYLE = Pattern.compile("(?is)<(script|style)[^>]*>.*?</\\1>");
    private static final Pattern BR = Pattern.compile("(?i)<br\\s*/?>");
    private static final Pattern BLOCK_END = Pattern.compile("(?i)</(p|div|li|tr|h[4-6]|blockquote)>");
    private static final Pattern LI_OPEN = Pattern.compile("(?i)<li[^>]*>");
    private static final Pattern ANY_TAG = Pattern.compile("(?s)<[^>]+>");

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
        String raw = decode(bytes);
        String text = ("html".equals(ext) || "htm".equals(ext)) ? htmlToMarkdown(raw) : raw;
        text = DocumentParser.normalize(text);
        String format = ext.isEmpty() ? "txt" : ext;
        return ParsedDocument.of(DocumentParser.titleOf(filename), text, format);
    }

    /**
     * 解码：优先 UTF-8，出现替换字符（U+FFFD）说明不是 UTF-8，回退 GBK。
     * <p>
     * 中文 txt 在 Windows 上大量是 GBK/GB18030，直接按 UTF-8 读会整篇变成问号，
     * 而且"看起来解析成功"，比报错更难发现。GB18030 是 GBK 的超集，用它兜底更稳。
     */
    static String decode(byte[] bytes) {
        String utf8 = new String(bytes, StandardCharsets.UTF_8);
        if (utf8.indexOf('\uFFFD') < 0) {
            return utf8;
        }
        try {
            return new String(bytes, Charset.forName("GB18030"));
        } catch (RuntimeException e) {
            return utf8;
        }
    }

    /**
     * HTML → Markdown 风格纯文本。只保证三件事：标题层级、段落换行、实体解码。
     */
    static String htmlToMarkdown(String html) {
        if (html == null || html.isBlank()) {
            return "";
        }
        String s = SCRIPT_STYLE.matcher(html).replaceAll(" ");

        // h1~h3 → # ~ ###（在去标签之前，保住层级）
        Matcher m = H_OPEN.matcher(s);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            int level = Integer.parseInt(m.group(1));
            // 行内标签（<em>/<strong>）必须替换成空串，替换成空格会把"免征增值税"切成"免征 增值税"
            String title = ANY_TAG.matcher(m.group(2)).replaceAll("").trim();
            String replacement = "\n" + "#".repeat(level) + " " + title + "\n";
            m.appendReplacement(sb, Matcher.quoteReplacement(replacement));
        }
        m.appendTail(sb);
        s = sb.toString();

        s = BR.matcher(s).replaceAll("\n");
        // 块级结束标签换成换行，保证段落/列表项/表格行各自独立成行
        s = BLOCK_END.matcher(s).replaceAll("\n");
        s = LI_OPEN.matcher(s).replaceAll("- ");
        // 此时剩下的都是行内标签（<strong>/<span>/<a>…），替换成空串而不是空格：
        // 空格会在"满2年免征<strong>增值税</strong>"这类文本里插出假分词
        s = ANY_TAG.matcher(s).replaceAll("");
        return unescapeEntities(s);
    }

    /**
     * 只处理最常见的几个实体。{@code &amp;} 必须最后替换，
     * 否则 {@code &amp;lt;} 会被错误地二次解码成 {@code <}。
     */
    static String unescapeEntities(String s) {
        return s.replace("&nbsp;", " ")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&quot;", "\"")
                .replace("&#39;", "'")
                .replace("&apos;", "'")
                .replace("&amp;", "&");
    }
}
