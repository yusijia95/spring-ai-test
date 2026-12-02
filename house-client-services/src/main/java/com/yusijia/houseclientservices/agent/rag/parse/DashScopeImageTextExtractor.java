package com.yusijia.houseclientservices.agent.rag.parse;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;

import java.util.Base64;

/**
 * 用 DashScope 视觉模型（默认 {@code qwen-vl-ocr}）识别图片文字。
 * <p>
 * 为什么不引本地 OCR（Tesseract/PaddleOCR）：需要额外装二进制 + 语言包，Windows 部署时
 * 每台机器都要装一遍，而且中文竖排/表格识别质量不如云端模型。项目已经在用 DashScope
 * 做对话与 embedding，复用同一个 Key 不增加运维面。
 * <p>
 * 请求形态（多模态 generation 接口）：
 * <pre>
 * POST /api/v1/services/aigc/multimodal-generation/generation
 * { "model": "qwen-vl-ocr",
 *   "input": { "messages": [ { "role": "user",
 *     "content": [ {"image": "data:image/png;base64,..."}, {"text": "提取图片中的全部文字"} ] } ] } }
 * </pre>
 * 响应文字在 {@code output.choices[0].message.content[0].text}；
 * {@code qwen-vl-ocr} 还会额外给一份 {@code ocr_result.processed_text}，作为兜底字段读取。
 */
public class DashScopeImageTextExtractor implements ImageTextExtractor {

    private static final Logger log = LoggerFactory.getLogger(DashScopeImageTextExtractor.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /**
     * 提示词刻意要求"保持原有段落与顺序、不要解释"：
     * 视觉模型默认会加"图片内容如下："之类的开场白，这些字会被当成正文入库并污染检索。
     */
    private static final String DEFAULT_PROMPT =
            "提取图片中的全部文字，保持原有段落与顺序，不要添加解释或总结。只输出识别到的文字。";

    private final RestClient client;
    private final String apiKey;
    private final String url;
    private final String model;
    private final String prompt;

    public DashScopeImageTextExtractor(String apiKey, String url, String model, int timeoutSeconds) {
        this(apiKey, url, model, DEFAULT_PROMPT, timeoutSeconds);
    }

    public DashScopeImageTextExtractor(String apiKey, String url, String model, String prompt, int timeoutSeconds) {
        this.apiKey = apiKey == null ? "" : apiKey.trim();
        this.url = url;
        this.model = model;
        this.prompt = prompt == null || prompt.isBlank() ? DEFAULT_PROMPT : prompt;

        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(10_000);
        // OCR 是同步接口：大图/多字耗时可达数十秒，读超时给足；但必须有上限，否则上传任务会一直挂着
        factory.setReadTimeout(Math.max(timeoutSeconds, 10) * 1000);
        this.client = RestClient.builder().requestFactory(factory).build();
    }

    @Override
    public boolean isAvailable() {
        return !apiKey.isEmpty();
    }

    @Override
    public String extract(byte[] imageBytes, String mimeType) {
        if (!isAvailable()) {
            throw new DocumentParseException("图片文字识别未启用（缺少 DashScope API Key，环境变量 ALI_BAILIAN_KEY）。"
                    + "请配置后重启服务，或先把图片转成 Markdown/Word 再上传。");
        }
        if (imageBytes == null || imageBytes.length == 0) {
            throw new DocumentParseException("图片内容为空");
        }
        String payload = buildPayload(imageBytes, mimeType == null ? "image/png" : mimeType);
        long startedAt = System.currentTimeMillis();
        String responseBody;
        try {
            responseBody = client.post()
                    .uri(url)
                    .header("Authorization", "Bearer " + apiKey)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(payload)
                    .retrieve()
                    .body(String.class);
        } catch (HttpStatusCodeException e) {
            throw new DocumentParseException(describeHttpError(e), e);
        } catch (ResourceAccessException e) {
            throw new DocumentParseException("图片文字识别服务连接失败（超时或网络不通），请稍后重试。", e);
        }

        String text = parseText(responseBody);
        log.info("图片 OCR 完成: 模型={}, 图片={}KB, 耗时={}ms, 文字={}字",
                model, imageBytes.length / 1024, System.currentTimeMillis() - startedAt, text.length());
        return text;
    }

    /** 拼请求体。抽成包级可见方法是为了单测：验证 data URL 前缀与 model 字段，不联网。 */
    String buildPayload(byte[] imageBytes, String mimeType) {
        ObjectNode root = MAPPER.createObjectNode();
        root.put("model", model);
        ObjectNode input = root.putObject("input");
        ArrayNode messages = input.putArray("messages");
        ObjectNode message = messages.addObject();
        message.put("role", "user");
        ArrayNode content = message.putArray("content");
        content.addObject().put("image",
                "data:" + mimeType + ";base64," + Base64.getEncoder().encodeToString(imageBytes));
        content.addObject().put("text", prompt);
        return root.toString();
    }

    /**
     * 从响应里取文字。
     * <p>
     * 兼容两种字段：{@code content[0].text}（通用多模态）与 {@code content[0].ocr_result.processed_text}
     * （qwen-vl-ocr 专用）。都取不到就抛异常——返回空串会被上层误判成"图片没有文字"。
     */
    static String parseText(String responseBody) {
        if (responseBody == null || responseBody.isBlank()) {
            throw new DocumentParseException("图片文字识别返回空响应");
        }
        JsonNode root;
        try {
            root = MAPPER.readTree(responseBody);
        } catch (Exception e) {
            throw new DocumentParseException("图片文字识别返回内容无法解析", e);
        }
        JsonNode choices = root.path("output").path("choices");
        if (!choices.isArray() || choices.isEmpty()) {
            String code = root.path("code").asText("");
            String message = root.path("message").asText("");
            throw new DocumentParseException("图片文字识别失败"
                    + (code.isEmpty() ? "" : "（" + code + "）")
                    + (message.isEmpty() ? "" : "：" + message));
        }
        JsonNode content = choices.get(0).path("message").path("content");
        if (content.isArray()) {
            for (JsonNode part : content) {
                String text = part.path("text").asText("");
                if (!text.isBlank()) {
                    return text;
                }
                String ocrText = part.path("ocr_result").path("processed_text").asText("");
                if (!ocrText.isBlank()) {
                    return ocrText;
                }
            }
        }
        return "";
    }

    /**
     * 把 DashScope 的错误翻译成用户能操作的一句话。
     * 原始 JSON 只进日志，不回显给前端（可能含 request id / 内部字段）。
     */
    private String describeHttpError(HttpStatusCodeException e) {
        int status = e.getStatusCode().value();
        String body = e.getResponseBodyAsString();
        log.warn("图片 OCR 调用失败: status={}, model={}, body={}", status, model,
                body == null ? "" : body.substring(0, Math.min(body.length(), 500)));
        if (status == 401 || status == 403) {
            return "图片文字识别鉴权失败（API Key 无效或无权限使用模型 " + model + "），请联系管理员。";
        }
        if (status == 429) {
            return "图片文字识别服务限流（免费额度可能已用尽），请稍后重试。";
        }
        if (status == 400) {
            return "图片无法识别（格式或尺寸不受支持），请转成 JPG/PNG 后重新上传。";
        }
        return "图片文字识别服务异常（HTTP " + status + "），请稍后重试。";
    }
}
