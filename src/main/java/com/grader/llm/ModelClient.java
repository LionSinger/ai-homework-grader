package com.grader.llm;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 多模态大模型调用客户端：同时支持 DashScope 原生协议与 OpenAI 兼容协议。
 *
 * <p>图片以 Data URI 内联（本地文件读入后 Base64），按传入顺序即页码顺序。
 * 调用参数取 {@link ModelConfigService} 当前生效配置；apiKey 只出现在请求头，不进入日志与异常。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ModelClient {

    /** 禁止访问的云厂商元数据主机名 */
    private static final Set<String> BLOCKED_HOSTS = Set.of("metadata.google.internal", "metadata", "instance-data");

    private static final double TOP_P = 0.1;

    private static final int MAX_ERROR_BODY_CHARS = 800;

    private final ModelConfigService modelConfigService;

    private volatile HttpClient httpClient;
    private volatile int cachedConnectTimeoutSeconds = -1;

    /**
     * 使用当前默认模型发起多模态对话。
     *
     * @param systemPrompt 系统提示词
     * @param userPrompt   用户提示词
     * @param imageSources 图片源：本地文件路径或 Data URI，顺序即页码顺序
     */
    public ChatResult chat(String systemPrompt, String userPrompt, List<String> imageSources) {
        return chat(null, systemPrompt, userPrompt, imageSources);
    }

    /**
     * 使用指定模型（为空则用默认模型）发起多模态对话。
     */
    public ChatResult chat(String modelOverride, String systemPrompt, String userPrompt, List<String> imageSources) {
        ResolvedModelConfig config = modelConfigService.resolve();
        validateConfig(config, imageSources);
        String model = StringUtils.isNotBlank(modelOverride) ? modelOverride.trim() : config.model();
        String protocol = config.protocol();
        String url = "OPENAI".equals(protocol) ? openAiUrl(config.baseUrl()) : dashScopeUrl(config.baseUrl());
        validateEndpoint(url);

        JSONObject payload = "OPENAI".equals(protocol)
                ? buildOpenAiPayload(config, model, systemPrompt, userPrompt, imageSources)
                : buildDashScopePayload(config, model, systemPrompt, userPrompt, imageSources);

        HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(Math.max(30, config.readTimeoutSeconds())))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + StringUtils.trimToEmpty(config.apiKey()))
                .POST(HttpRequest.BodyPublishers.ofString(payload.toJSONString(), StandardCharsets.UTF_8))
                .build();

        log.info("[模型调用] protocol={}, model={}, images={}, systemLen={}, userLen={}, url={}",
                protocol, model, imageSources.size(), StringUtils.length(systemPrompt),
                StringUtils.length(userPrompt), maskUrl(url));
        long startMs = System.currentTimeMillis();
        HttpResponse<String> response;
        try {
            response = client(config.connectTimeoutSeconds()).send(request,
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (HttpTimeoutException e) {
            throw new RuntimeException("调用大模型超时（超过 " + config.readTimeoutSeconds() + " 秒），请减少页数或改用更快的模型", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("调用大模型被中断", e);
        } catch (IOException e) {
            throw new RuntimeException("调用大模型网络异常: " + e.getMessage(), e);
        }
        long elapsedMs = System.currentTimeMillis() - startMs;
        String body = response.body();
        int status = response.statusCode();
        if (status != 200) {
            throw new RuntimeException("调用大模型失败，HTTP " + status + "，" + abbreviate(body));
        }

        ChatResult result = "OPENAI".equals(protocol)
                ? parseOpenAiResponse(body)
                : parseDashScopeResponse(body);
        result.setElapsedMs(elapsedMs);
        result.setModel(model);
        result.setContent(JsonSupport.cleanCodeBlock(result.getContent()));
        if (StringUtils.isBlank(result.getContent())) {
            throw new RuntimeException("大模型返回正文为空");
        }
        ModelUsageTracker.record(result.getUsage(), config.inputPricePerMillion(), config.outputPricePerMillion());
        log.info("[模型调用] 完成 model={}, costMs={}, contentLength={}",
                model, elapsedMs, result.getContent().length());
        return result;
    }

    // ------------------------------------------------------------------ 请求体

    private JSONObject buildOpenAiPayload(ResolvedModelConfig config, String model, String systemPrompt,
                                          String userPrompt, List<String> imageSources) {
        JSONObject payload = new JSONObject();
        payload.put("model", model);
        payload.put("temperature", config.temperature());
        if (!config.thinking()) {
            payload.put("top_p", TOP_P);
        }
        // 仅在开启思考模式时下发 enable_thinking，避免部分兼容端点因未知参数返回 400
        if (config.thinking()) {
            payload.put("enable_thinking", true);
        }
        payload.put("max_tokens", config.maxTokens());
        payload.put("stream", false);

        JSONArray messages = new JSONArray();
        if (StringUtils.isNotBlank(systemPrompt)) {
            JSONObject systemMessage = new JSONObject();
            systemMessage.put("role", "system");
            systemMessage.put("content", systemPrompt);
            messages.add(systemMessage);
        }
        JSONArray userContent = new JSONArray();
        for (String source : imageSources) {
            JSONObject imageUrlNode = new JSONObject();
            imageUrlNode.put("url", toDataUri(source));
            JSONObject imagePart = new JSONObject();
            imagePart.put("type", "image_url");
            imagePart.put("image_url", imageUrlNode);
            userContent.add(imagePart);
        }
        JSONObject textPart = new JSONObject();
        textPart.put("type", "text");
        textPart.put("text", StringUtils.defaultString(userPrompt));
        userContent.add(textPart);

        JSONObject userMessage = new JSONObject();
        userMessage.put("role", "user");
        userMessage.put("content", userContent);
        messages.add(userMessage);

        payload.put("messages", messages);
        return payload;
    }

    private JSONObject buildDashScopePayload(ResolvedModelConfig config, String model, String systemPrompt,
                                             String userPrompt, List<String> imageSources) {
        JSONObject payload = new JSONObject();
        payload.put("model", model);

        JSONArray messages = new JSONArray();
        if (StringUtils.isNotBlank(systemPrompt)) {
            JSONObject systemMessage = new JSONObject();
            systemMessage.put("role", "system");
            JSONArray content = new JSONArray();
            JSONObject textNode = new JSONObject();
            textNode.put("text", systemPrompt);
            content.add(textNode);
            systemMessage.put("content", content);
            messages.add(systemMessage);
        }
        JSONObject userMessage = new JSONObject();
        userMessage.put("role", "user");
        JSONArray userContent = new JSONArray();
        for (String source : imageSources) {
            JSONObject imageNode = new JSONObject();
            imageNode.put("image", toDataUri(source));
            userContent.add(imageNode);
        }
        JSONObject textNode = new JSONObject();
        textNode.put("text", StringUtils.defaultString(userPrompt));
        userContent.add(textNode);
        userMessage.put("content", userContent);
        messages.add(userMessage);

        payload.put("input", Map.of("messages", messages));

        JSONObject parameters = new JSONObject();
        parameters.put("temperature", config.temperature());
        if (!config.thinking()) {
            parameters.put("top_p", TOP_P);
        }
        parameters.put("max_tokens", config.maxTokens());
        if (config.thinking()) {
            parameters.put("enable_thinking", true);
        }
        payload.put("parameters", parameters);
        return payload;
    }

    // ------------------------------------------------------------------ 响应解析

    private ChatResult parseOpenAiResponse(String body) {
        JSONObject json;
        try {
            json = JSON.parseObject(body);
        } catch (Exception e) {
            throw new RuntimeException("大模型响应不是合法 JSON: " + abbreviate(body), e);
        }
        JSONArray choices = json.getJSONArray("choices");
        if (choices == null || choices.isEmpty()) {
            throw new RuntimeException("大模型响应缺少 choices: " + abbreviate(body));
        }
        JSONObject choice = choices.getJSONObject(0);
        String finishReason = firstNonBlank(choice.getString("finish_reason"), choice.getString("finishReason"));
        if ("length".equalsIgnoreCase(finishReason)) {
            throw new RuntimeException("模型输出因达到 max_tokens 上限被截断，结果不可用。请减少页数或调大 maxTokens 后重试");
        }
        JSONObject message = choice.getJSONObject("message");
        if (message == null) {
            throw new RuntimeException("大模型响应缺少 message: " + abbreviate(body));
        }
        String text = readContentText(message.get("content"));
        if (StringUtils.isBlank(text)) {
            if (StringUtils.isNotBlank(message.getString("reasoning_content"))) {
                throw new RuntimeException("模型只返回了思考内容、没有返回正文，通常是 max_tokens 不足或模型不支持图片输入");
            }
            throw new RuntimeException("大模型返回正文为空: " + abbreviate(body));
        }
        ChatResult result = new ChatResult();
        result.setContent(text);
        result.setUsage(json.getJSONObject("usage"));
        return result;
    }

    private ChatResult parseDashScopeResponse(String body) {
        JSONObject json;
        try {
            json = JSON.parseObject(body);
        } catch (Exception e) {
            throw new RuntimeException("大模型响应不是合法 JSON: " + abbreviate(body), e);
        }
        JSONObject output = json.getJSONObject("output");
        if (output == null) {
            throw new RuntimeException("大模型响应缺少 output: " + abbreviate(body));
        }
        JSONArray choices = output.getJSONArray("choices");
        if (choices != null && !choices.isEmpty()) {
            JSONObject choice = choices.getJSONObject(0);
            String finishReason = firstNonBlank(choice.getString("finish_reason"), choice.getString("finishReason"));
            if ("length".equalsIgnoreCase(finishReason)) {
                throw new RuntimeException("模型输出因达到 max_tokens 上限被截断，结果不可用。请减少页数或调大 maxTokens 后重试");
            }
            JSONObject message = choice.getJSONObject("message");
            if (message != null) {
                String text = readContentText(message.get("content"));
                if (StringUtils.isNotBlank(text)) {
                    ChatResult result = new ChatResult();
                    result.setContent(text);
                    result.setUsage(json.getJSONObject("usage"));
                    return result;
                }
            }
        }
        String text = output.getString("text");
        if (StringUtils.isNotBlank(text)) {
            ChatResult result = new ChatResult();
            result.setContent(text);
            result.setUsage(json.getJSONObject("usage"));
            return result;
        }
        throw new RuntimeException("大模型返回正文为空: " + abbreviate(body));
    }

    private String readContentText(Object content) {
        if (content == null) {
            return null;
        }
        if (content instanceof JSONArray blocks) {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < blocks.size(); i++) {
                JSONObject block = blocks.getJSONObject(i);
                if (block != null && StringUtils.isNotBlank(block.getString("text"))) {
                    sb.append(block.getString("text"));
                }
            }
            return sb.toString();
        }
        return String.valueOf(content);
    }

    // ------------------------------------------------------------------ 图片与地址

    private String toDataUri(String source) {
        String value = StringUtils.trimToEmpty(source);
        if (value.isEmpty()) {
            throw new IllegalArgumentException("图片内容为空");
        }
        if (value.startsWith("data:")) {
            return value;
        }
        try {
            byte[] bytes = Files.readAllBytes(Path.of(value));
            if (bytes.length == 0) {
                throw new IllegalArgumentException("图片文件为空: " + Path.of(value).getFileName());
            }
            return "data:" + detectMimeType(bytes) + ";base64," + Base64.getEncoder().encodeToString(bytes);
        } catch (IOException e) {
            throw new RuntimeException("读取图片失败: " + Path.of(value).getFileName() + "，原因: " + e.getMessage(), e);
        }
    }

    private String detectMimeType(byte[] bytes) {
        if (bytes.length >= 3 && (bytes[0] & 0xFF) == 0xFF && (bytes[1] & 0xFF) == 0xD8) {
            return "image/jpeg";
        }
        if (bytes.length >= 8 && (bytes[0] & 0xFF) == 0x89 && bytes[1] == 'P' && bytes[2] == 'N' && bytes[3] == 'G') {
            return "image/png";
        }
        if (bytes.length >= 6 && bytes[0] == 'G' && bytes[1] == 'I' && bytes[2] == 'F') {
            return "image/gif";
        }
        if (bytes.length >= 12 && bytes[0] == 'R' && bytes[1] == 'I' && bytes[2] == 'F' && bytes[3] == 'F') {
            return "image/webp";
        }
        if (bytes.length >= 2 && bytes[0] == 'B' && bytes[1] == 'M') {
            return "image/bmp";
        }
        return "image/jpeg";
    }

    private String openAiUrl(String baseUrl) {
        String base = StringUtils.stripEnd(StringUtils.trimToEmpty(baseUrl), "/");
        if (base.isEmpty()) {
            throw new IllegalArgumentException("baseUrl 不能为空");
        }
        if (StringUtils.endsWithIgnoreCase(base, "/chat/completions")) {
            return base;
        }
        return base + "/chat/completions";
    }

    private String dashScopeUrl(String baseUrl) {
        String base = StringUtils.stripEnd(StringUtils.trimToEmpty(baseUrl), "/");
        if (base.isEmpty()) {
            throw new IllegalArgumentException("baseUrl 不能为空");
        }
        if (StringUtils.endsWithIgnoreCase(base, "/multimodal-generation/generation")) {
            return base;
        }
        return base + "/multimodal-generation/generation";
    }

    private void validateConfig(ResolvedModelConfig config, List<String> imageSources) {
        if (StringUtils.isBlank(config.baseUrl())) {
            throw new IllegalArgumentException("baseUrl 不能为空，请在页面“模型配置”或 application.yml 中配置");
        }
        if (StringUtils.isBlank(config.apiKey())) {
            throw new IllegalArgumentException("apiKey 不能为空，请在页面“模型配置”或 application.yml 中配置");
        }
        if (StringUtils.isBlank(config.model())) {
            throw new IllegalArgumentException("model 不能为空");
        }
        if (imageSources == null || imageSources.isEmpty()) {
            throw new IllegalArgumentException("至少需要一张图片");
        }
    }

    /** 仅允许 http/https，并拒绝云厂商元数据地址（内网自建模型服务允许） */
    private void validateEndpoint(String url) {
        URI uri;
        try {
            uri = URI.create(url);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("baseUrl 格式非法: " + maskUrl(url));
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!"http".equals(scheme) && !"https".equals(scheme)) {
            throw new IllegalArgumentException("baseUrl 仅支持 http/https 协议");
        }
        String host = normalizeHost(uri.getHost());
        if (host.isEmpty()) {
            throw new IllegalArgumentException("baseUrl 缺少主机名");
        }
        if (BLOCKED_HOSTS.contains(host) || isLinkLocal(host)) {
            throw new IllegalArgumentException("baseUrl 指向受限地址，拒绝访问: " + host);
        }
    }

    private static String normalizeHost(String host) {
        if (host == null) {
            return "";
        }
        String normalized = host.trim().toLowerCase(Locale.ROOT);
        if (normalized.startsWith("[") && normalized.endsWith("]")) {
            normalized = normalized.substring(1, normalized.length() - 1);
        }
        return StringUtils.stripEnd(normalized, ".");
    }

    private static boolean isLinkLocal(String host) {
        try {
            for (InetAddress address : InetAddress.getAllByName(host)) {
                if (address.isLinkLocalAddress()) {
                    return true;
                }
            }
        } catch (UnknownHostException e) {
            return false;
        }
        return false;
    }

    /** 脱敏 URL：丢弃 userinfo/query/fragment，避免密钥进入日志 */
    static String maskUrl(String url) {
        try {
            URI uri = URI.create(url);
            StringBuilder sb = new StringBuilder();
            sb.append(uri.getScheme() == null ? "" : uri.getScheme()).append("://");
            sb.append(uri.getHost() == null ? "" : uri.getHost());
            if (uri.getPort() > 0) {
                sb.append(':').append(uri.getPort());
            }
            sb.append(uri.getPath() == null ? "" : uri.getPath());
            return sb.toString();
        } catch (IllegalArgumentException e) {
            return "<无法解析的地址>";
        }
    }

    private HttpClient client(int connectTimeoutSeconds) {
        int timeout = Math.max(5, connectTimeoutSeconds);
        HttpClient current = httpClient;
        if (current != null && cachedConnectTimeoutSeconds == timeout) {
            return current;
        }
        synchronized (this) {
            if (httpClient == null || cachedConnectTimeoutSeconds != timeout) {
                httpClient = HttpClient.newBuilder()
                        .connectTimeout(Duration.ofSeconds(timeout))
                        .version(HttpClient.Version.HTTP_1_1)
                        .build();
                cachedConnectTimeoutSeconds = timeout;
            }
            return httpClient;
        }
    }

    private static String firstNonBlank(String... values) {
        for (String value : values) {
            if (StringUtils.isNotBlank(value)) {
                return value.trim();
            }
        }
        return "";
    }

    private static String abbreviate(String text) {
        if (text == null) {
            return "";
        }
        return text.length() <= MAX_ERROR_BODY_CHARS ? text : text.substring(0, MAX_ERROR_BODY_CHARS) + "…(已截断)";
    }
}
