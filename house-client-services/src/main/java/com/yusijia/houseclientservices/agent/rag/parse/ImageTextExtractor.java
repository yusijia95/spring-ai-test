package com.yusijia.houseclientservices.agent.rag.parse;

/**
 * 图片文字识别（OCR）能力。
 * <p>
 * 抽成接口的理由与 {@link DocumentParser} 一致：单测要能在<b>不联网、不烧额度</b>的前提下
 * 验证解析器的行为（前缀标题、空结果转警告、异常透传），而真实实现依赖外部视觉模型。
 * 换供应商（本地 PaddleOCR / 别的云）时只需换实现，{@link ImageOcrParser} 不用动。
 */
public interface ImageTextExtractor {

    /**
     * 是否具备调用条件（通常是 API Key 有没有配）。
     * <p>
     * 不可用时 {@link #extract} 抛 {@link DocumentParseException}，而不是静默返回空串——
     * 空串会被上层当成"图片里没有字"，用户会去反复换图片，而真正的原因是服务没配好。
     */
    boolean isAvailable();

    /**
     * 识别图片中的文字。
     *
     * @param imageBytes 图片字节（已按需压缩）
     * @param mimeType   图片 MIME（如 {@code image/png}），用于拼 data URL
     * @return 识别出的纯文本，可能为空（图片里确实没字）
     * @throws DocumentParseException 未启用、限流、响应异常
     */
    String extract(byte[] imageBytes, String mimeType);
}
