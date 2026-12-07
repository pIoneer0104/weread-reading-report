package com.readingreport.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.readingreport.entity.Book;
import com.readingreport.entity.BookFeature;
import com.readingreport.entity.BookMeta;
import com.readingreport.entity.PreferTime;
import com.readingreport.entity.ReadStat;
import com.readingreport.entity.ShelfItem;
import com.readingreport.mapper.BookFeatureMapper;
import com.readingreport.mapper.BookMapper;
import com.readingreport.mapper.BookMetaMapper;
import com.readingreport.mapper.PreferTimeMapper;
import com.readingreport.mapper.ReadStatMapper;
import com.readingreport.mapper.ShelfItemMapper;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 事实引用索引：给模型一份可引用的 factRef 清单，再用同一份索引回查模型写出的段落。
 * 段落引用了不存在的字段、或正文数字与字段值对不上，就整段丢弃，不进入正文。
 */
@Service
public class FactRefService {

    private static final String PERIOD_OVERALL = "overall";
    private static final int PEAK_HOURS = 8;
    private static final int TOP_MONTHS = 6;
    private static final int TOP_AUTHORS = 8;
    private static final long LONG_STAY_DAYS = 350;
    private static final long SHORT_STAY_DAYS = 70;
    /** 模型常把时段引用写成 B.hour.12-13 或 B.12，统一收回到 B.hour.12 */
    private static final Pattern HOUR_REF_PATTERN = Pattern.compile("^B\\.?(?:hour\\.?)?(\\d{1,2})(?:\\D.*)?$");
    /** 批次引用里的月份可能写成 2025-8，统一补零到 2025-08 */
    private static final Pattern BATCH_REF_PATTERN =
            Pattern.compile("^E\\.batch\\.(\\d{4})-(\\d{1,2})(\\.[a-zA-Z]+)$");

    private final ShelfItemMapper shelfItemMapper;
    private final BookMapper bookMapper;
    private final BookMetaMapper bookMetaMapper;
    private final BookFeatureMapper bookFeatureMapper;
    private final ReadStatMapper readStatMapper;
    private final PreferTimeMapper preferTimeMapper;

    public FactRefService(ShelfItemMapper shelfItemMapper,
                          BookMapper bookMapper,
                          BookMetaMapper bookMetaMapper,
                          BookFeatureMapper bookFeatureMapper,
                          ReadStatMapper readStatMapper,
                          PreferTimeMapper preferTimeMapper) {
        this.shelfItemMapper = shelfItemMapper;
        this.bookMapper = bookMapper;
        this.bookMetaMapper = bookMetaMapper;
        this.bookFeatureMapper = bookFeatureMapper;
        this.readStatMapper = readStatMapper;
        this.preferTimeMapper = preferTimeMapper;
    }

    public enum Kind {
        /** 正文里必须出现这个数字 */
        NUMBER,
        /** 正文里必须出现这本书的书名 */
        TITLE,
        /** 正文里必须出现这个年月 */
        MONTH,
        /** 正文里必须出现这个作者名 */
        NAME
    }

    public record FactValue(Kind kind, String display) {
    }

    public record Observation(String text, String factRef) {
    }

    public record DroppedObservation(String text, String factRef, String reason) {
    }

    public record FilterResult(String content, List<Observation> kept, List<DroppedObservation> dropped,
                               int wordCount) {
    }

    public record BookFact(String title, String author, String category, String status, int progress,
                           int wordCount, boolean anthology, int readSeconds,
                           LocalDateTime shelfAt, LocalDateTime finishAt) {
    }

    public record HourFact(int hour, long seconds, double percent) {
    }

    public record MonthFact(String month, int count, List<String> titles) {
    }

    public record AuthorFact(String author, int count) {
    }

    public record FactIndex(Map<String, FactValue> refs, String catalog,
                            int shelfTotal, int readCount, int finishedCount, int unopened,
                            long totalSeconds, int readDays, int avgMinutes, long listenSeconds,
                            int noteCount, int bookmarkCount,
                            List<BookFact> books, List<HourFact> hours,
                            List<MonthFact> batchMonths, List<MonthFact> finishMonths,
                            List<AuthorFact> authors, List<BookFact> longStay, List<BookFact> shortStay,
                            List<String> versions) {
    }

    public FactIndex build(long userId) {
        List<ShelfItem> shelf = shelfItemMapper.selectList(
                new LambdaQueryWrapper<ShelfItem>().eq(ShelfItem::getUserId, userId));
        if (shelf.isEmpty()) {
            throw new IllegalStateException("还没有同步阅读数据，请先同步书架数据");
        }

        Map<String, Book> bookMap = new HashMap<>();
        for (Book book : bookMapper.selectList(null)) {
            bookMap.put(book.getBookId(), book);
        }
        Map<String, BookMeta> metaMap = new HashMap<>();
        for (BookMeta meta : bookMetaMapper.selectList(null)) {
            metaMap.put(meta.getBookId(), meta);
        }
        Map<String, BookFeature> featureMap = new HashMap<>();
        for (BookFeature feature : bookFeatureMapper.selectList(null)) {
            featureMap.put(feature.getBookId(), feature);
        }

        ReadStat overall = readStatMapper.selectOne(new LambdaQueryWrapper<ReadStat>()
                .eq(ReadStat::getUserId, userId)
                .eq(ReadStat::getPeriodType, PERIOD_OVERALL)
                .orderByDesc(ReadStat::getPeriodStart)
                .last("LIMIT 1"));
        List<PreferTime> hourRows = preferTimeMapper.selectList(new LambdaQueryWrapper<PreferTime>()
                .eq(PreferTime::getUserId, userId)
                .eq(PreferTime::getPeriodType, PERIOD_OVERALL)
                .orderByAsc(PreferTime::getHourIndex));

        long totalSeconds = overall != null && overall.getTotalReadTime() != null
                ? overall.getTotalReadTime()
                : shelf.stream().mapToLong(s -> nz(s.getReadTimeSeconds())).sum();
        int readDays = overall != null && overall.getReadDays() != null ? overall.getReadDays() : 0;
        long listenSeconds = overall != null && overall.getListenTime() != null ? overall.getListenTime() : 0;
        int readCount = (int) shelf.stream().filter(s -> Boolean.TRUE.equals(s.getEverRead())).count();
        int finishedCount = (int) shelf.stream().filter(s -> Boolean.TRUE.equals(s.getEverFinished())).count();
        int unopened = shelf.size() - readCount;
        int noteCount = shelf.stream().mapToInt(s -> nz(s.getNoteCount())).sum();
        int bookmarkCount = shelf.stream().mapToInt(s -> nz(s.getBookmarkCount())).sum();
        int avgMinutes = readDays > 0 ? (int) (totalSeconds / readDays / 60) : 0;

        List<BookFact> books = new ArrayList<>();
        for (ShelfItem item : shelf) {
            Book book = bookMap.get(item.getBookId());
            if (book == null || book.getTitle() == null) {
                continue;
            }
            BookMeta meta = metaMap.get(item.getBookId());
            books.add(new BookFact(
                    FactPackService.cleanTitle(book.getTitle()),
                    book.getAuthor() == null ? "" : book.getAuthor().trim(),
                    book.getCategory() == null ? "未分类" : book.getCategory(),
                    FactPackService.statusText(item),
                    item.getReadingProgress() == null ? 0 : item.getReadingProgress(),
                    meta != null && meta.getWordCount() != null ? meta.getWordCount() : 0,
                    isAnthology(meta, featureMap.get(item.getBookId())),
                    nz(item.getReadTimeSeconds()),
                    item.getShelfRefAt(), item.getFinishAt()));
        }

        List<HourFact> hours = new ArrayList<>();
        long hourTotal = hourRows.stream().mapToLong(h -> nz(h.getSeconds())).sum();
        if (hourTotal > 0) {
            hourRows.stream()
                    .filter(h -> nz(h.getSeconds()) > 0)
                    .sorted(Comparator.comparingInt((PreferTime h) -> nz(h.getSeconds())).reversed())
                    .limit(PEAK_HOURS)
                    .forEach(h -> hours.add(new HourFact(nz(h.getHourIndex()), nz(h.getSeconds()),
                            Math.round(nz(h.getSeconds()) * 1000.0 / hourTotal) / 10.0)));
        }

        List<MonthFact> batchMonths = monthFacts(shelf, bookMap, true);
        List<MonthFact> finishMonths = monthFacts(shelf, bookMap, false);

        Map<String, Integer> authorCounts = new LinkedHashMap<>();
        Map<String, List<BookFact>> byNormalizedTitle = new LinkedHashMap<>();
        for (BookFact book : books) {
            if (!book.author().isEmpty()) {
                authorCounts.merge(book.author(), 1, Integer::sum);
            }
            byNormalizedTitle.computeIfAbsent(FactPackService.normalizeTitle(book.title()),
                    k -> new ArrayList<>()).add(book);
        }
        List<AuthorFact> authors = authorCounts.entrySet().stream()
                .filter(e -> e.getValue() > 1)
                .sorted(Map.Entry.<String, Integer>comparingByValue().reversed())
                .limit(TOP_AUTHORS)
                .map(e -> new AuthorFact(e.getKey(), e.getValue()))
                .toList();
        List<String> versions = byNormalizedTitle.entrySet().stream()
                .filter(e -> e.getValue().size() > 1)
                .map(e -> e.getValue().get(0).title())
                .toList();

        LocalDate today = LocalDate.now();
        List<BookFact> longStay = new ArrayList<>();
        List<BookFact> shortStay = new ArrayList<>();
        for (BookFact book : books) {
            if (book.shelfAt() == null || book.status().startsWith("已读完") || book.status().startsWith("读到")
                    || book.status().startsWith("打开过")) {
                continue;
            }
            long days = ChronoUnit.DAYS.between(book.shelfAt().toLocalDate(), today);
            if (days > LONG_STAY_DAYS) {
                longStay.add(book);
            } else if (days <= SHORT_STAY_DAYS) {
                shortStay.add(book);
            }
        }
        longStay.sort(Comparator.comparing(BookFact::shelfAt));
        shortStay.sort(Comparator.comparing(BookFact::shelfAt).reversed());

        Map<String, FactValue> refs = new LinkedHashMap<>();
        putNumber(refs, "A.shelfTotal", shelf.size());
        putNumber(refs, "A.readCount", readCount);
        putNumber(refs, "A.finishedCount", finishedCount);
        putNumber(refs, "A.unopened", unopened);
        putNumber(refs, "A.totalHours", round1(totalSeconds / 3600.0));
        putNumber(refs, "A.readDays", readDays);
        putNumber(refs, "A.avgMinutes", avgMinutes);
        putNumber(refs, "A.listenHours", round1(listenSeconds / 3600.0));
        putNumber(refs, "A.noteCount", noteCount);
        putNumber(refs, "A.bookmarkCount", bookmarkCount);
        for (HourFact hour : hours) {
            refs.put("B.hour." + String.format("%02d", hour.hour()),
                    new FactValue(Kind.NUMBER, formatDecimal(round1(hour.seconds() / 3600.0))));
        }
        Set<String> seenTitles = new HashSet<>();
        for (BookFact book : books) {
            String key = FactPackService.normalizeTitle(book.title());
            if (key.isEmpty() || !seenTitles.add(key)) {
                continue;
            }
            refs.put("C.book." + key, new FactValue(Kind.TITLE, book.title()));
        }
        for (MonthFact month : batchMonths) {
            refs.put("D.batch." + month.month(), new FactValue(Kind.NUMBER, String.valueOf(month.count())));
        }
        for (MonthFact month : finishMonths) {
            refs.put("D.finish." + month.month(), new FactValue(Kind.NUMBER, String.valueOf(month.count())));
        }
        for (String version : versions) {
            refs.put("D.version." + FactPackService.normalizeTitle(version),
                    new FactValue(Kind.TITLE, version));
        }
        for (AuthorFact author : authors) {
            refs.put("D.author." + author.author(), new FactValue(Kind.NAME, author.author()));
        }
        putNumber(refs, "D.longStay", longStay.size());
        putNumber(refs, "D.shortStay", shortStay.size());
        // 偏好章只给代表书抽样，这里补一份全量类别计数，避免模型把抽样当全量下结论
        Map<String, Integer> finishedCategories = new LinkedHashMap<>();
        for (BookFact book : books) {
            if (book.status().startsWith("已读完")) {
                String category = book.category() == null || book.category().isBlank()
                        ? "未分类" : book.category();
                finishedCategories.merge(category, 1, Integer::sum);
            }
        }
        for (Map.Entry<String, Integer> entry : finishedCategories.entrySet()) {
            putNumber(refs, "A.cat." + entry.getKey(), entry.getValue());
        }
        // 时间派生特征：与事实包里的 E.* 提示一一对应，由原始时间戳统一计算，避免两端口径漂移
        TimeDerivedFeatures.Result time = TimeDerivedFeatures.compute(shelf, metaMap, hourRows, overall);
        registerTimeRefs(refs, time);
        registerBackfillRefs(refs, shelf, metaMap, time);

        String catalog = buildCatalog(refs);
        return new FactIndex(refs, catalog, shelf.size(), readCount, finishedCount, unopened,
                totalSeconds, readDays, avgMinutes, listenSeconds, noteCount, bookmarkCount,
                books, hours, batchMonths, finishMonths, authors, longStay, shortStay, versions);
    }

    /** 按章给引用清单：只暴露本章事实包覆盖到的字段，减少无效引用和提示词体积 */
    public String catalogFor(FactIndex index, String chapterKey) {
        return catalogFor(index, chapterKey, Set.of());
    }

    public String catalogFor(FactIndex index, String chapterKey, Set<String> avoidTitles) {
        Set<String> avoid = normalizeTitles(avoidTitles);
        Map<String, BookFact> bookIndex = indexByTitle(index);
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, FactValue> entry : index.refs().entrySet()) {
            if (refAllowed(bookIndex, entry.getKey(), chapterKey, avoid)) {
                sb.append(entry.getKey()).append('=').append(entry.getValue().display()).append('\n');
            }
        }
        return sb.toString();
    }

    /** 本章允许点名的书（归一化书名），供正文书名白名单校验使用 */
    public Set<String> allowedTitleKeys(FactIndex index, String chapterKey) {
        Set<String> keys = new HashSet<>();
        for (BookFact book : index.books()) {
            String key = FactPackService.normalizeTitle(book.title());
            if (!key.isEmpty() && bookAllowed(book.status(), chapterKey)) {
                keys.add(key);
            }
        }
        return keys;
    }

    /**
     * 章节级字段隔离：每章只放行本章事实包覆盖的字段。
     * 总览章独占全局统计，时间点章只碰时段与时长，书架与推荐只碰书目和分层，
     * 从引用层面避免同一组数字在多章反复出现。
     */
    private boolean allowedRef(String ref, String chapterKey) {
        return switch (chapterKey) {
            case "overview" -> ref.startsWith("A.") || ref.startsWith("E.age.") || ref.startsWith("F.");
            // 偏好章只碰书目内容、作者与读完类别计数，不碰批次、月份、版本、书架分层，避免与时间线章撞车
            case "preference" -> ref.startsWith("C.") || ref.startsWith("D.author.")
                    || ref.startsWith("A.cat.") || "A.finishedCount".equals(ref)
                    || ref.startsWith("E.finish.") || ref.startsWith("F.");
            case "timeline" -> ref.startsWith("C.") || ref.startsWith("D.batch.")
                    || ref.startsWith("D.finish.") || ref.startsWith("D.version.")
                    || ref.startsWith("D.author.")
                    || ref.startsWith("E.lag.") || ref.startsWith("E.len.")
                    || ref.startsWith("E.speed.") || ref.startsWith("E.batch.")
                    || ref.startsWith("E.cadence.") || ref.startsWith("F.");
            case "clock" -> ref.startsWith("B.") || "A.totalHours".equals(ref)
                    || "A.readDays".equals(ref) || "A.avgMinutes".equals(ref)
                    || ref.startsWith("E.hour.");
            // 书架与推荐只碰分层，不碰批次/月份/版本/作者，避免复述时间线章
            case "shelf" -> ref.startsWith("C.") || "D.longStay".equals(ref)
                    || "D.shortStay".equals(ref) || "A.unopened".equals(ref)
                    || ref.startsWith("E.recency.");
            case "recommend" -> ref.startsWith("C.") || "D.longStay".equals(ref)
                    || "D.shortStay".equals(ref) || ref.startsWith("E.pace.");
            case "closing" -> ref.startsWith("C.") || ref.startsWith("E.stale.");
            default -> true;
        };
    }

    /**
     * 书名也按章隔离：偏好章只能点读完的书，书架与推荐只能点从未打开的书，
     * 收尾章只能点还没读完的书。模型即使照抄清单外的书名，也会在这里被拦下。
     */
    private boolean refAllowed(Map<String, BookFact> bookIndex, String ref, String chapterKey,
                               Set<String> avoid) {
        if (!allowedRef(ref, chapterKey)) {
            return false;
        }
        if (!ref.startsWith("C.book.")) {
            return true;
        }
        String key = ref.substring("C.book.".length());
        if (avoid.contains(key)) {
            return false;
        }
        BookFact book = bookIndex.get(key);
        return book != null && bookAllowed(book.status(), chapterKey);
    }

    private static boolean bookAllowed(String status, String chapterKey) {
        return switch (chapterKey) {
            case "overview", "clock" -> false;
            case "preference" -> status.startsWith("已读完");
            case "shelf", "recommend" -> status.startsWith("从未打开");
            case "closing" -> !status.startsWith("已读完");
            default -> true;
        };
    }

    private static Map<String, BookFact> indexByTitle(FactIndex index) {
        Map<String, BookFact> map = new HashMap<>();
        for (BookFact book : index.books()) {
            String key = FactPackService.normalizeTitle(book.title());
            if (!key.isEmpty()) {
                map.putIfAbsent(key, book);
            }
        }
        return map;
    }

    private static Set<String> normalizeTitles(Set<String> titles) {
        Set<String> keys = new HashSet<>();
        if (titles != null) {
            for (String title : titles) {
                String key = FactPackService.normalizeTitle(title);
                if (!key.isEmpty()) {
                    keys.add(key);
                }
            }
        }
        return keys;
    }

    public FilterResult filter(FactIndex index, String chapterKey, List<Observation> observations) {
        return filter(index, chapterKey, observations, Set.of());
    }

    public FilterResult filter(FactIndex index, String chapterKey, List<Observation> observations,
                               Set<String> avoidTitles) {
        Set<String> avoid = normalizeTitles(avoidTitles);
        Map<String, BookFact> bookIndex = indexByTitle(index);
        List<Observation> kept = new ArrayList<>();
        List<DroppedObservation> dropped = new ArrayList<>();
        if (observations != null) {
            for (Observation observation : observations) {
                if (observation == null || observation.text() == null || observation.text().isBlank()) {
                    continue;
                }
                String text = observation.text().trim();
                String ref = resolveRef(observation.factRef() == null ? "" : observation.factRef().trim());
                if (ref.isEmpty()) {
                    dropped.add(new DroppedObservation(text, "", "缺少 factRef"));
                    continue;
                }
                if (!refAllowed(bookIndex, ref, chapterKey, avoid)) {
                    String reason = ref.startsWith("C.book.") ? "本章不能引用这本书" : "本章不应引用这个字段";
                    dropped.add(new DroppedObservation(text, ref, reason));
                    continue;
                }
                FactValue value = index.refs().get(ref);
                if (value == null) {
                    dropped.add(new DroppedObservation(text, ref, "factRef 不在事实索引里"));
                    continue;
                }
                if (!matches(value, text)) {
                    dropped.add(new DroppedObservation(text, ref, "正文与 factRef 的数值或名称不一致"));
                    continue;
                }
                kept.add(new Observation(text, ref));
            }
        }
        StringBuilder content = new StringBuilder();
        for (Observation observation : kept) {
            if (content.length() > 0) {
                content.append("\n\n");
            }
            content.append(observation.text());
        }
        String text = content.toString();
        return new FilterResult(text, kept, dropped, text.replaceAll("\\s", "").length());
    }

    /** 把模型写歪的引用键收回索引里的标准键，避免整段因键名格式被误杀 */
    private static String resolveRef(String ref) {
        if (ref.isEmpty()) {
            return ref;
        }
        Matcher hour = HOUR_REF_PATTERN.matcher(ref);
        if (hour.matches()) {
            int value = Integer.parseInt(hour.group(1));
            if (value >= 0 && value <= 23) {
                return "B.hour." + String.format("%02d", value);
            }
        }
        if (ref.startsWith("C.book.")) {
            String key = FactPackService.normalizeTitle(ref.substring("C.book.".length()));
            if (!key.isEmpty()) {
                return "C.book." + key;
            }
        }
        Matcher batch = BATCH_REF_PATTERN.matcher(ref);
        if (batch.matches()) {
            return "E.batch." + batch.group(1) + "-" + String.format("%02d", Integer.parseInt(batch.group(2)))
                    + batch.group(3);
        }
        return switch (ref) {
            case "E.lagMedian", "E.lag.medianDays" -> "E.lag.median";
            case "E.speed", "E.speed.hours" -> "E.speed.hoursPer10k";
            case "E.cadence.median", "E.cadence.medianDays" -> "E.cadence.medianGap";
            case "E.cadence.max", "E.cadence.maxDays" -> "E.cadence.maxGap";
            case "E.stale.median", "E.stale.medianDay" -> "E.stale.medianDays";
            case "E.hour.top1Share" -> "E.hour.top1";
            case "E.hour.top3Share" -> "E.hour.top3";
            case "E.age.median", "E.age.medianAge" -> "E.age.medianDays";
            case "E.age.oldest" -> "E.age.oldestDays";
            case "E.finish.span" -> "E.finish.spanDays";
            case "E.finish.top3" -> "E.finish.top3Share";
            case "E.finish.median" -> "E.finish.medianAgoDays";
            case "E.recency.median" -> "E.recency.medianAgoDays";
            case "E.pace.days" -> "E.pace.daysFor200k";
            default -> ref;
        };
    }

    private boolean matches(FactValue value, String text) {
        switch (value.kind()) {
            case NUMBER:
                return containsNumber(text, value.display());
            case TITLE:
                return FactPackService.normalizeTitle(text)
                        .contains(FactPackService.normalizeTitle(value.display()));
            case MONTH:
                return containsMonth(text, value.display());
            case NAME:
                return text.contains(value.display());
            default:
                return false;
        }
    }

    /** 19 不能匹配 190；62.5 用原样小数匹配 */
    private static boolean containsNumber(String text, String display) {
        Pattern pattern = Pattern.compile("(?<![0-9.])" + Pattern.quote(display) + "(?![0-9])");
        return pattern.matcher(text).find();
    }

    private static boolean containsMonth(String text, String display) {
        try {
            YearMonth month = YearMonth.parse(display);
            String year = String.valueOf(month.getYear());
            String m = String.valueOf(month.getMonthValue());
            // 正文习惯写成「2025 年 11 月」，先把空白去掉再匹配，避免月份引用被误杀
            String compact = text.replaceAll("\\s+", "");
            return compact.contains(year + "年" + m + "月")
                    || compact.contains(year + "-" + m)
                    || compact.contains(year + "/" + m)
                    || compact.contains(year + "." + m);
        } catch (RuntimeException e) {
            return text.contains(display);
        }
    }

    /**
     * 时间派生特征的引用键。只有对应章节事实包输出了这类字段，allowedRef 才会放行，
     * 因此这里可以一次性全量注册，不会造成跨章复用。
     */
    private static void registerTimeRefs(Map<String, FactValue> refs, TimeDerivedFeatures.Result time) {
        if (time.lagSamples() > 0) {
            putNumber(refs, "E.lag.median", time.lagMedianDays());
            putNumber(refs, "E.lag.sameDay", time.sameDay());
            putNumber(refs, "E.lag.week", time.withinWeek());
            putNumber(refs, "E.lag.month", time.withinMonth());
            putNumber(refs, "E.lag.quarter", time.withinQuarter());
            putNumber(refs, "E.lag.longer", time.longer());
        }
        if (time.shortN() > 0) {
            putNumber(refs, "E.len.short.n", time.shortN());
            putNumber(refs, "E.len.short.days", time.shortDays());
        }
        if (time.mediumN() > 0) {
            putNumber(refs, "E.len.medium.n", time.mediumN());
            putNumber(refs, "E.len.medium.days", time.mediumDays());
        }
        if (time.longN() > 0) {
            putNumber(refs, "E.len.long.n", time.longN());
            putNumber(refs, "E.len.long.days", time.longDays());
        }
        if (time.speedSamples() > 0) {
            putNumber(refs, "E.speed.hoursPer10k", time.hoursPer10k());
        }
        for (TimeDerivedFeatures.Batch batch : time.batches()) {
            putNumber(refs, "E.batch." + batch.month() + ".n", batch.total());
            putNumber(refs, "E.batch." + batch.month() + ".fin", batch.finished());
            putNumber(refs, "E.batch." + batch.month() + ".rate", batch.rate());
        }
        if (time.cadenceMedianGap() > 0 || time.multiFinishDays() > 0) {
            putNumber(refs, "E.cadence.medianGap", time.cadenceMedianGap());
            putNumber(refs, "E.cadence.maxGap", time.cadenceMaxGap());
            putNumber(refs, "E.cadence.multiFinishDays", time.multiFinishDays());
        }
        if (time.hourTotal() > 0) {
            putNumber(refs, "E.hour.top1", time.top1Share());
            putNumber(refs, "E.hour.top3", time.top3Share());
            putNumber(refs, "E.hour.morning", time.morningShare());
            putNumber(refs, "E.hour.afternoon", time.afternoonShare());
            putNumber(refs, "E.hour.evening", time.eveningShare());
            putNumber(refs, "E.hour.lateNight", time.lateNightShare());
        }
        if (time.staleSamples() > 0) {
            putNumber(refs, "E.stale.medianDays", time.staleMedianDays());
            putNumber(refs, "E.stale.over90", time.staleOver90());
            putNumber(refs, "E.stale.over180", time.staleOver180());
        }
        TimeDerivedFeatures.ShelfAge age = time.shelfAge();
        if (age.samples() > 0) {
            putNumber(refs, "E.age.medianDays", age.medianAgeDays());
            putNumber(refs, "E.age.oldestDays", age.oldestDays());
            putNumber(refs, "E.age.months", age.months());
            putNumber(refs, "E.age.last90", age.last90());
            putNumber(refs, "E.age.last30", age.last30());
        }
        TimeDerivedFeatures.FinishWindow window = time.finishWindow();
        if (window.samples() > 0) {
            putNumber(refs, "E.finish.spanDays", window.spanDays());
            putNumber(refs, "E.finish.top3Share", window.top3Share());
            putNumber(refs, "E.finish.last180", window.last180());
            putNumber(refs, "E.finish.medianAgoDays", window.medianAgoDays());
        }
        TimeDerivedFeatures.Recency recency = time.recency();
        if (recency.samples() > 0) {
            putNumber(refs, "E.recency.medianAgoDays", recency.medianAgoDays());
            putNumber(refs, "E.recency.last30", recency.last30());
        }
        TimeDerivedFeatures.Pace pace = time.pace();
        if (pace.avgMinutes() > 0 && time.hoursPer10k() > 0) {
            putNumber(refs, "E.pace.avgMinutes", pace.avgMinutes());
            putNumber(refs, "E.pace.hoursPer10k", time.hoursPer10k());
            putNumber(refs, "E.pace.daysFor200k", pace.daysFor200k());
        }
    }

    /**
     * 「标记读完」与「真实阅读」的引用键，和事实包 F 段一一对应。
     * 没有这组键，模型写对了判断也会因为数字找不到出处被整段丢掉。
     */
    private static void registerBackfillRefs(Map<String, FactValue> refs, List<ShelfItem> shelf,
                                             Map<String, BookMeta> metaMap,
                                             TimeDerivedFeatures.Result time) {
        List<ShelfItem> finished = shelf.stream()
                .filter(s -> Boolean.TRUE.equals(s.getEverFinished())).toList();
        if (finished.isEmpty()) {
            return;
        }
        List<ShelfItem> noRecord = finished.stream()
                .filter(s -> nz(s.getReadTimeSeconds()) <= 0).toList();
        if (noRecord.isEmpty()) {
            return;
        }
        putNumber(refs, "F.finishedWithRecord", finished.size() - noRecord.size());
        putNumber(refs, "F.finishedNoRecord", noRecord.size());

        Map<YearMonth, Integer> addByMonth = new TreeMap<>();
        for (ShelfItem item : shelf) {
            if (item.getShelfRefAt() != null) {
                addByMonth.merge(YearMonth.from(item.getShelfRefAt()), 1, Integer::sum);
            }
        }
        YearMonth firstBatch = null;
        for (Map.Entry<YearMonth, Integer> entry : addByMonth.entrySet()) {
            if (entry.getValue() >= 3) {
                firstBatch = entry.getKey();
                break;
            }
        }
        if (firstBatch != null) {
            YearMonth from = firstBatch;
            long inWindow = noRecord.stream()
                    .filter(s -> s.getFinishAt() != null)
                    .filter(s -> {
                        YearMonth month = YearMonth.from(s.getFinishAt());
                        return !month.isBefore(from) && !month.isAfter(from.plusMonths(1));
                    })
                    .count();
            refs.put("F.firstBatchMonth", new FactValue(Kind.MONTH, firstBatch.toString()));
            putNumber(refs, "F.firstBatchCount", addByMonth.get(firstBatch));
            putNumber(refs, "F.windowNoRecord", inWindow);
        }

        if (time.hoursPer10k() > 0) {
            List<Integer> wordCounts = noRecord.stream()
                    .map(s -> metaMap.get(s.getBookId()))
                    .filter(meta -> meta != null && meta.getWordCount() != null && meta.getWordCount() > 0)
                    .map(BookMeta::getWordCount)
                    .sorted()
                    .toList();
            if (!wordCounts.isEmpty()) {
                int words = wordCounts.get(wordCounts.size() / 2);
                putNumber(refs, "F.estimateWords", Math.round(words / 10_000.0));
                putNumber(refs, "F.estimateHours", round1(words / 10_000.0 * time.hoursPer10k()));
            }
        }
    }

    private static void putNumber(Map<String, FactValue> refs, String key, Number value) {
        String display = value instanceof Double || value instanceof Float
                ? formatDecimal(((Number) value).doubleValue())
                : String.valueOf(value.longValue());
        refs.put(key, new FactValue(Kind.NUMBER, display));
    }

    private static String buildCatalog(Map<String, FactValue> refs) {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, FactValue> entry : refs.entrySet()) {
            sb.append(entry.getKey()).append('=').append(entry.getValue().display()).append('\n');
        }
        return sb.toString();
    }

    private static List<MonthFact> monthFacts(List<ShelfItem> shelf, Map<String, Book> bookMap, boolean byShelf) {
        Map<YearMonth, List<String>> grouped = new LinkedHashMap<>();
        for (ShelfItem item : shelf) {
            LocalDateTime time = byShelf ? item.getShelfRefAt() : item.getFinishAt();
            if (time == null) {
                continue;
            }
            grouped.computeIfAbsent(YearMonth.from(time), k -> new ArrayList<>())
                    .add(FactPackService.shortTitleOf(item, bookMap));
        }
        return grouped.entrySet().stream()
                .sorted(Comparator.comparingInt((Map.Entry<YearMonth, List<String>> e) -> e.getValue().size())
                        .reversed())
                .limit(TOP_MONTHS)
                .map(e -> new MonthFact(e.getKey().toString(), e.getValue().size(), e.getValue()))
                .toList();
    }

    private static boolean isAnthology(BookMeta meta, BookFeature feature) {
        if (feature != null && feature.getLengthType() != null && !feature.getLengthType().isBlank()) {
            return "短篇集".equals(feature.getLengthType());
        }
        return meta != null && Boolean.TRUE.equals(meta.getIsAnthology());
    }

    private static String formatDecimal(double value) {
        if (Math.abs(value - Math.rint(value)) < 0.0001) {
            return String.valueOf((long) Math.rint(value));
        }
        return String.format("%.1f", value);
    }

    private static double round1(double value) {
        return Math.round(value * 10) / 10.0;
    }

    private static int nz(Integer value) {
        return value == null ? 0 : value;
    }
}
