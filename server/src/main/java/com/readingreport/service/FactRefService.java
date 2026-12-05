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
                    new FactValue(Kind.NUMBER, formatDecimal(hour.percent())));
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

        String catalog = buildCatalog(refs);
        return new FactIndex(refs, catalog, shelf.size(), readCount, finishedCount, unopened,
                totalSeconds, readDays, avgMinutes, listenSeconds, noteCount, bookmarkCount,
                books, hours, batchMonths, finishMonths, authors, longStay, shortStay, versions);
    }

    /** 按章给引用清单：只暴露本章事实包覆盖到的字段，减少无效引用和提示词体积 */
    public String catalogFor(FactIndex index, String chapterKey) {
        Set<String> prefixes = switch (chapterKey) {
            case "overview" -> Set.of("A.");
            case "clock" -> Set.of("A.", "B.");
            case "timeline" -> Set.of("A.", "D.");
            case "shelf", "preference", "recommend", "closing" -> Set.of("A.", "C.", "D.");
            default -> Set.of("A.", "B.", "C.", "D.");
        };
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, FactValue> entry : index.refs().entrySet()) {
            if (prefixes.stream().anyMatch(entry.getKey()::startsWith)) {
                sb.append(entry.getKey()).append('=').append(entry.getValue().display()).append('\n');
            }
        }
        return sb.toString();
    }

    public FilterResult filter(FactIndex index, List<Observation> observations) {
        List<Observation> kept = new ArrayList<>();
        List<DroppedObservation> dropped = new ArrayList<>();
        if (observations != null) {
            for (Observation observation : observations) {
                if (observation == null || observation.text() == null || observation.text().isBlank()) {
                    continue;
                }
                String text = observation.text().trim();
                String ref = observation.factRef() == null ? "" : observation.factRef().trim();
                if (ref.isEmpty()) {
                    dropped.add(new DroppedObservation(text, "", "缺少 factRef"));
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
            return text.contains(year + "年" + m + "月")
                    || text.contains(year + "-" + m)
                    || text.contains(year + "/" + m)
                    || text.contains(year + "." + m);
        } catch (RuntimeException e) {
            return text.contains(display);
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
