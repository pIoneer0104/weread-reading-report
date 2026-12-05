package com.readingreport.service;

import java.util.List;

/**
 * 一次书籍内容同步的结果摘要。
 */
public record ContentSyncResult(
        int total,
        int success,
        int skipped,
        int failed,
        List<String> failures,
        long elapsedMs
) {
}
