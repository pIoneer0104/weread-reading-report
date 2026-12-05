package com.readingreport.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.readingreport.entity.Report;
import com.readingreport.exception.TooManyRequestsException;
import com.readingreport.mapper.ReportMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 长文生成的成本闸门：每日次数 + 全局并发。
 * 每日次数以 report 表当天已落库的 longform 报告为准，缓存命中不计数，force 生成会新建报告因此计数。
 */
@Service
public class AiQuotaService {

    private static final String REPORT_TYPE_LONGFORM = "longform";

    private final ReportMapper reportMapper;
    private final int dailyLimit;
    private final int maxConcurrent;
    private final AtomicInteger inFlight = new AtomicInteger();
    private final Map<Long, Integer> reservations = new ConcurrentHashMap<>();

    public AiQuotaService(ReportMapper reportMapper,
                          @Value("${report.ai-daily-generate-limit:3}") int dailyLimit,
                          @Value("${report.ai-max-concurrent:2}") int maxConcurrent) {
        this.reportMapper = reportMapper;
        this.dailyLimit = dailyLimit;
        this.maxConcurrent = Math.max(1, maxConcurrent);
    }

    public Permit acquire(long userId) {
        if (inFlight.incrementAndGet() > maxConcurrent) {
            inFlight.decrementAndGet();
            throw new TooManyRequestsException("当前生成任务较多，请稍后再试", 30);
        }
        boolean acquired = false;
        try {
            Long usedToday = reportMapper.selectCount(new LambdaQueryWrapper<Report>()
                    .eq(Report::getUserId, userId)
                    .eq(Report::getReportType, REPORT_TYPE_LONGFORM)
                    .ge(Report::getCreatedAt, LocalDate.now().atStartOfDay()));
            int used = usedToday == null ? 0 : usedToday.intValue();
            int reserved = reservations.getOrDefault(userId, 0);
            if (dailyLimit > 0 && used + reserved >= dailyLimit) {
                throw new TooManyRequestsException(
                        "今天的长文报告生成次数已用完（每天 " + dailyLimit + " 次），请明天再试",
                        secondsUntilTomorrow());
            }
            reservations.merge(userId, 1, Integer::sum);
            acquired = true;
            return new Permit(userId);
        } finally {
            if (!acquired) {
                inFlight.decrementAndGet();
            }
        }
    }

    private static long secondsUntilTomorrow() {
        LocalDateTime now = LocalDateTime.now();
        return Math.max(1, Duration.between(now, LocalDate.now().plusDays(1).atStartOfDay()).getSeconds());
    }

    public final class Permit implements AutoCloseable {

        private final long userId;
        private boolean closed;

        private Permit(long userId) {
            this.userId = userId;
        }

        @Override
        public void close() {
            if (closed) {
                return;
            }
            closed = true;
            reservations.compute(userId, (key, value) -> value == null || value <= 1 ? null : value - 1);
            inFlight.decrementAndGet();
        }
    }
}
