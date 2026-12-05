package com.readingreport.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.readingreport.client.WeReadClient;
import com.readingreport.entity.Book;
import com.readingreport.entity.BookMeta;
import com.readingreport.mapper.BookMapper;
import com.readingreport.mapper.BookMetaMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 书籍内容元信息同步：把每本书的简介与章节结构抓下来存进 book_meta。
 * <p>
 * 单本失败只记录不中断；每本之间固定间隔，避免把第三方接口打出限流。
 * 划线原文不在这里抓——它属于内容特征证据，Day 9 随特征抽取一起写 book_feature。
 */
@Service
public class BookContentSyncService {

    private static final Logger log = LoggerFactory.getLogger(BookContentSyncService.class);

    /** 低于这个字数的章节是封面、版权页、目录，不计入章节统计 */
    private static final int MIN_CHAPTER_WORDS = 500;
    private static final int INTRO_MAX_CHARS = 200;
    private static final int ANTHOLOGY_MIN_CHAPTERS = 8;
    private static final int ANTHOLOGY_MAX_AVG_WORDS = 8000;
    private static final double ANTHOLOGY_MAX_CV = 0.5;

    private final WeReadClient weReadClient;
    private final BookMapper bookMapper;
    private final BookMetaMapper bookMetaMapper;

    public BookContentSyncService(WeReadClient weReadClient,
                                  BookMapper bookMapper,
                                  BookMetaMapper bookMetaMapper) {
        this.weReadClient = weReadClient;
        this.bookMapper = bookMapper;
        this.bookMetaMapper = bookMetaMapper;
    }

    /**
     * @param limit       本次最多处理多少本，0 表示不限制
     * @param onlyMissing 为 true 时跳过已经有 book_meta 记录的书，用于断点续跑
     * @param intervalMs  每本之间的间隔毫秒
     */
    public ContentSyncResult sync(String apiKey, int limit, boolean onlyMissing, long intervalMs) {
        long start = System.currentTimeMillis();

        List<String> bookIds = new ArrayList<>();
        for (Book book : bookMapper.selectList(
                new LambdaQueryWrapper<Book>().orderByAsc(Book::getId))) {
            bookIds.add(book.getBookId());
        }

        Map<String, BookMeta> existing = new HashMap<>();
        for (BookMeta meta : bookMetaMapper.selectList(null)) {
            existing.put(meta.getBookId(), meta);
        }

        int total = 0;
        int success = 0;
        int skipped = 0;
        int failed = 0;
        List<String> failures = new ArrayList<>();

        for (String bookId : bookIds) {
            if (limit > 0 && total >= limit) {
                break;
            }
            total++;
            if (onlyMissing && existing.containsKey(bookId)) {
                skipped++;
                continue;
            }
            try {
                BookMeta meta = fetchOne(bookId, apiKey, existing.get(bookId));
                if (meta.getId() == null) {
                    bookMetaMapper.insert(meta);
                    existing.put(bookId, meta);
                } else {
                    bookMetaMapper.updateById(meta);
                }
                success++;
                log.info("内容同步 {}/{} bookId={} 章节={} 均章字数={} 短篇集={}",
                        success, total, bookId, meta.getChapterCount(),
                        meta.getAvgChapterWords(), meta.getIsAnthology());
            } catch (Exception e) {
                failed++;
                failures.add(bookId + " -> " + e.getMessage());
                log.warn("内容同步失败 bookId={}：{}", bookId, e.getMessage());
            }
            sleep(intervalMs);
        }

        long elapsed = System.currentTimeMillis() - start;
        log.info("内容同步结束 处理={} 成功={} 跳过={} 失败={} 耗时={}ms",
                total, success, skipped, failed, elapsed);
        return new ContentSyncResult(total, success, skipped, failed, failures, elapsed);
    }

    private BookMeta fetchOne(String bookId, String apiKey, BookMeta existing) {
        JsonNode info = weReadClient.call("/book/info", Map.<String, Object>of("bookId", bookId), apiKey);
        JsonNode chapterResp = weReadClient.call("/book/chapterinfo", Map.<String, Object>of("bookId", bookId), apiKey);

        BookMeta meta = existing != null ? existing : new BookMeta();
        meta.setBookId(bookId);
        meta.setIntro(normalizeIntro(info.path("intro").asText("")));

        int rating = info.path("newRating").asInt(0);
        meta.setRating(rating > 0
                ? BigDecimal.valueOf(rating).divide(BigDecimal.TEN, 1, RoundingMode.HALF_UP)
                : null);

        List<Integer> wordCounts = new ArrayList<>();
        int totalWords = 0;
        for (JsonNode chapter : chapterResp.path("chapters")) {
            int words = chapter.path("wordCount").asInt(0);
            if (words < MIN_CHAPTER_WORDS) {
                continue;
            }
            wordCounts.add(words);
            totalWords += words;
        }

        int chapterCount = wordCounts.size();
        int avgWords = chapterCount > 0 ? totalWords / chapterCount : 0;
        meta.setWordCount(totalWords);
        meta.setChapterCount(chapterCount);
        meta.setAvgChapterWords(avgWords);
        meta.setIsAnthology(isAnthology(chapterCount, avgWords, wordCounts));
        meta.setFetchedAt(LocalDateTime.now());
        return meta;
    }

    /**
     * 短篇集初判：章节数够多、平均章节字数不高、各章长度接近。
     * 只是初判，最终由 Day 9 的模型结合简介确认后覆盖。
     */
    private boolean isAnthology(int chapterCount, int avgWords, List<Integer> wordCounts) {
        if (chapterCount < ANTHOLOGY_MIN_CHAPTERS || avgWords == 0 || avgWords >= ANTHOLOGY_MAX_AVG_WORDS) {
            return false;
        }
        double mean = wordCounts.stream().mapToInt(Integer::intValue).average().orElse(0);
        if (mean == 0) {
            return false;
        }
        double variance = wordCounts.stream()
                .mapToDouble(w -> (w - mean) * (w - mean))
                .average()
                .orElse(0);
        double cv = Math.sqrt(variance) / mean;
        return cv < ANTHOLOGY_MAX_CV;
    }

    private String normalizeIntro(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String cleaned = raw.replaceAll("[\\r\\n]+", " ")
                .replaceAll("\\s{2,}", " ")
                .trim();
        return cleaned.length() <= INTRO_MAX_CHARS
                ? cleaned
                : cleaned.substring(0, INTRO_MAX_CHARS) + "…";
    }

    private void sleep(long millis) {
        if (millis <= 0) {
            return;
        }
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
