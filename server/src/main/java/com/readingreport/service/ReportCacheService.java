package com.readingreport.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.readingreport.config.ReportProperties;
import com.readingreport.entity.Report;
import com.readingreport.exception.ForbiddenException;
import com.readingreport.exception.NotFoundException;
import com.readingreport.mapper.ReportMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 报告缓存：内存做 24 小时快速命中，数据库 report 表做跨重启兜底。
 * 未装 Redis，先用这两层替代；接入 Redis 时只需要换掉本类实现。
 */
@Service
public class ReportCacheService {

    private static final Logger log = LoggerFactory.getLogger(ReportCacheService.class);
    private static final String REPORT_TYPE = "full";

    private final ReportMapper reportMapper;
    private final ReportProperties properties;

    private final Map<String, MemoryEntry> memory = new ConcurrentHashMap<>();

    public ReportCacheService(ReportMapper reportMapper, ReportProperties properties) {
        this.reportMapper = reportMapper;
        this.properties = properties;
    }

    public record CacheHit(String json, long reportId) {
    }

    private record MemoryEntry(String json, long reportId, long expiresAt) {
    }

    public Optional<CacheHit> get(long userId, String dataHash) {
        return get(userId, dataHash, REPORT_TYPE);
    }

    public Optional<CacheHit> get(long userId, String dataHash, String reportType) {
        String key = cacheKey(userId, reportType, dataHash);
        MemoryEntry entry = memory.get(key);
        long now = System.currentTimeMillis();
        if (entry != null && entry.expiresAt() > now) {
            return Optional.of(new CacheHit(entry.json(), entry.reportId()));
        }
        if (entry != null) {
            memory.remove(key);
        }

        Report report = reportMapper.selectOne(new LambdaQueryWrapper<Report>()
                .eq(Report::getUserId, userId)
                .eq(Report::getReportType, reportType)
                .eq(Report::getDataHash, dataHash)
                .ge(Report::getCreatedAt, LocalDateTime.now().minusHours(properties.getCacheTtlHours()))
                .orderByDesc(Report::getCreatedAt)
                .last("LIMIT 1"));
        if (report == null || report.getContentJson() == null || report.getContentJson().isBlank()) {
            return Optional.empty();
        }
        memory.put(key, new MemoryEntry(report.getContentJson(), report.getId(), expiresAt()));
        log.info("报告缓存命中（数据库） userId={} type={} dataHash={}", userId, reportType, dataHash);
        return Optional.of(new CacheHit(report.getContentJson(), report.getId()));
    }

    /** 按报告 ID 取正文，并校验归属：不存在 404，越权 403。 */
    public String getOwnedJson(long userId, long reportId) {
        Report report = reportMapper.selectById(reportId);
        if (report == null) {
            throw new NotFoundException("报告不存在");
        }
        if (!Objects.equals(report.getUserId(), userId)) {
            throw new ForbiddenException("无权访问该报告");
        }
        if (report.getContentJson() == null || report.getContentJson().isBlank()) {
            throw new NotFoundException("报告内容为空");
        }
        return report.getContentJson();
    }

    public long put(long userId, String dataHash, String json) {
        return put(userId, dataHash, json, REPORT_TYPE);
    }

    public long put(long userId, String dataHash, String json, String reportType) {
        Report report = new Report();
        report.setUserId(userId);
        report.setReportType(reportType);
        report.setContentJson(json);
        report.setDataHash(dataHash);
        report.setCreatedAt(LocalDateTime.now());
        reportMapper.insert(report);
        memory.put(cacheKey(userId, reportType, dataHash),
                new MemoryEntry(json, report.getId(), expiresAt()));
        return report.getId();
    }

    /** 报告行已经存在时，只写内存缓存，避免重复插入 */
    public void remember(long userId, String dataHash, String json, long reportId, String reportType) {
        memory.put(cacheKey(userId, reportType, dataHash),
                new MemoryEntry(json, reportId, expiresAt()));
    }

    private static String cacheKey(long userId, String reportType, String dataHash) {
        return userId + ":" + reportType + ":" + dataHash;
    }

    private long expiresAt() {
        return System.currentTimeMillis() + properties.getCacheTtlHours() * 3600_000L;
    }
}
