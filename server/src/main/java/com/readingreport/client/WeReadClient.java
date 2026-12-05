package com.readingreport.client;

import com.fasterxml.jackson.databind.JsonNode;
import com.readingreport.config.WeReadProperties;
import com.readingreport.exception.WeReadException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 微信读书 Agent Gateway 统一客户端。
 * 所有接口共用一个入口地址，靠 api_name 区分；请求体字段必须平铺在最外层。
 */
@Component
public class WeReadClient {

    private static final Logger log = LoggerFactory.getLogger(WeReadClient.class);

    /** 微信读书业务限流错误码 */
    private static final int RATE_LIMIT_ERRCODE = -2014;

    private final WeReadProperties properties;
    private final RestClient restClient;

    public WeReadClient(WeReadProperties properties) {
        this.properties = properties;
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(properties.getTimeoutSeconds()));
        factory.setReadTimeout(Duration.ofSeconds(properties.getTimeoutSeconds()));
        this.restClient = RestClient.builder()
                .requestFactory(factory)
                .build();
    }

    public JsonNode call(String apiName, Map<String, Object> params) {
        return call(apiName, params, properties.getApiKey());
    }

    public JsonNode call(String apiName, Map<String, Object> params, String apiKey) {
        if (apiKey == null || apiKey.isBlank()) {
            throw new WeReadException(-1, "未配置微信读书 API Key，请设置环境变量 WEREAD_API_KEY");
        }

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("api_name", apiName);
        body.put("skill_version", properties.getSkillVersion());
        if (params != null) {
            body.putAll(params);
        }

        int maxAttempts = properties.getMaxRetries() + 1;
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            try {
                JsonNode response = restClient.post()
                        .uri(properties.getBaseUrl())
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + apiKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .body(body)
                        .retrieve()
                        .body(JsonNode.class);
                return checkResponse(apiName, response);
            } catch (WeReadException e) {
                if (e.getErrcode() == RATE_LIMIT_ERRCODE && attempt < maxAttempts) {
                    log.warn("调用 {} 触发限流 errcode={}，第 {} 次退避重试", apiName, e.getErrcode(), attempt);
                    sleepRateLimit(attempt);
                    continue;
                }
                throw e;
            } catch (RestClientResponseException e) {
                if (isRetryable(e) && attempt < maxAttempts) {
                    log.warn("调用 {} 返回 {}，第 {} 次退避重试", apiName, e.getStatusCode().value(), attempt);
                    sleepRateLimit(attempt);
                    continue;
                }
                throw new WeReadException(-2,
                        "微信读书接口 HTTP " + e.getStatusCode().value() + "：" + e.getResponseBodyAsString());
            } catch (ResourceAccessException e) {
                if (attempt < maxAttempts) {
                    log.warn("调用 {} 网络异常（{}），第 {} 次重试", apiName, e.getMessage(), attempt);
                    sleep(attempt);
                    continue;
                }
                throw new WeReadException(-3, "微信读书接口网络异常：" + e.getMessage());
            }
        }
        throw new WeReadException(-4, "微信读书接口调用失败：" + apiName);
    }

    private JsonNode checkResponse(String apiName, JsonNode response) {
        if (response == null) {
            throw new WeReadException(-5, "微信读书接口返回空响应：" + apiName);
        }
        JsonNode errcode = response.get("errcode");
        if (errcode != null && errcode.asInt() != 0) {
            String errmsg = response.path("errmsg").asText("");
            throw new WeReadException(errcode.asInt(),
                    "微信读书接口业务错误 [" + apiName + "] errcode=" + errcode.asInt() + " " + errmsg);
        }
        return response;
    }

    private void sleep(int attempt) {
        try {
            Thread.sleep(500L * attempt);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** 限流退避要明显长于普通重试，否则重试本身又会被打回 */
    private void sleepRateLimit(int attempt) {
        try {
            Thread.sleep(1500L * attempt);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** 5xx、499（微信读书限流专用状态码）、以及响应体里带 -2014 的，都值得退避重试 */
    private boolean isRetryable(RestClientResponseException e) {
        if (e.getStatusCode().is5xxServerError() || e.getStatusCode().value() == 499) {
            return true;
        }
        String body = e.getResponseBodyAsString();
        return body != null && body.contains("\"errcode\":-2014");
    }
}
