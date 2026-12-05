package com.readingreport.service;

import java.time.LocalDateTime;

/**
 * 一次行为数据同步的结果摘要，用于接口返回和日志。
 */
public record SyncResult(
        long userId,
        int bookCount,
        int shelfCount,
        int everReadCount,
        int everFinishedCount,
        int readStatRows,
        int preferHourRows,
        long elapsedMs,
        LocalDateTime syncedAt
) {
}
