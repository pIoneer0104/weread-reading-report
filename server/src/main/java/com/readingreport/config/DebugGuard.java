package com.readingreport.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 调试接口包含签发任意用户 token 的能力，只能在本地开发环境开启。
 * 非 local 环境一旦误开，直接让应用启动失败，避免带病上线。
 */
@Component
public class DebugGuard {

    private static final Logger log = LoggerFactory.getLogger(DebugGuard.class);

    public DebugGuard(@Value("${debug.enabled:false}") boolean debugEnabled,
                      @Value("${app.env:local}") String appEnv) {
        if (!debugEnabled) {
            return;
        }
        if (!"local".equalsIgnoreCase(appEnv)) {
            throw new IllegalStateException(
                    "debug.enabled=true 只允许在 APP_ENV=local 下使用，当前 APP_ENV=" + appEnv
                            + "。生产环境请设置 DEBUG_ENABLED=false。");
        }
        log.warn("调试接口已开启（/debug/**），仅限本地开发使用，请勿用于线上");
    }
}
