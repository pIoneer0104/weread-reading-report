package com.readingclock.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.readingclock.config.ReportProperties;
import com.readingclock.entity.Book;
import com.readingclock.entity.PreferTime;
import com.readingclock.entity.ReadStat;
import com.readingclock.entity.ShelfItem;
import com.readingclock.mapper.BookMapper;
import com.readingclock.mapper.PreferTimeMapper;
import com.readingclock.mapper.ReadStatMapper;
import com.readingclock.mapper.ShelfItemMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 七章报告聚合：只做数据组装，不生成文案。
 * 偏好画像、时间线、书架分层、书架内 4 本、站外 2 本都在这里汇成一份可直接渲染的 JSON。
 */
@Service
public class ReportAggregateService {

    private static final Logger log = LoggerFactory.getLogger(ReportAggregateService.class);
    private static final String REPORT_VERSION = "v4";
    private static final String PERIOD_OVERALL = "overall";
    private static final long LONG_STAY_DAYS = 350;
    private static final long SHORT_STAY_DAYS = 70;
    private static final int PEAK_HOURS = 8;

    private final ShelfItemMapper shelfItemMapper;
    private final BookMapper bookMapper;
    private final ReadStatMapper readStatMapper;
    private final PreferTimeMapper preferTimeMapper;
    private final PreferenceVectorService preferenceVectorService;
    private final RecommendationService recommendationService;
    private final SearchRecommendationService searchRecommendationService;
    private final TimelineService timelineService;
    private final ReportCacheService cacheService;
    private final ReportProperties properties;
    private final ObjectMapper objectMapper;

    public ReportAggregateService(ShelfItemMapper shelfItemMapper,
                                  BookMapper bookMapper,
                                  ReadStatMapper readStatMapper,
                                  PreferTimeMapper preferTimeMapper,
                                  PreferenceVectorService preferenceVectorService,
                                  RecommendationService recommendationService,
                                  SearchRecommendationService searchRecommendationService,
                                  TimelineService timelineService,
                                  ReportCacheService cacheService,
                                  ReportProperties properties,
                                  ObjectMapper objectMapper) {
        this.shelfItemMapper = shelfItemMapper;
        this.bookMapper = bookMapper;
        this.readStatMapper = readStatMapper;
        this.preferTimeMapper = preferTimeMapper;
        this.preferenceVectorService = preferenceVectorService;
        this.recommendationService = recommendationService;
        this.searchRecommendationService = searchRecommendationService;
        this.timelineService = timelineService;
        this.cacheService = cacheService;
        this.properties = properties;
        this.objectMapper = objectMapper;
    }

    public record HourSlice(int hour, long seconds, double percent) {
    }

    public record Overview(int shelfTotal, int readBooks, int finishedBooks, int readingBooks,
                           int unopenedBooks, long totalReadSeconds, int readDays, int avgMinutesPerDay,
                           int listenSeconds, int noteCount, int bookmarkCount) {
    }

    /** 第 04 章：阅读时间点。只放时段分布与峰值窗口，不推作息习惯 */
    public record Clock(int readDays, List<HourSlice> peakHours, String peakWindow) {
    }

    public record ShelfEntry(String title, long days) {
    }

    public record ShelfLayers(int longStayCount, List<ShelfEntry> longStay,
                              int shortStayCount, List<ShelfEntry> shortStay, int neutralCount) {
    }

    public record RecommendationBlock(int inShelfScored,
                                      List<RecommendationService.Recommendation> inShelf,
                                      int externalScored,
                                      List<SearchRecommendationService.Item> external,
                                      boolean needStockCheck, String externalError) {
    }

    public record Closing(String headline, List<String> evidence) {
    }

    public record ReportVO(String reportType, long userId, String dataHash, LocalDateTime generatedAt,
                           int generationMs, Overview overview,
                           PreferenceVectorService.PreferenceProfile preference,
                           TimelineService.TimelineData timeline, Clock clock, ShelfLayers shelf,
                           RecommendationBlock recommendations, Closing closing) {
    }

    public record Generated(String json, String dataHash, boolean cached, long reportId, long elapsedMs) {
    }

    public Generated generate(long userId) {
        long start = System.currentTimeMillis();
        String dataHash = fingerprint(userId);

        Optional<ReportCacheService.CacheHit> cached = cacheService.get(userId, dataHash);
        if (cached.isPresent()) {
            log.info("报告缓存命中（内存或数据库） userId={} dataHash={}", userId, dataHash);
            return new Generated(cached.get().json(), dataHash, true, cached.get().reportId(),
                    System.currentTimeMillis() - start);
        }

        List<ShelfItem> shelf = shelfItemMapper.selectList(
                new LambdaQueryWrapper<ShelfItem>().eq(ShelfItem::getUserId, userId));
        if (shelf.isEmpty()) {
            throw new IllegalStateException("书架数据为空，先调用 /debug/sync 同步行为数据");
        }
        Map<String, Book> bookMap = new HashMap<>();
        for (Book book : bookMapper.selectList(null)) {
            bookMap.put(book.getBookId(), book);
        }

        PreferenceVectorService.PreferenceProfile profile =
                preferenceVectorService.build(userId, true);
        RecommendationBlock recommendations = recommendations(userId);
        ReportVO report = new ReportVO("full", userId, dataHash, LocalDateTime.now(),
                (int) (System.currentTimeMillis() - start),
                overview(userId, shelf), profile, timelineService.build(userId), clock(userId),
                shelfLayers(shelf, bookMap), recommendations, closing(profile, recommendations));

        String json;
        try {
            json = objectMapper.writeValueAsString(report);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("报告序列化失败：" + e.getMessage());
        }
        long reportId = cacheService.put(userId, dataHash, json);
        return new Generated(json, dataHash, false, reportId, System.currentTimeMillis() - start);
    }

    private Overview overview(long userId, List<ShelfItem> shelf) {
        ReadStat overall = readStatMapper.selectOne(new LambdaQueryWrapper<ReadStat>()
                .eq(ReadStat::getUserId, userId)
                .eq(ReadStat::getPeriodType, PERIOD_OVERALL)
                .orderByDesc(ReadStat::getPeriodStart)
                .last("LIMIT 1"));

        long totalSeconds = overall != null && overall.getTotalReadTime() != null
                ? overall.getTotalReadTime()
                : shelf.stream().mapToLong(s -> nz(s.getReadTimeSeconds())).sum();
        int readDays = overall != null && overall.getReadDays() != null ? overall.getReadDays() : 0;
        int listenSeconds = overall != null && overall.getListenTime() != null ? overall.getListenTime() : 0;
        int readCount = (int) shelf.stream().filter(s -> Boolean.TRUE.equals(s.getEverRead())).count();
        int finishedCount = (int) shelf.stream().filter(s -> Boolean.TRUE.equals(s.getEverFinished())).count();

        return new Overview(shelf.size(), readCount, finishedCount, readCount - finishedCount,
                shelf.size() - readCount, totalSeconds, readDays,
                readDays > 0 ? (int) (totalSeconds / readDays / 60) : 0, listenSeconds,
                shelf.stream().mapToInt(s -> nz(s.getNoteCount())).sum(),
                shelf.stream().mapToInt(s -> nz(s.getBookmarkCount())).sum());
    }

    private Clock clock(long userId) {
        ReadStat overall = readStatMapper.selectOne(new LambdaQueryWrapper<ReadStat>()
                .eq(ReadStat::getUserId, userId)
                .eq(ReadStat::getPeriodType, PERIOD_OVERALL)
                .orderByDesc(ReadStat::getPeriodStart)
                .last("LIMIT 1"));
        List<PreferTime> hours = preferTimeMapper.selectList(new LambdaQueryWrapper<PreferTime>()
                .eq(PreferTime::getUserId, userId)
                .eq(PreferTime::getPeriodType, PERIOD_OVERALL)
                .orderByAsc(PreferTime::getHourIndex));

        long total = hours.stream().mapToLong(h -> nz(h.getSeconds())).sum();
        List<HourSlice> peaks = new ArrayList<>();
        if (total > 0) {
            hours.stream()
                    .filter(h -> nz(h.getSeconds()) > 0)
                    .sorted(Comparator.comparingInt((PreferTime h) -> nz(h.getSeconds())).reversed())
                    .limit(PEAK_HOURS)
                    .forEach(h -> peaks.add(new HourSlice(nz(h.getHourIndex()), nz(h.getSeconds()),
                            round(nz(h.getSeconds()) * 100.0 / total))));
        }
        String window = peaks.isEmpty() ? "未知"
                : String.format("%02d:00-%02d:00", peaks.get(0).hour(), (peaks.get(0).hour() + 1) % 24);
        int readDays = overall != null && overall.getReadDays() != null ? overall.getReadDays() : 0;
        return new Clock(readDays, peaks, window);
    }

    private ShelfLayers shelfLayers(List<ShelfItem> shelf, Map<String, Book> bookMap) {
        LocalDate today = LocalDate.now();
        List<ShelfEntry> longStay = new ArrayList<>();
        List<ShelfEntry> shortStay = new ArrayList<>();
        int neutral = 0;
        for (ShelfItem item : shelf) {
            if (Boolean.TRUE.equals(item.getEverRead()) || Boolean.TRUE.equals(item.getEverFinished())) {
                continue;
            }
            if (item.getShelfRefAt() == null) {
                neutral++;
                continue;
            }
            long days = ChronoUnit.DAYS.between(item.getShelfRefAt().toLocalDate(), today);
            String title = "《" + FactPackService.shortTitleOf(item, bookMap) + "》";
            if (days > LONG_STAY_DAYS) {
                longStay.add(new ShelfEntry(title, days));
            } else if (days <= SHORT_STAY_DAYS) {
                shortStay.add(new ShelfEntry(title, days));
            } else {
                neutral++;
            }
        }
        longStay.sort(Comparator.comparingLong(ShelfEntry::days).reversed());
        shortStay.sort(Comparator.comparingLong(ShelfEntry::days));
        return new ShelfLayers(longStay.size(), longStay, shortStay.size(), shortStay, neutral);
    }

    private RecommendationBlock recommendations(long userId) {
        RecommendationService.Result result = recommendationService.recommend(userId);
        List<RecommendationService.Recommendation> inShelf = result.ranked().stream()
                .limit(properties.getInShelfTopN())
                .toList();

        List<SearchRecommendationService.Item> external = List.of();
        String error = null;
        try {
            external = searchRecommendationService.recommend(userId,
                    properties.getExternalCandidateLimit(), properties.getExternalTopN()).items();
        } catch (RuntimeException e) {
            error = e.getMessage();
            log.warn("站外推荐生成失败，报告降级为只有书架内推荐：{}", e.getMessage());
        }
        return new RecommendationBlock(result.scored(), inShelf, external.size(), external,
                !external.isEmpty(), error);
    }

    private Closing closing(PreferenceVectorService.PreferenceProfile profile,
                            RecommendationBlock recommendations) {
        String motif = profile.motifSentence() == null || profile.motifSentence().isBlank()
                ? "尚未命名的母题" : profile.motifSentence().replaceAll("[。；，、\\s]+$", "");
        List<String> evidence = new ArrayList<>();
        if (profile.yearComparison() != null && profile.yearComparison().summary() != null) {
            evidence.add(profile.yearComparison().summary());
        }

        if (!recommendations.inShelf().isEmpty()) {
            RecommendationService.Recommendation top = recommendations.inShelf().get(0);
            top.reasons().forEach(r -> evidence.add(r.text()));
            return new Closing("下一本读《" + top.title() + "》：它命中「" + motif
                    + "」，而且已经在书架里放了 " + Math.max(top.shelfDays(), 0) + " 天。",
                    evidence.stream().limit(4).toList());
        }
        if (!recommendations.external().isEmpty()) {
            SearchRecommendationService.Item top = recommendations.external().get(0);
            top.recommendation().reasons().forEach(r -> evidence.add(r.text()));
            return new Closing("下一本读《" + top.title() + "》：站内检索命中「" + motif
                    + "」，打开前先确认库存。", evidence.stream().limit(4).toList());
        }
        return new Closing("书架里暂时没有可推荐的未读书，先把最近加入的几本打开。", evidence);
    }

    /** 数据指纹：书架规模、进度、时长、完成数、最近时间任一变化都会换哈希 */
    private String fingerprint(long userId) {
        List<ShelfItem> shelf = shelfItemMapper.selectList(
                new LambdaQueryWrapper<ShelfItem>().eq(ShelfItem::getUserId, userId));
        ReadStat overall = readStatMapper.selectOne(new LambdaQueryWrapper<ReadStat>()
                .eq(ReadStat::getUserId, userId)
                .eq(ReadStat::getPeriodType, PERIOD_OVERALL)
                .orderByDesc(ReadStat::getPeriodStart)
                .last("LIMIT 1"));

        long progressSum = shelf.stream().mapToLong(s -> nz(s.getReadingProgress())).sum();
        long readSeconds = shelf.stream().mapToLong(s -> nz(s.getReadTimeSeconds())).sum();
        long finished = shelf.stream().filter(s -> Boolean.TRUE.equals(s.getEverFinished())).count();
        LocalDateTime latest = null;
        for (ShelfItem item : shelf) {
            latest = later(latest, item.getLastReadAt());
            latest = later(latest, item.getFinishAt());
            latest = later(latest, item.getShelfRefAt());
        }
        String raw = String.join("|", REPORT_VERSION, String.valueOf(userId),
                String.valueOf(shelf.size()), String.valueOf(progressSum), String.valueOf(readSeconds),
                String.valueOf(finished),
                String.valueOf(overall == null ? 0 : nz(overall.getTotalReadTime())),
                String.valueOf(overall == null ? 0 : nz(overall.getReadDays())),
                latest == null ? "" : latest.toString());
        return sha256(raw);
    }

    private static LocalDateTime later(LocalDateTime current, LocalDateTime candidate) {
        if (candidate == null) {
            return current;
        }
        return current == null || candidate.isAfter(current) ? candidate : current;
    }

    private static String sha256(String raw) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] bytes = digest.digest(raw.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(bytes.length * 2);
            for (byte b : bytes) {
                hex.append(Character.forDigit((b >> 4) & 0xF, 16));
                hex.append(Character.forDigit(b & 0xF, 16));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }

    private static int nz(Integer value) {
        return value == null ? 0 : value;
    }

    private static double round(double value) {
        return Math.round(value * 100) / 100.0;
    }
}
