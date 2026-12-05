package com.readingreport.common;

import com.readingreport.exception.AuthException;

/**
 * 当前请求的登录用户。拦截器写入，请求结束时清理。
 */
public final class UserContext {

    private static final ThreadLocal<Long> CURRENT = new ThreadLocal<>();

    private UserContext() {
    }

    public static void set(long userId) {
        CURRENT.set(userId);
    }

    public static Long get() {
        return CURRENT.get();
    }

    public static long require() {
        Long userId = CURRENT.get();
        if (userId == null) {
            throw new AuthException("未登录或登录已过期");
        }
        return userId;
    }

    public static void clear() {
        CURRENT.remove();
    }
}
