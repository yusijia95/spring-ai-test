package com.yusijia.houseclientservices.agent.rag.parse;

import java.util.Set;

/**
 * 单一格式的文档解析器。
 * <p>
 * 输出契约很关键：{@code text} 必须是<b>Markdown 风格</b>的（标题用 {@code # } 前缀），
 * 因为下游 {@code RagIngestionService.chunkMarkdown} 靠 {@code #} 识别标题层级，
 * 进而生成 {@code rag_chunk.heading_path}。如果解析器直接吐平文本，
 * 引用回填就只剩"文档标题"，用户无法定位到条款。
 */
public interface DocumentParser {

    /** 支持的扩展名，小写、不含点（如 {@code pdf} / {@code docx}） */
    Set<String> extensions();

    /**
     * 解析。
     *
     * @param bytes    文件内容
     * @param filename 原始文件名（用于取扩展名与默认标题）
     * @return 解析结果；文本可能为空（扫描件），由调用方决定怎么提示
     * @throws DocumentParseException 格式损坏、加密、不支持
     */
    ParsedDocument parse(byte[] bytes, String filename);

    // ==================== 各解析器共用的工具 ====================

    /**
     * 取小写扩展名；没有扩展名返回空串。
     */
    static String extensionOf(String filename) {
        if (filename == null) {
            return "";
        }
        int dot = filename.lastIndexOf('.');
        if (dot < 0 || dot == filename.length() - 1) {
            return "";
        }
        return filename.substring(dot + 1).toLowerCase(java.util.Locale.ROOT);
    }

    /**
     * 去掉扩展名作为默认标题。
     */
    static String titleOf(String filename) {
        if (filename == null || filename.isBlank()) {
            return "未命名文档";
        }
        String name = filename.replace('\\', '/');
        int slash = name.lastIndexOf('/');
        if (slash >= 0) {
            name = name.substring(slash + 1);
        }
        int dot = name.lastIndexOf('.');
        String title = dot > 0 ? name.substring(0, dot) : name;
        title = title.trim();
        return title.isEmpty() ? "未命名文档" : title;
    }

    /**
     * 文本归一化：去 NUL、统一换行、压缩连续空行、去首尾空白。
     * <p>
     * 不同解析器吐出来的空白千奇百怪（PDF 尤其爱插硬换行和全角空格），
     * 统一在这里处理，保证切片长度估算稳定。
     */
    static String normalize(String raw) {
        if (raw == null) {
            return "";
        }
        String text = raw.replace("\r\n", "\n").replace('\r', '\n').replace("\u0000", "");
        // 全角空格转半角，否则切片里会出现"看不见的字符占长度"
        text = text.replace('\u3000', ' ');
        // 连续 3 个以上空行压成 2 个（段落分隔保留，页面空白丢掉）
        text = text.replaceAll("\n{3,}", "\n\n");
        // 行尾空白
        text = text.replaceAll("[ \t]+\n", "\n");
        return text.trim();
    }

    /**
     * 估算可读字符数：去掉空白后剩下的字符，用于判断"是不是空文档"。
     */
    static int readableLength(String text) {
        if (text == null) {
            return 0;
        }
        int n = 0;
        for (int i = 0; i < text.length(); i++) {
            if (!Character.isWhitespace(text.charAt(i))) {
                n++;
            }
        }
        return n;
    }
}
