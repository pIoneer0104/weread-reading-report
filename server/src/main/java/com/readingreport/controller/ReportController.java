package com.readingreport.controller;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.readingreport.common.ApiResponse;
import com.readingreport.common.UserContext;
import com.readingreport.config.ReportProperties;
import com.readingreport.service.RateLimitService;
import com.readingreport.service.ReportAggregateService;
import com.readingreport.service.ReportCacheService;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 正式报告接口。用户身份来自登录 token，所有读写都限定在当前 userId。
 */
@RestController
@RequestMapping("/api/report")
public class ReportController {

    private final ReportAggregateService reportAggregateService;
    private final ReportCacheService reportCacheService;
    private final RateLimitService rateLimitService;
    private final ReportProperties properties;
    private final ObjectMapper objectMapper;

    public ReportController(ReportAggregateService reportAggregateService,
                            ReportCacheService reportCacheService,
                            RateLimitService rateLimitService,
                            ReportProperties properties,
                            ObjectMapper objectMapper) {
        this.reportAggregateService = reportAggregateService;
        this.reportCacheService = reportCacheService;
        this.rateLimitService = rateLimitService;
        this.properties = properties;
        this.objectMapper = objectMapper;
    }

    @PostMapping("/generate")
    public ResponseEntity<ApiResponse<JsonNode>> generate() {
        long userId = UserContext.require();
        if (!rateLimitService.tryAcquire(userId)) {
            long retryAfter = rateLimitService.retryAfterSeconds(userId);
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                    .header("Retry-After", String.valueOf(retryAfter))
                    .body(ApiResponse.fail(429, "请求过于频繁，每分钟最多 "
                            + properties.getRateLimitPerMinute() + " 次，请 " + retryAfter + " 秒后再试"));
        }

        ReportAggregateService.Generated generated = reportAggregateService.generate(userId);
        JsonNode data = parse(generated.json());
        if (data instanceof ObjectNode node) {
            node.put("cached", generated.cached());
            node.put("generationMs", generated.elapsedMs());
            node.put("reportId", generated.reportId());
        }
        return ResponseEntity.ok(ApiResponse.ok(data));
    }

    @GetMapping("/{id}")
    public ApiResponse<JsonNode> get(@PathVariable long id) {
        long userId = UserContext.require();
        return ApiResponse.ok(parse(reportCacheService.getOwnedJson(userId, id)));
    }

    private JsonNode parse(String json) {
        try {
            return objectMapper.readTree(json);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("报告 JSON 解析失败：" + e.getMessage());
        }
    }
}
