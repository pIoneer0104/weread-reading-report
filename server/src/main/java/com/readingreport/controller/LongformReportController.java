package com.readingreport.controller;

import com.readingreport.common.ApiResponse;
import com.readingreport.common.UserContext;
import com.readingreport.config.ReportProperties;
import com.readingreport.entity.AiCallLog;
import com.readingreport.exception.TooManyRequestsException;
import com.readingreport.service.LongformReportService;
import com.readingreport.service.RateLimitService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 七章长文报告：大纲可人工修改，正文逐章生成并即时入库。
 */
@RestController
@RequestMapping("/api/report/longform")
public class LongformReportController {

    private final LongformReportService longformReportService;
    private final RateLimitService rateLimitService;
    private final ReportProperties reportProperties;

    public LongformReportController(LongformReportService longformReportService,
                                    RateLimitService rateLimitService,
                                    ReportProperties reportProperties) {
        this.longformReportService = longformReportService;
        this.rateLimitService = rateLimitService;
        this.reportProperties = reportProperties;
    }

    @PostMapping("/generate")
    public ApiResponse<LongformReportService.GenerateResult> generate(
            @RequestParam(defaultValue = "false") boolean force) {
        long userId = UserContext.require();
        if (!rateLimitService.tryAcquire(userId)) {
            long retryAfter = rateLimitService.retryAfterSeconds(userId);
            throw new TooManyRequestsException("请求过于频繁，每分钟最多 "
                    + reportProperties.getRateLimitPerMinute() + " 次，请 " + retryAfter + " 秒后再试", retryAfter);
        }
        return ApiResponse.ok(longformReportService.generate(userId, null, force));
    }

    @GetMapping("/{reportId}/outline")
    public ApiResponse<LongformReportService.OutlineView> outline(@PathVariable long reportId) {
        return ApiResponse.ok(longformReportService.getOutline(UserContext.require(), reportId));
    }

    @GetMapping("/{reportId}")
    public ApiResponse<LongformReportService.ReportView> report(@PathVariable long reportId) {
        return ApiResponse.ok(longformReportService.getReport(UserContext.require(), reportId));
    }

    @GetMapping("/{reportId}/calls")
    public ApiResponse<List<AiCallLog>> calls(@PathVariable long reportId) {
        return ApiResponse.ok(longformReportService.getCalls(UserContext.require(), reportId));
    }

    @PutMapping("/{reportId}/outline")
    public ApiResponse<LongformReportService.OutlineView> updateOutline(
            @PathVariable long reportId,
            @RequestBody List<LongformReportService.OutlineUpdate> updates) {
        return ApiResponse.ok(longformReportService.updateOutline(UserContext.require(), reportId, updates));
    }
}
