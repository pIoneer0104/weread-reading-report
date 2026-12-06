package com.readingreport.client;

import com.fasterxml.jackson.databind.JsonNode;
import com.readingreport.config.DeepSeekProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * DeepSeek 对话接口客户端，走 OpenAI 兼容的 /chat/completions。
 * 只做单轮补全，流式输出留到正式报告生成时再说。
 */
@Component
public class DeepSeekClient {

    private static final Logger log = LoggerFactory.getLogger(DeepSeekClient.class);

    private final DeepSeekProperties properties;
    private final RestClient restClient;
    private final Map<Integer, RestClient> timedClients = new ConcurrentHashMap<>();

    public DeepSeekClient(DeepSeekProperties properties) {
        this.properties = properties;
        this.restClient = buildClient(properties.getTimeoutSeconds());
    }

    private RestClient buildClient(int readTimeoutSeconds) {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(10));
        factory.setReadTimeout(Duration.ofSeconds(readTimeoutSeconds));
        return RestClient.builder().requestFactory(factory).build();
    }

    public record Completion(String content, int promptTokens, int completionTokens, long elapsedMs,
                             int cachedPromptTokens) {
    }

    public Completion chat(String systemPrompt, String userPrompt, String apiKey) {
        return chat(systemPrompt, userPrompt, apiKey, properties.getTemperature());
    }

    public Completion chat(String systemPrompt, String userPrompt, String apiKey, double temperature) {
        return chat(restClient, systemPrompt, userPrompt, apiKey, temperature, false);
    }

    /** 单章生成用短超时，超时由调用方降级到模板，避免整篇报告卡住 */
    public Completion chat(String systemPrompt, String userPrompt, String apiKey, double temperature,
                           int readTimeoutSeconds) {
        RestClient client = readTimeoutSeconds > 0
                ? timedClients.computeIfAbsent(readTimeoutSeconds, this::buildClient)
                : restClient;
        return chat(client, systemPrompt, userPrompt, apiKey, temperature, false);
    }

    /** 强制 JSON 输出：结构化章节必须走这里，否则模型容易返回散文，绕过引用与风格校验 */
    public Completion chatJson(String systemPrompt, String userPrompt, String apiKey, double temperature,
                               int readTimeoutSeconds) {
        RestClient client = readTimeoutSeconds > 0
                ? timedClients.computeIfAbsent(readTimeoutSeconds, this::buildClient)
                : restClient;
        return chat(client, systemPrompt, userPrompt, apiKey, temperature, true);
    }

    private Completion chat(RestClient client, String systemPrompt, String userPrompt, String apiKey,
                            double temperature, boolean jsonMode) {
        String key = (apiKey == null || apiKey.isBlank()) ? properties.getApiKey() : apiKey;
        if (key == null || key.isBlank()) {
            throw new IllegalStateException("未配置 DeepSeek API Key，请设置环境变量 DEEPSEEK_API_KEY");
        }

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", properties.getModel());
        body.put("messages", List.of(
                Map.of("role", "system", "content", systemPrompt),
                Map.of("role", "user", "content", userPrompt)
        ));
        body.put("temperature", temperature);
        body.put("max_tokens", properties.getMaxTokens());
        body.put("stream", false);
        if (jsonMode) {
            body.put("response_format", Map.of("type", "json_object"));
        }

        long start = System.currentTimeMillis();
        try {
            JsonNode response = client.post()
                    .uri(properties.getBaseUrl() + "/chat/completions")
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + key)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(body)
                    .retrieve()
                    .body(JsonNode.class);

            JsonNode choice = response == null ? null : response.path("choices").path(0);
            String content = choice == null ? null : choice.path("message").path("content").asText(null);
            if (content == null || content.isBlank()) {
                throw new IllegalStateException("DeepSeek 返回内容为空：" + response);
            }

            JsonNode usage = response.path("usage");
            long elapsed = System.currentTimeMillis() - start;
            int cachedPromptTokens = usage.path("prompt_cache_hit_tokens").asInt(0);
            if (cachedPromptTokens == 0) {
                cachedPromptTokens = usage.path("prompt_tokens_details").path("cached_tokens").asInt(0);
            }
            log.info("DeepSeek 完成：promptTokens={} cachedPromptTokens={} completionTokens={} 耗时={}ms",
                    usage.path("prompt_tokens").asInt(), cachedPromptTokens,
                    usage.path("completion_tokens").asInt(), elapsed);
            return new Completion(content,
                    usage.path("prompt_tokens").asInt(),
                    usage.path("completion_tokens").asInt(),
                    elapsed,
                    cachedPromptTokens);
        } catch (RestClientResponseException e) {
            throw new IllegalStateException("DeepSeek 接口 HTTP " + e.getStatusCode().value()
                    + "：" + e.getResponseBodyAsString());
        }
    }
}
