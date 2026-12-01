package com.yusijia.houseclientservices.agent.rag.parse;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * 按扩展名把上传文件分派给对应的解析器。
 * <p>
 * 为什么用 {@code List<DocumentParser>} 注入而不是 switch：新增格式（比如图片 OCR）
 * 只需要加一个 {@code @Component}，Router 一行都不用改。格式支持清单也从注册表自动汇总，
 * 前端可以直接拿 {@link #supportedExtensions()} 渲染 accept 属性，不会出现
 * "后端支持了但前端不让选" 的不一致。
 */
@Component
public class DocumentParserRouter {

    private static final Logger log = LoggerFactory.getLogger(DocumentParserRouter.class);

    private final Map<String, DocumentParser> byExtension = new LinkedHashMap<>();
    private final List<String> supportedExtensionList;

    public DocumentParserRouter(List<DocumentParser> parsers) {
        for (DocumentParser parser : parsers) {
            for (String extension : parser.extensions()) {
                DocumentParser previous = byExtension.putIfAbsent(extension, parser);
                if (previous != null) {
                    // 重复注册是配置错误，不该静默：以先注册的为准，但日志要留痕
                    log.warn("扩展名 .{} 被多个解析器注册：{} 与 {}，使用前者",
                            extension, previous.getClass().getSimpleName(),
                            parser.getClass().getSimpleName());
                }
            }
        }
        this.supportedExtensionList = List.copyOf(new TreeSet<>(byExtension.keySet()));
        log.info("知识库文档解析器就绪，支持格式: {}", String.join(", ", supportedExtensionList));
    }

    /** 支持的扩展名，已排序（用于接口返回与前端 accept） */
    public List<String> supportedExtensions() {
        return supportedExtensionList;
    }

    public boolean supports(String filename) {
        return byExtension.containsKey(DocumentParser.extensionOf(filename));
    }

    /**
     * 解析上传文件。
     *
     * @throws DocumentParseException 格式不支持、文件损坏、加密
     */
    public ParsedDocument parse(byte[] bytes, String filename) {
        String extension = DocumentParser.extensionOf(filename);
        DocumentParser parser = byExtension.get(extension);
        if (parser == null) {
            String current = extension.isEmpty() ? "（无扩展名）" : "." + extension;
            throw new DocumentParseException("不支持的文件类型：" + current
                    + "。当前支持：" + String.join(", ", supportedExtensionList));
        }
        return parser.parse(bytes, filename);
    }

    /** 仅供测试与诊断：某个扩展名由哪个解析器处理 */
    Set<String> registeredExtensions() {
        return byExtension.keySet();
    }
}
