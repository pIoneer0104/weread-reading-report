package com.readingreport.service;

import com.readingreport.config.ReportProperties;
import org.springframework.stereotype.Service;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 按用户固定窗口限流：每分钟 N 次。
 * 未装 Redis，先用单机内存实现；多实例部署时换成 Redis INCR + EXPIRE 即可。
 */
@Service
public class RateLimitService {

    private static final long WINDOW_MS = 60_000L;

    private final ReportProperties properties;
    private final Map<Long, Window> windows = new ConcurrentHashMap<>();

    public RateLimitService(ReportProperties properties) {
        this.properties = properties;
    }

    private static final class Window {
        private final long windowStart;
        private int count;

        private Window(long windowStart, int count) {
            this.windowStart = windowStart;
            this.count = count;
        }
    }

    public boolean tryAcquire(long userId) {
        if (!properties.isRateLimitEnabled()) {
            return true;
        }
        long now = System.currentTimeMillis();
        Window window = windows.compute(userId, (key, old) -> {
            if (old == null || now - old.windowStart >= WINDOW_MS) {
                return new Window(now, 1);
            }
            old.count++;
            return old;
        });
        return window.count <= properties.getRateLimitPerMinute();
    }

    public long retryAfterSeconds(long userId) {
        Window window = windows.get(userId);
        if (window == null) {
            return 0;
        }
        long remaining = WINDOW_MS - (System.currentTimeMillis() - window.windowStart);
        return Math.max(0, (remaining + 999) / 1000);
    }
}
