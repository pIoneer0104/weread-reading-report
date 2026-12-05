package com.readingreport.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 报告聚合与访问控制参数。缓存时长、限流阈值都外置，压测后只调配置。
 */
@ConfigurationProperties(prefix = "report")
public class ReportProperties {

    private int cacheTtlHours = 24;
    private int rateLimitPerMinute = 10;
    private boolean rateLimitEnabled = true;
    private int inShelfTopN = 4;
    private int externalTopN = 2;
    private int externalCandidateLimit = 6;
    /** 单章生成超时，超时后该章回落规则模板 */
    private int chapterTimeoutSeconds = 20;
    /** 大纲生成超时，超时后回落默认大纲 */
    private int outlineTimeoutSeconds = 45;

    public int getCacheTtlHours() {
        return cacheTtlHours;
    }

    public void setCacheTtlHours(int cacheTtlHours) {
        this.cacheTtlHours = cacheTtlHours;
    }

    public int getRateLimitPerMinute() {
        return rateLimitPerMinute;
    }

    public void setRateLimitPerMinute(int rateLimitPerMinute) {
        this.rateLimitPerMinute = rateLimitPerMinute;
    }

    public boolean isRateLimitEnabled() {
        return rateLimitEnabled;
    }

    public void setRateLimitEnabled(boolean rateLimitEnabled) {
        this.rateLimitEnabled = rateLimitEnabled;
    }

    public int getInShelfTopN() {
        return inShelfTopN;
    }

    public void setInShelfTopN(int inShelfTopN) {
        this.inShelfTopN = inShelfTopN;
    }

    public int getExternalTopN() {
        return externalTopN;
    }

    public void setExternalTopN(int externalTopN) {
        this.externalTopN = externalTopN;
    }

    public int getExternalCandidateLimit() {
        return externalCandidateLimit;
    }

    public void setExternalCandidateLimit(int externalCandidateLimit) {
        this.externalCandidateLimit = externalCandidateLimit;
    }

    public int getChapterTimeoutSeconds() {
        return chapterTimeoutSeconds;
    }

    public void setChapterTimeoutSeconds(int chapterTimeoutSeconds) {
        this.chapterTimeoutSeconds = chapterTimeoutSeconds;
    }

    public int getOutlineTimeoutSeconds() {
        return outlineTimeoutSeconds;
    }

    public void setOutlineTimeoutSeconds(int outlineTimeoutSeconds) {
        this.outlineTimeoutSeconds = outlineTimeoutSeconds;
    }
}
