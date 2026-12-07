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
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 把数据库里的行为数据与书籍内容事实拼成一段给模型看的纯文本。
 * 只做事实陈述，不做任何结论；结论交给模型，这样方便对比加内容前后的输出差异。
 */
@Service
public class FactPackService {

    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("yyyy-MM-dd");
    private static final String PERIOD_OVERALL = "overall";
    private static final int MAX_PACK_CHARS = 30_000;

    private final ShelfItemMapper shelfItemMapper;
    private final BookMapper bookMapper;
    private final BookMetaMapper bookMetaMapper;
    private final BookFeatureMapper bookFeatureMapper;
    private final ReadStatMapper readStatMapper;
    private final PreferTimeMapper preferTimeMapper;

    public FactPackService(ShelfItemMapper shelfItemMapper,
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

    public record FactPack(String text, int bookCount, int charCount) {
    }

    public record PackSet(FactPack full, Map<String, FactPack> byChapter) {
    }

    /** 偏好章最多展开的读完书数量：书给多了模型会铺书单，压在这个数以内更容易写透 */
    public static final int PREFERENCE_FOCUS_BOOKS = 8;

    public record FocusBook(String title, String category, int readSeconds) {
    }

    /**
     * 偏好章的代表书取样：按类别最多取 2 本，先保证题材覆盖，再按时长补足。
     * 只有进入这份清单的书才会出现在偏好章事实包里。
     */
    public static Set<String> focusKeys(List<FocusBook> books, int limit) {
        Map<String, FocusBook> unique = new LinkedHashMap<>();
        for (FocusBook book : books) {
            String key = normalizeTitle(book.title());
            if (!key.isEmpty()) {
                unique.putIfAbsent(key, book);
            }
        }
        List<FocusBook> ordered = new ArrayList<>(unique.values());
        ordered.sort(Comparator.comparingInt(FocusBook::readSeconds).reversed());
        Set<String> keys = new LinkedHashSet<>();
        Map<String, Integer> perCategory = new HashMap<>();
        for (FocusBook book : ordered) {
            String category = book.category() == null || book.category().isBlank() ? "未分类" : book.category();
            if (perCategory.getOrDefault(category, 0) >= 2) {
                continue;
            }
            keys.add(normalizeTitle(book.title()));
            perCategory.merge(category, 1, Integer::sum);
            if (keys.size() >= limit) {
                return keys;
            }
        }
        for (FocusBook book : ordered) {
            if (keys.size() >= limit) {
                break;
            }
            keys.add(normalizeTitle(book.title()));
        }
        return keys;
    }

    private record PackContext(List<ShelfItem> shelf, List<ShelfItem> ordered,
                               Map<String, Book> bookMap, Map<String, BookMeta> metaMap,
                               Map<String, BookFeature> featureMap, ReadStat overall,
                               List<PreferTime> hours, TimeDerivedFeatures.Result time) {
    }

    public FactPack build(long userId, int maxBooks) {
        return build(userId, maxBooks, true);
    }

    public FactPack build(long userId, int maxBooks, boolean includeBooks) {
        PackContext ctx = loadContext(userId, maxBooks);
        StringBuilder sb = new StringBuilder();
        appendGlobal(sb, ctx.shelf(), ctx.overall());
        appendBackfill(sb, ctx.shelf(), ctx.metaMap(), ctx.time().hoursPer10k());
        appendHours(sb, ctx.hours());
        if (includeBooks) {
            appendBooks(sb, ctx.ordered(), ctx.bookMap(), ctx.metaMap(), ctx.featureMap());
            appendTimeline(sb, ctx.shelf(), ctx.bookMap());
        }
        appendNotes(sb);
        return finish(sb, ctx.ordered().size());
    }

    /** 一次查库，同时产出完整事实包和按章裁剪的事实包，避免逐章重复加载。 */
    public PackSet buildPackSet(long userId, int maxBooks, List<String> chapterKeys) {
        PackContext ctx = loadContext(userId, maxBooks);
        StringBuilder full = new StringBuilder();
        appendGlobal(full, ctx.shelf(), ctx.overall());
        appendBackfill(full, ctx.shelf(), ctx.metaMap(), ctx.time().hoursPer10k());
        appendHours(full, ctx.hours());
        appendBooks(full, ctx.ordered(), ctx.bookMap(), ctx.metaMap(), ctx.featureMap());
        appendTimeline(full, ctx.shelf(), ctx.bookMap());
        appendNotes(full);

        Map<String, FactPack> byChapter = new LinkedHashMap<>();
        for (String key : chapterKeys) {
            byChapter.put(key, renderChapter(ctx, key));
        }
        // 完整事实包不截断，dataHash 依赖它判断数据是否变化；截断会漏掉书架尾部书籍的变更
        String fullText = full.toString();
        return new PackSet(new FactPack(fullText, ctx.ordered().size(), fullText.length()), byChapter);
    }

    private PackContext loadContext(long userId, int maxBooks) {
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
        List<PreferTime> hours = preferTimeMapper.selectList(new LambdaQueryWrapper<PreferTime>()
                .eq(PreferTime::getUserId, userId)
                .eq(PreferTime::getPeriodType, PERIOD_OVERALL)
                .orderByAsc(PreferTime::getHourIndex));

        List<ShelfItem> ordered = new ArrayList<>(shelf);
        ordered.sort(Comparator
                .comparingInt(FactPackService::statusWeight)
                .thenComparing(Comparator.comparingInt((ShelfItem s) -> nz(s.getReadTimeSeconds())).reversed()));
        if (maxBooks > 0 && ordered.size() > maxBooks) {
            // 读完的书排在前面，直接截断会把未读书籍全部切掉，导致书架章和推荐章没有素材
            List<ShelfItem> read = ordered.stream().filter(s -> Boolean.TRUE.equals(s.getEverRead())).toList();
            List<ShelfItem> unread = ordered.stream().filter(s -> !Boolean.TRUE.equals(s.getEverRead())).toList();
            int unreadCap = Math.min(unread.size(), Math.max(1, maxBooks / 3));
            int readCap = Math.min(read.size(), maxBooks - unreadCap);
            // 某一类数量不足时，把剩余名额还给另一类，避免事实包白留空位
            int spare = maxBooks - readCap - unreadCap;
            if (spare > 0) {
                readCap = Math.min(read.size(), readCap + spare);
                unreadCap = Math.min(unread.size(), maxBooks - readCap);
            }
            List<ShelfItem> kept = new ArrayList<>(read.subList(0, readCap));
            kept.addAll(unread.subList(0, unreadCap));
            kept.sort(Comparator
                    .comparingInt(FactPackService::statusWeight)
                    .thenComparing(Comparator.comparingInt((ShelfItem s) -> nz(s.getReadTimeSeconds())).reversed()));
            ordered = kept;
        }
        return new PackContext(shelf, ordered, bookMap, metaMap, featureMap, overall, hours,
                TimeDerivedFeatures.compute(shelf, metaMap, hours, overall));
    }

    /**
     * 每章只拿到本章需要的事实：全局统计只给总览章，时段只给时间点章，书架分层只给后三章。
     * 这样模型看不到别的章节的数字，从源头上减少跨章复述同一组统计。
     */
    private FactPack renderChapter(PackContext ctx, String chapterKey) {
        StringBuilder sb = new StringBuilder();
        switch (chapterKey) {
            case "overview" -> {
                appendGlobal(sb, ctx.shelf(), ctx.overall());
                appendBackfill(sb, ctx.shelf(), ctx.metaMap(), ctx.time().hoursPer10k());
                appendShelfAge(sb, ctx.time());
            }
            case "outline" -> {
                appendGlobal(sb, ctx.shelf(), ctx.overall());
                appendBackfill(sb, ctx.shelf(), ctx.metaMap(), ctx.time().hoursPer10k());
                appendTimeCore(sb, ctx.time());
                appendTasteProfile(sb, readBooks(ctx.ordered()), ctx.featureMap());
                appendFeatureDigest(sb, finishedBooks(ctx.ordered()), ctx.bookMap(), ctx.featureMap());
                appendBookIndex(sb, ctx.ordered(), ctx.bookMap());
                appendTimeline(sb, ctx.shelf(), ctx.bookMap());
            }
            case "preference" -> {
                appendFinishedOnly(sb, ctx.shelf());
                appendBackfillNote(sb, ctx.shelf());
                appendFinishWindow(sb, ctx.time());
                appendFinishedCategoryCounts(sb, ctx.ordered(), ctx.bookMap());
                // 偏好章只谈读完的书，且只给按类别取样后的代表书，避免模型把 19 本读完的书整体铺开
                List<ShelfItem> finished = dedupeByTitle(finishedBooks(ctx.ordered()), ctx.bookMap());
                Set<String> focus = focusKeys(finished.stream()
                        .map(s -> new FocusBook(titleOf(s, ctx.bookMap()), categoryOf(s, ctx.bookMap()),
                                nz(s.getReadTimeSeconds())))
                        .toList(), PREFERENCE_FOCUS_BOOKS);
                appendBooks(sb, finished.stream()
                                .filter(s -> focus.contains(normalizeTitle(titleOf(s, ctx.bookMap()))))
                                .toList(),
                        ctx.bookMap(), ctx.metaMap(), ctx.featureMap());
            }
            case "timeline" -> {
                appendBookIndex(sb, ctx.ordered(), ctx.bookMap());
                appendTimeline(sb, ctx.shelf(), ctx.bookMap());
                appendBackfill(sb, ctx.shelf(), ctx.metaMap(), ctx.time().hoursPer10k());
                appendTimeCore(sb, ctx.time());
            }
            case "clock" -> {
                appendGlobalTime(sb, ctx.shelf(), ctx.overall());
                appendHours(sb, ctx.hours());
                appendHourConcentration(sb, ctx.time());
            }
            case "shelf" -> {
                appendUnopenedOnly(sb, ctx.shelf());
                appendBooks(sb, unopenedBooks(ctx.ordered()), ctx.bookMap(), ctx.metaMap(), ctx.featureMap());
                appendShelfLayers(sb, ctx.shelf(), ctx.bookMap());
                appendRecency(sb, ctx.time());
                appendAbandonPoints(sb, ctx.shelf());
            }
            case "recommend" -> {
                // 候选主要是未读书籍，给完整内容细节；已读书籍只给不带书名的口味画像，避免推荐章复述偏好章的书
                appendBooks(sb, unopenedBooks(ctx.ordered()), ctx.bookMap(), ctx.metaMap(), ctx.featureMap());
                appendTasteProfile(sb, readBooks(ctx.ordered()), ctx.featureMap());
                appendShelfLayers(sb, ctx.shelf(), ctx.bookMap());
                appendPace(sb, ctx.time());
            }
            case "closing" -> {
                // 收尾章只对未读完的书给动作；书架分层属于书架章，这里不再重复
                appendBookIndex(sb, notFinishedBooks(ctx.ordered()), ctx.bookMap());
                appendStale(sb, ctx.time());
                appendAbandonPoints(sb, ctx.shelf());
            }
            default -> {
                appendBooks(sb, ctx.ordered(), ctx.bookMap(), ctx.metaMap(), ctx.featureMap());
                appendTimeline(sb, ctx.shelf(), ctx.bookMap());
            }
        }
        appendNotes(sb);
        return finish(sb, ctx.ordered().size());
    }

    private static List<ShelfItem> readBooks(List<ShelfItem> items) {
        return items.stream().filter(item -> Boolean.TRUE.equals(item.getEverRead())).toList();
    }

    private static List<ShelfItem> unopenedBooks(List<ShelfItem> items) {
        return items.stream().filter(item -> !Boolean.TRUE.equals(item.getEverRead())).toList();
    }

    /** 偏好章只给读完的书，未读完的书由收尾章负责，避免同一本书跨章重复展开 */
    private static List<ShelfItem> finishedBooks(List<ShelfItem> items) {
        return items.stream().filter(item -> Boolean.TRUE.equals(item.getEverFinished())).toList();
    }

    /** 收尾章只对还没读完的书给动作，避免拿已读完的书反复做对比 */
    private static List<ShelfItem> notFinishedBooks(List<ShelfItem> items) {
        return items.stream().filter(item -> !Boolean.TRUE.equals(item.getEverFinished())).toList();
    }

    /** 同一本书的多个版本只保留阅读时长最长的一条，避免偏好章反复围绕版本数量展开 */
    private static List<ShelfItem> dedupeByTitle(List<ShelfItem> items, Map<String, Book> bookMap) {
        Map<String, ShelfItem> best = new LinkedHashMap<>();
        List<ShelfItem> extras = new ArrayList<>();
        for (ShelfItem item : items) {
            String key = normalizeTitle(titleOf(item, bookMap));
            if (key.isEmpty()) {
                extras.add(item);
                continue;
            }
            ShelfItem prev = best.get(key);
            if (prev == null || nz(item.getReadTimeSeconds()) > nz(prev.getReadTimeSeconds())) {
                best.put(key, item);
            }
        }
        List<ShelfItem> result = new ArrayList<>(best.values());
        result.addAll(extras);
        return result;
    }

    private static FactPack finish(StringBuilder sb, int bookCount) {
        String text = sb.toString();
        if (text.length() > MAX_PACK_CHARS) {
            text = text.substring(0, MAX_PACK_CHARS) + "\n【事实包已按长度截断】\n";
        }
        return new FactPack(text, bookCount, text.length());
    }

    private void appendGlobal(StringBuilder sb, List<ShelfItem> shelf, ReadStat overall) {
        long totalSeconds = overall != null && overall.getTotalReadTime() != null
                ? overall.getTotalReadTime()
                : shelf.stream().mapToLong(s -> nz(s.getReadTimeSeconds())).sum();
        int listenSeconds = overall != null && overall.getListenTime() != null ? overall.getListenTime() : 0;
        int notes = shelf.stream().mapToInt(s -> nz(s.getNoteCount())).sum();
        int marks = shelf.stream().mapToInt(s -> nz(s.getBookmarkCount())).sum();

        long readCount = shelf.stream().filter(s -> Boolean.TRUE.equals(s.getEverRead())).count();
        long finishedCount = shelf.stream().filter(s -> Boolean.TRUE.equals(s.getEverFinished())).count();
        long finishedWithRecord = shelf.stream()
                .filter(s -> Boolean.TRUE.equals(s.getEverFinished()) && nz(s.getReadTimeSeconds()) > 0)
                .count();
        long unopened = shelf.size() - readCount;
        long reading = readCount - finishedCount;

        sb.append("【A. 全局统计】\n");
        sb.append("书架共 ").append(shelf.size()).append(" 本；读过 ").append(readCount)
                .append(" 本，其中读完 ").append(finishedCount).append(" 本（有阅读时长记录 ")
                .append(finishedWithRecord).append(" 本、没有任何阅读记录 ")
                .append(finishedCount - finishedWithRecord).append(" 本）、读到一半 ").append(reading)
                .append(" 本；加入书架但从未打开 ").append(unopened).append(" 本。\n");
        sb.append("累计阅读 ").append(formatHours(totalSeconds))
                .append("；听书 ").append(formatHours(listenSeconds)).append("。\n");
        sb.append("写下笔记 ").append(notes).append(" 条、书签 ").append(marks).append(" 个。\n\n");
    }

    /** 只给时长口径，给阅读时间点章用，避免它顺手复述书架规模和读完数 */
    private void appendGlobalTime(StringBuilder sb, List<ShelfItem> shelf, ReadStat overall) {
        long totalSeconds = overall != null && overall.getTotalReadTime() != null
                ? overall.getTotalReadTime()
                : shelf.stream().mapToLong(s -> nz(s.getReadTimeSeconds())).sum();
        int readDays = overall != null && overall.getReadDays() != null ? overall.getReadDays() : 0;

        sb.append("【A. 阅读节奏】\n");
        sb.append("有阅读记录 ").append(readDays).append(" 天，日均 ")
                .append(readDays > 0 ? formatMinutes(totalSeconds / readDays) : "未知").append("。\n\n");
    }

    /** 只给读完本数，给偏好章做样本量的铺垫 */
    private void appendFinishedOnly(StringBuilder sb, List<ShelfItem> shelf) {
        long finishedCount = shelf.stream().filter(s -> Boolean.TRUE.equals(s.getEverFinished())).count();
        sb.append("【A. 全局统计】\n已读完 ").append(finishedCount).append(" 本。\n\n");
    }

    /** 偏好章只提醒一句哪些「读完」没有阅读记录，不展开时间口径，避免越界讲时间线 */
    private void appendBackfillNote(StringBuilder sb, List<ShelfItem> shelf) {
        List<ShelfItem> finished = shelf.stream()
                .filter(s -> Boolean.TRUE.equals(s.getEverFinished())).toList();
        if (finished.isEmpty()) {
            return;
        }
        long noRecord = finished.stream().filter(s -> nz(s.getReadTimeSeconds()) <= 0).count();
        if (noRecord == 0) {
            return;
        }
        sb.append("【F. 标记读完与真实阅读】\n读完的 ").append(finished.size())
                .append(" 本里，有阅读时长记录的 ").append(finished.size() - noRecord)
                .append(" 本，没有任何阅读记录的 ").append(noRecord)
                .append(" 本；后者只能当作标记读完，不能当作真实阅读的证据。\n\n");
    }

    /**
     * 区分「在这个 App 里真的读完」和「把以前看过的书标成读完」。
     * 读完却没有任何阅读记录的书，多半是建号时批量搬进来的，当成近期阅读会得出完全错误的判断。
     */
    private void appendBackfill(StringBuilder sb, List<ShelfItem> shelf,
                                Map<String, BookMeta> metaMap, double hoursPer10k) {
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
        sb.append("【F. 标记读完与真实阅读】\n");
        sb.append("读完的 ").append(finished.size()).append(" 本里，有阅读时长记录的 ")
                .append(finished.size() - noRecord.size()).append(" 本，没有任何阅读记录的 ")
                .append(noRecord.size()).append(" 本。\n");

        Map<YearMonth, Integer> addByMonth = new TreeMap<>();
        for (ShelfItem item : shelf) {
            if (item.getShelfRefAt() != null) {
                addByMonth.merge(YearMonth.from(item.getShelfRefAt()), 1, Integer::sum);
            }
        }
        YearMonth firstBatch = addByMonth.entrySet().stream()
                .filter(e -> e.getValue() >= 3)
                .map(Map.Entry::getKey)
                .findFirst().orElse(null);
        if (firstBatch != null) {
            YearMonth next = firstBatch.plusMonths(1);
            List<ShelfItem> inWindow = noRecord.stream()
                    .filter(s -> s.getFinishAt() != null)
                    .filter(s -> {
                        YearMonth month = YearMonth.from(s.getFinishAt());
                        return !month.isBefore(firstBatch) && !month.isAfter(next);
                    })
                    .toList();
            sb.append("最早一批集中入架是 ").append(firstBatch).append("（当月加入 ")
                    .append(addByMonth.get(firstBatch)).append(" 本）；")
                    .append(firstBatch).append(" 到 ").append(next)
                    .append(" 之间标成读完、却没有任何阅读记录的有 ").append(inWindow.size()).append(" 本。\n");
        }

        if (hoursPer10k > 0) {
            List<Integer> wordCounts = noRecord.stream()
                    .map(s -> metaMap.get(s.getBookId()))
                    .filter(meta -> meta != null && meta.getWordCount() != null && meta.getWordCount() > 0)
                    .map(BookMeta::getWordCount)
                    .sorted()
                    .toList();
            if (!wordCounts.isEmpty()) {
                int words = wordCounts.get(wordCounts.size() / 2);
                double hours = words / 10_000.0 * hoursPer10k;
                sb.append("按你平时每万字约 ").append(formatDecimal(hoursPer10k))
                        .append(" 小时的速度，一本 ").append(Math.round(words / 10_000.0))
                        .append(" 万字的书要读 ").append(formatDecimal(hours))
                        .append(" 小时左右，但记录里一分钟都没有。\n");
            }
        }
        sb.append("这类「读完」更可能是建号时把以前看过的书一次性标成读完，不是在这个 App 里读的。")
                .append("正文可以把它们当作阅读史的起点，但不能写成最近读完、重读或又读了一遍。\n\n");
    }

    /** 大纲阶段需要看到读完的书在写什么，才定得出骨架；每本只给一行特征，不展开简介 */
    private void appendFeatureDigest(StringBuilder sb, List<ShelfItem> books,
                                     Map<String, Book> bookMap, Map<String, BookFeature> featureMap) {
        List<String> lines = new ArrayList<>();
        for (ShelfItem item : books) {
            BookFeature feature = featureMap.get(item.getBookId());
            if (feature == null) {
                continue;
            }
            List<String> parts = new ArrayList<>();
            if (notUnknown(feature.getPerspective())) {
                parts.add("视角 " + feature.getPerspective().trim());
            }
            List<String> themes = jsonList(feature.getThemes());
            if (!themes.isEmpty()) {
                parts.add("主题 " + String.join("、", themes.stream().limit(2).toList()));
            }
            List<String> motifs = jsonList(feature.getMotifTags());
            if (!motifs.isEmpty()) {
                parts.add("母题 " + String.join("、", motifs.stream().limit(2).toList()));
            }
            List<String> tone = splitTone(feature.getTone());
            if (!tone.isEmpty()) {
                parts.add("基调 " + String.join("、", tone.stream().limit(1).toList()));
            }
            if (parts.isEmpty()) {
                continue;
            }
            lines.add("- 《" + shortTitleOf(item, bookMap) + "》：" + String.join("；", parts));
            if (lines.size() >= 24) {
                break;
            }
        }
        if (lines.isEmpty()) {
            return;
        }
        sb.append("【C3. 读完书的内容特征（用于定骨架，正文不要逐本展开）】\n");
        for (String line : lines) {
            sb.append(line).append('\n');
        }
        sb.append('\n');
    }

    /** 偏好章的代表书只是抽样，这里补全量类别计数，避免模型把「清单里没有」当成「这一类没有读完的书」 */
    private void appendFinishedCategoryCounts(StringBuilder sb, List<ShelfItem> items,
                                              Map<String, Book> bookMap) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (ShelfItem item : items) {
            if (Boolean.TRUE.equals(item.getEverFinished())) {
                counts.merge(categoryOf(item, bookMap), 1, Integer::sum);
            }
        }
        if (counts.isEmpty()) {
            return;
        }
        sb.append("读完书籍的类别分布（全量计数，含重复版本）：");
        int i = 0;
        for (Map.Entry<String, Integer> entry : counts.entrySet()) {
            if (i++ > 0) {
                sb.append("、");
            }
            sb.append(entry.getKey()).append(' ').append(entry.getValue())
                    .append(" 本（factRef A.cat.").append(entry.getKey()).append("）");
        }
        sb.append("。\n");
        sb.append("下面的代表书清单只是按类别抽样，用于展开具体书目，不代表全部类别；")
                .append("判断某类有没有读完的书，以上面的全量计数为准，")
                .append("不要因为清单里缺了某类就写「某类没有位置」。\n\n");
    }

    /** 只给未打开本数，给书架分层章做分母 */
    private void appendUnopenedOnly(StringBuilder sb, List<ShelfItem> shelf) {
        long readCount = shelf.stream().filter(s -> Boolean.TRUE.equals(s.getEverRead())).count();
        sb.append("【A. 全局统计】\n加入书架但从未打开 ").append(shelf.size() - readCount).append(" 本。\n\n");
    }

    private void appendHours(StringBuilder sb, List<PreferTime> hours) {
        long total = hours.stream().mapToLong(h -> nz(h.getSeconds())).sum();
        if (total <= 0) {
            return;
        }
        List<PreferTime> top = new ArrayList<>(hours);
        top.sort(Comparator.comparingInt((PreferTime h) -> nz(h.getSeconds())).reversed());

        sb.append("【B. 阅读时段构成（北京时间，累计口径）】\n");
        sb.append("全天累计 ").append(formatHours(total)).append("（factRef A.totalHours）；各时段累计时长从多到少：\n");
        int shown = 0;
        for (PreferTime hour : top) {
            if (shown >= 8 || nz(hour.getSeconds()) <= 0) {
                break;
            }
            int h = nz(hour.getHourIndex());
            sb.append(String.format("%02d:00-%02d:00  %s（factRef B.hour.%02d）\n", h, (h + 1) % 24,
                    formatHours(nz(hour.getSeconds())), h));
            shown++;
        }
        sb.append('\n');
    }

    private void appendBooks(StringBuilder sb, List<ShelfItem> shelf,
                             Map<String, Book> bookMap, Map<String, BookMeta> metaMap,
                             Map<String, BookFeature> featureMap) {
        Map<String, List<ShelfItem>> byCategory = new LinkedHashMap<>();
        for (ShelfItem item : shelf) {
            Book book = bookMap.get(item.getBookId());
            String category = book != null && book.getCategory() != null && !book.getCategory().isBlank()
                    ? book.getCategory() : "未分类";
            byCategory.computeIfAbsent(category, k -> new ArrayList<>()).add(item);
        }

        sb.append("【C. 书籍清单与内容事实】\n");
        sb.append("按内容类别分组；组内顺序为读完 → 读到一半 → 未打开，再按阅读时长从多到少。\n");
        sb.append("每本附内容特征（视角/主题/母题/基调）；读完的书还会附一句划线摘录，用于书与书之间的对照；划线只挑最能支撑判断的一句引用，不要逐本罗列或整段照搬。\n");
        for (Map.Entry<String, List<ShelfItem>> entry : byCategory.entrySet()) {
            sb.append("\n## ").append(entry.getKey()).append("（").append(entry.getValue().size()).append(" 本）\n");
            int index = 1;
            for (ShelfItem item : entry.getValue()) {
                Book book = bookMap.get(item.getBookId());
                BookMeta meta = metaMap.get(item.getBookId());
                sb.append(index++).append(". ");
                appendBookLine(sb, item, book, meta, featureMap.get(item.getBookId()));
            }
        }
        sb.append('\n');
    }

    /** 紧凑索引：只给标题、作者、状态、类别，供不需要内容细节的章节引用书名 */
    private void appendBookIndex(StringBuilder sb, List<ShelfItem> shelf, Map<String, Book> bookMap) {
        sb.append("【C. 书籍索引】\n");
        sb.append("标题 / 作者 / 状态 / 类别，按读完 → 读到一半 → 未打开排序。\n");
        appendBookIndexLines(sb, shelf, bookMap);
        sb.append('\n');
    }

    private void appendBookIndexLines(StringBuilder sb, List<ShelfItem> shelf, Map<String, Book> bookMap) {
        for (ShelfItem item : shelf) {
            Book book = bookMap.get(item.getBookId());
            if (book == null || book.getTitle() == null) {
                continue;
            }
            String author = book.getAuthor() == null || book.getAuthor().isBlank()
                    ? "未知作者" : book.getAuthor().trim();
            String category = book.getCategory() == null || book.getCategory().isBlank()
                    ? "未分类" : book.getCategory();
            sb.append("《").append(cleanTitle(book.getTitle())).append("》— ").append(author)
                    .append(" / ").append(statusText(item))
                    .append(" / ").append(category)
                    .append(isImported(item) ? "（导入版）" : "").append('\n');
        }
    }

    /**
     * 推荐章的口味参照：只给主题、母题、语气、篇幅的方向，不带任何书名。
     * 这样模型仍然知道用户偏好什么，但不会把偏好章已经展开过的书再点名一遍。
     */
    private void appendTasteProfile(StringBuilder sb, List<ShelfItem> readBooks,
                                    Map<String, BookFeature> featureMap) {
        Map<String, Integer> themes = new LinkedHashMap<>();
        Map<String, Integer> motifs = new LinkedHashMap<>();
        Map<String, Integer> tones = new LinkedHashMap<>();
        Map<String, Integer> lengths = new LinkedHashMap<>();
        for (ShelfItem item : readBooks) {
            BookFeature feature = featureMap.get(item.getBookId());
            if (feature == null) {
                continue;
            }
            addAll(themes, jsonList(feature.getThemes()));
            addAll(motifs, jsonList(feature.getMotifTags()));
            addAll(tones, splitTone(feature.getTone()));
            if (feature.getLengthType() != null && !feature.getLengthType().isBlank()) {
                lengths.merge(feature.getLengthType().trim(), 1, Integer::sum);
            }
        }
        sb.append("【C2. 口味画像（只给方向，不点书名）】\n");
        appendTopLine(sb, "反复出现的主题", themes);
        appendTopLine(sb, "反复出现的母题", motifs);
        appendTopLine(sb, "偏好的语气", tones);
        appendTopLine(sb, "篇幅构成", lengths);
        sb.append("以上只用于判断新书是否合口味，正文不要引用这里的统计，也不要举例已读完的书名。\n\n");
    }

    private static void appendTopLine(StringBuilder sb, String label, Map<String, Integer> counts) {
        List<String> top = counts.entrySet().stream()
                .sorted(Map.Entry.<String, Integer>comparingByValue().reversed())
                .limit(6)
                .map(Map.Entry::getKey)
                .toList();
        if (!top.isEmpty()) {
            sb.append("- ").append(label).append('：').append(String.join("、", top)).append('\n');
        }
    }

    private static void addAll(Map<String, Integer> counts, List<String> values) {
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                counts.merge(value.trim(), 1, Integer::sum);
            }
        }
    }

    /** 从 {"mark":"...","intro":"..."} 这类 JSON 里取一个字符串字段，避免引入 Jackson 依赖 */
    private static String jsonField(String raw, String key) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        Matcher matcher = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"").matcher(raw);
        if (!matcher.find()) {
            return null;
        }
        return matcher.group(1)
                .replace("\\n", " ")
                .replace("\\\"", "\"")
                .replaceAll("\\s+", " ")
                .trim();
    }

    private static boolean notUnknown(String value) {
        return value != null && !value.isBlank() && !"未知".equals(value.trim());
    }

    /** themes / motif_tags 是 JSON 数组字符串，这里只取引号里的文本，不引入额外依赖 */
    private static List<String> jsonList(String raw) {
        List<String> values = new ArrayList<>();
        if (raw == null || raw.isBlank()) {
            return values;
        }
        Matcher matcher = Pattern.compile("\"([^\"]+)\"").matcher(raw);
        while (matcher.find()) {
            values.add(matcher.group(1));
        }
        return values;
    }

    private static List<String> splitTone(String raw) {
        List<String> values = new ArrayList<>();
        if (raw == null || raw.isBlank()) {
            return values;
        }
        for (String part : raw.split("[、,，/\\s]+")) {
            if (!part.isBlank()) {
                values.add(part);
            }
        }
        return values;
    }

    /**
     * 从事实包里剔除指定书名的书籍块和索引行。
     * 避让不能只靠提示词，模型看不到这些书，才不会换个角度再讲一遍。
     */
    public static String excludeBooks(String text, Collection<String> titles) {
        if (text == null || text.isBlank() || titles == null || titles.isEmpty()) {
            return text;
        }
        Set<String> keys = new HashSet<>();
        for (String title : titles) {
            String key = normalizeTitle(title);
            if (!key.isEmpty()) {
                keys.add(key);
            }
        }
        if (keys.isEmpty()) {
            return text;
        }
        StringBuilder out = new StringBuilder(text.length());
        boolean droppingBlock = false;
        for (String line : text.split("\n", -1)) {
            String trimmed = line.trim();
            if (trimmed.matches("^\\d+\\. 《[^》]+》.*")) {
                droppingBlock = mentionsAny(trimmed, keys);
            } else if (trimmed.startsWith("## ") || trimmed.startsWith("【")) {
                droppingBlock = false;
            }
            if (droppingBlock) {
                continue;
            }
            if (trimmed.startsWith("《") && mentionsAny(trimmed, keys)) {
                continue;
            }
            out.append(line).append('\n');
        }
        return out.toString();
    }

    private static boolean mentionsAny(String line, Set<String> keys) {
        Matcher matcher = Pattern.compile("《([^》]{1,40})》").matcher(line);
        while (matcher.find()) {
            String key = normalizeTitle(matcher.group(1));
            if (keys.contains(key)) {
                return true;
            }
        }
        return false;
    }

    private void appendBookLine(StringBuilder sb, ShelfItem item, Book book, BookMeta meta,
                                BookFeature feature) {
        String title = book != null && book.getTitle() != null ? cleanTitle(book.getTitle()) : "未知书名";
        String author = book != null && book.getAuthor() != null && !book.getAuthor().isBlank()
                ? book.getAuthor() : "未知作者";
        sb.append("《").append(title).append("》— ").append(author).append('\n');

        sb.append("   体量：");
        if (meta != null && meta.getWordCount() != null && meta.getWordCount() > 0) {
            sb.append(formatWords(meta.getWordCount())).append(" 字");
            if (meta.getChapterCount() != null && meta.getChapterCount() > 0) {
                sb.append(" / ").append(meta.getChapterCount()).append(" 章");
            }
            if (meta.getAvgChapterWords() != null && meta.getAvgChapterWords() > 0) {
                sb.append(" / 均章 ").append(formatWords(meta.getAvgChapterWords())).append(" 字");
            }
            if (isAnthology(meta, feature)) {
                sb.append(" / 短篇集");
            }
        } else {
            sb.append("内容信息未抓取");
        }
        if (meta != null && meta.getRating() != null) {
            sb.append(" / 评分 ").append(meta.getRating().stripTrailingZeros().toPlainString());
        }
        sb.append('\n');

        sb.append("   状态：");
        if (Boolean.TRUE.equals(item.getEverFinished())) {
            if (nz(item.getReadTimeSeconds()) > 0) {
                sb.append("已读完，累计阅读 ").append(formatHours(nz(item.getReadTimeSeconds())));
            } else {
                sb.append("已读完，但没有阅读记录（可能是把以前看过的书标成读完）");
            }
        } else if (Boolean.TRUE.equals(item.getEverRead())) {
            int progress = item.getReadingProgress() == null ? 0 : item.getReadingProgress();
            if (progress <= 0) {
                sb.append("打开过，进度停在 0%");
            } else {
                sb.append("读到 ").append(progress).append("%");
            }
            if (nz(item.getReadTimeSeconds()) > 0) {
                sb.append("，累计阅读 ").append(formatHours(nz(item.getReadTimeSeconds())));
            }
        } else {
            sb.append("收藏未读（从未打开）");
        }
        if (item.getLastReadAt() != null) {
            sb.append("，最近阅读 ").append(formatDate(item.getLastReadAt()));
        }
        if (item.getFinishAt() != null) {
            sb.append("，读完于 ").append(formatMonth(item.getFinishAt()));
        }
        sb.append('\n');

        if (feature != null) {
            List<String> parts = new ArrayList<>();
            if (notUnknown(feature.getPerspective())) {
                parts.add("视角 " + feature.getPerspective().trim());
            }
            List<String> themes = jsonList(feature.getThemes());
            if (!themes.isEmpty()) {
                parts.add("主题 " + String.join("、", themes.stream().limit(3).toList()));
            }
            List<String> motifs = jsonList(feature.getMotifTags());
            if (!motifs.isEmpty()) {
                parts.add("母题 " + String.join("、", motifs.stream().limit(3).toList()));
            }
            List<String> tone = splitTone(feature.getTone());
            if (!tone.isEmpty()) {
                parts.add("基调 " + String.join("、", tone.stream().limit(2).toList()));
            }
            if (!parts.isEmpty()) {
                sb.append("   内容：").append(String.join("；", parts)).append('\n');
            }
            String mark = jsonField(feature.getEvidence(), "mark");
            if (mark != null && !mark.isBlank()) {
                sb.append("   划线：").append(truncate(mark, 60)).append('\n');
            }
        }

        if (meta != null && meta.getIntro() != null && !meta.getIntro().isBlank()) {
            sb.append("   简介：").append(truncate(meta.getIntro().replaceAll("\\s+", " ").trim(), 200)).append('\n');
        }
    }

    /** 内容特征里的 length_type 是模型复核后的权威值，book_meta.is_anthology 只是规则初判，仅作兜底 */
    private boolean isAnthology(BookMeta meta, BookFeature feature) {
        if (feature != null && feature.getLengthType() != null && !feature.getLengthType().isBlank()) {
            return "短篇集".equals(feature.getLengthType());
        }
        return meta != null && Boolean.TRUE.equals(meta.getIsAnthology());
    }

    private void appendTimeline(StringBuilder sb, List<ShelfItem> shelf, Map<String, Book> bookMap) {
        sb.append("【D. 偏好时间线】\n");

        Map<YearMonth, List<ShelfItem>> byMonth = new TreeMap<>();
        for (ShelfItem item : shelf) {
            if (item.getShelfRefAt() != null) {
                byMonth.computeIfAbsent(YearMonth.from(item.getShelfRefAt()), k -> new ArrayList<>()).add(item);
            }
        }
        List<Map.Entry<YearMonth, List<ShelfItem>>> batches = new ArrayList<>(byMonth.entrySet());
        batches.sort(Comparator.comparingInt(
                (Map.Entry<YearMonth, List<ShelfItem>> e) -> e.getValue().size()).reversed());

        sb.append("加入书架批次（按月统计，只列数量最多的 6 个月）：\n");
        int rest = 0;
        for (int i = 0; i < batches.size(); i++) {
            Map.Entry<YearMonth, List<ShelfItem>> entry = batches.get(i);
            if (i >= 6) {
                rest += entry.getValue().size();
                continue;
            }
            List<String> names = entry.getValue().stream()
                    .sorted(Comparator.comparing((ShelfItem s) -> !Boolean.TRUE.equals(s.getEverFinished())))
                    .limit(2)
                    .map(s -> "《" + shortTitleOf(s, bookMap) + "》")
                    .toList();
            sb.append("- ").append(entry.getKey()).append(" 加入 ").append(entry.getValue().size())
                    .append(" 本，如").append(String.join("", names)).append('\n');
        }
        if (rest > 0) {
            sb.append("- 其余月份合计 ").append(rest).append(" 本\n");
        }

        List<ShelfItem> finished = shelf.stream()
                .filter(s -> s.getFinishAt() != null)
                .sorted(Comparator.comparing(ShelfItem::getFinishAt))
                .toList();
        sb.append("\n读完时间线（共 ").append(finished.size()).append(" 本，按时间顺序）：\n");
        Map<YearMonth, List<String>> finishByMonth = new LinkedHashMap<>();
        for (ShelfItem item : finished) {
            finishByMonth.computeIfAbsent(YearMonth.from(item.getFinishAt()), k -> new ArrayList<>())
                    .add("《" + shortTitleOf(item, bookMap) + "》");
        }
        finishByMonth.forEach((month, names) -> {
            sb.append("- ").append(month).append("：").append(names.size()).append(" 本");
            if (!names.isEmpty()) {
                sb.append("，如").append(String.join("", names.subList(0, Math.min(2, names.size()))));
            }
            sb.append('\n');
        });

        Map<String, List<ShelfItem>> byTitle = new LinkedHashMap<>();
        for (ShelfItem item : shelf) {
            String key = normalizeTitle(titleOf(item, bookMap));
            if (!key.isEmpty()) {
                byTitle.computeIfAbsent(key, k -> new ArrayList<>()).add(item);
            }
        }
        List<Map.Entry<String, List<ShelfItem>>> versions = byTitle.entrySet().stream()
                .filter(e -> e.getValue().size() > 1)
                .toList();
        if (!versions.isEmpty()) {
            sb.append("\n同名多版本（同一本书收了多个版本）：\n");
            for (Map.Entry<String, List<ShelfItem>> entry : versions) {
                List<String> parts = new ArrayList<>();
                long traced = 0;
                List<ShelfItem> orderedVersions = entry.getValue().stream()
                        .sorted(Comparator.comparing(ShelfItem::getShelfRefAt,
                                Comparator.nullsLast(Comparator.naturalOrder())))
                        .toList();
                for (ShelfItem item : orderedVersions) {
                    StringBuilder part = new StringBuilder();
                    part.append(isImported(item) ? "导入版" : "商店版");
                    part.append("，加入 ").append(item.getShelfRefAt() == null ? "未知" : item.getShelfRefAt().toLocalDate());
                    part.append("，").append(statusText(item));
                    if (item.getFinishAt() != null) {
                        part.append("（读完于 ").append(item.getFinishAt().toLocalDate()).append("）");
                    }
                    boolean hasSeconds = nz(item.getReadTimeSeconds()) > 0;
                    boolean hasNotes = nz(item.getNoteCount()) > 0;
                    if (hasSeconds) {
                        traced++;
                        part.append("，有阅读时长");
                        if (hasNotes) {
                            part.append("和笔记");
                        }
                    } else if (hasNotes) {
                        part.append("，只有笔记、没有阅读时长");
                    } else {
                        part.append("，没有阅读记录");
                    }
                    parts.add(part.toString());
                }
                sb.append("- 《").append(entry.getKey()).append("》").append(entry.getValue().size())
                        .append(" 个版本：").append(String.join("；", parts));
                boolean anyImported = entry.getValue().stream().anyMatch(FactPackService::isImported);
                if (traced >= 2) {
                    sb.append("。→ 两版都有阅读时长，才可能是换版本二刷");
                } else if (traced == 1) {
                    sb.append(anyImported
                            ? "。→ 只有一版真正读过，另一版是导入的替代本，不能写成二刷"
                            : "。→ 只有一版真正读过，另一版只是换了版本或标成读完，不能写成二刷");
                } else {
                    sb.append("。→ 两版都没有阅读时长，不能写成读过两遍");
                }
                sb.append('\n');
            }
        }

        Map<String, List<ShelfItem>> byAuthor = new LinkedHashMap<>();
        for (ShelfItem item : shelf) {
            Book book = bookMap.get(item.getBookId());
            String author = book != null && book.getAuthor() != null ? book.getAuthor().trim() : "";
            if (!author.isEmpty()) {
                byAuthor.computeIfAbsent(author, k -> new ArrayList<>()).add(item);
            }
        }
        List<Map.Entry<String, List<ShelfItem>>> authors = byAuthor.entrySet().stream()
                .filter(e -> e.getValue().size() > 1)
                .sorted(Comparator.comparingInt(
                        (Map.Entry<String, List<ShelfItem>> e) -> e.getValue().size()).reversed())
                .limit(8)
                .toList();
        if (!authors.isEmpty()) {
            sb.append("\n重复作者（同一作者收了多本）：\n");
            for (Map.Entry<String, List<ShelfItem>> entry : authors) {
                List<String> parts = entry.getValue().stream()
                        .map(s -> "《" + shortTitleOf(s, bookMap) + "》" + statusText(s)
                                + (isImported(s) ? "（导入版）" : ""))
                        .toList();
                sb.append("- ").append(entry.getKey()).append("：").append(entry.getValue().size())
                        .append(" 本，").append(String.join("、", parts)).append('\n');
            }
        }
    }

    /** 书架分层单独成段，只给书架、推荐、收尾三章，时间线章不再重复这部分 */
    private void appendShelfLayers(StringBuilder sb, List<ShelfItem> shelf, Map<String, Book> bookMap) {
        LocalDate today = LocalDate.now();
        List<String> longStay = new ArrayList<>();
        List<String> shortStay = new ArrayList<>();
        for (ShelfItem item : shelf) {
            if (item.getShelfRefAt() == null || Boolean.TRUE.equals(item.getEverRead())) {
                continue;
            }
            long days = ChronoUnit.DAYS.between(item.getShelfRefAt().toLocalDate(), today);
            if (days > 350) {
                longStay.add("《" + shortTitleOf(item, bookMap) + "》");
            } else if (days <= 70) {
                shortStay.add("《" + shortTitleOf(item, bookMap) + "》");
            }
        }
        sb.append("【D. 书架分层（以今天为基准）】\n");
        sb.append("- 停留超过 350 天且从未打开：").append(longStay.size()).append(" 本");
        if (!longStay.isEmpty()) {
            sb.append("，如 ").append(String.join("", longStay.stream().limit(8).toList()));
        }
        sb.append('\n');
        sb.append("- 最近 70 天内加入且从未打开：").append(shortStay.size()).append(" 本");
        if (!shortStay.isEmpty()) {
            sb.append("，如 ").append(String.join("", shortStay.stream().limit(8).toList()));
        }
        sb.append("\n\n");
    }

    /** 时间派生特征只给时间线章：把时间戳换算成可推理的间隔、速度与完成率 */
    private void appendTimeCore(StringBuilder sb, TimeDerivedFeatures.Result time) {
        sb.append("【E. 时间派生特征（由加入、读完、最近阅读时间戳计算，不是接口原值）】\n");
        sb.append("引用纪律：下面每行常含同一组数据的多个分档或指标。正文只挑最能说明形态的那一个引用，")
                .append("其余分档不要报数，改用「其余几乎没有」「中间地带为零」「各档差别不大」这类定性说法；")
                .append("同一段不要既报分档又报一个概括值。\n");
        sb.append("白话口径：正文不要出现「中位」「间隔」「完成率」「占比」这些词，换成日常说法。")
                .append("例如「中位间隔 6 天」说成「大约每隔六天」，「中位 0 天」说成「基本都是当天」，")
                .append("「完成率 57%」说成「读掉了一半多」。\n");
        if (time.lagSamples() > 0) {
            sb.append("加入→读完：有完整起止时间的 ").append(time.lagSamples())
                    .append(" 本，中位 ").append(time.lagMedianDays()).append(" 天（factRef E.lag.median）。")
                    .append("当天读完 ").append(time.sameDay()).append(" 本（E.lag.sameDay），")
                    .append("1 到 7 天 ").append(time.withinWeek()).append(" 本（E.lag.week），")
                    .append("8 到 30 天 ").append(time.withinMonth()).append(" 本（E.lag.month），")
                    .append("31 到 90 天 ").append(time.withinQuarter()).append(" 本（E.lag.quarter），")
                    .append("超过 90 天 ").append(time.longer()).append(" 本（E.lag.longer）。")
                    .append("（五个分档只挑一个引用，其余不要逐个报数。）\n");
        }
        if (time.shortN() + time.mediumN() + time.longN() > 0) {
            sb.append("按书长看读完耗时：");
            if (time.shortN() > 0) {
                sb.append("15 万字以下 ").append(time.shortN()).append(" 本、中位 ")
                        .append(time.shortDays()).append(" 天（E.len.short.n / E.len.short.days）；");
            }
            if (time.mediumN() > 0) {
                sb.append("15 到 25 万字 ").append(time.mediumN()).append(" 本、中位 ")
                        .append(time.mediumDays()).append(" 天（E.len.medium.n / E.len.medium.days）；");
            }
            if (time.longN() > 0) {
                sb.append("25 万字以上 ").append(time.longN()).append(" 本、中位 ")
                        .append(time.longDays()).append(" 天（E.len.long.n / E.len.long.days）；");
            }
            if (sb.charAt(sb.length() - 1) == '；') {
                sb.setLength(sb.length() - 1);
                sb.append('。');
            }
            sb.append("（三档耗时接近时，正文写「不论篇幅长短」即可，不要逐档报本数。）\n");
        }
        if (time.speedSamples() > 0) {
            sb.append("阅读速度：").append(time.speedSamples())
                    .append(" 本同时有字数和阅读时长，每万字中位 ")
                    .append(formatDecimal(time.hoursPer10k())).append(" 小时（E.speed.hoursPer10k）。\n");
        }
        if (!time.batches().isEmpty()) {
            sb.append("加入批次完成率（当月加入 3 本及以上的批次，按加入量取前 6 个）：\n");
            sb.append("（每批只挑加入量或完成率其中一个引用，不要把加入、读完、完成率三个数一起写进一句；正文不要写「完成率」，说成「读掉了一半多」「一本没动」这类说法。）\n");
            for (TimeDerivedFeatures.Batch batch : time.batches()) {
                sb.append("- ").append(batch.month()).append(" 加入 ").append(batch.total())
                        .append(" 本、读完 ").append(batch.finished()).append(" 本、完成率 ")
                        .append(batch.rate()).append("%（E.batch.").append(batch.month()).append(".n / E.batch.")
                        .append(batch.month()).append(".fin / E.batch.").append(batch.month()).append(".rate）\n");
            }
        }
        if (time.cadenceMedianGap() > 0 || time.multiFinishDays() > 0) {
            sb.append("读完节奏：相邻两个读完日的中位间隔 ").append(time.cadenceMedianGap())
                    .append(" 天（E.cadence.medianGap），最长 ").append(time.cadenceMaxGap())
                    .append(" 天（E.cadence.maxGap），同一天读完 2 本及以上的有 ")
                    .append(time.multiFinishDays()).append(" 天（E.cadence.multiFinishDays）。")
                    .append("（三个指标只挑一个说，其余改成「偶尔」「极少」这类定性说法。）\n");
        }
        sb.append("以上都是派生值，正文引用时必须使用 factRef 对应的数字，不要自己重新计算。\n\n");
    }

    private void appendHourConcentration(StringBuilder sb, TimeDerivedFeatures.Result time) {
        if (time.hourTotal() <= 0) {
            return;
        }
        sb.append("【E. 时段集中度】\n");
        sb.append("最集中的 1 个小时占全天 ").append(formatPercent(time.top1Share()))
                .append("（E.hour.top1），最集中的 3 个小时合计 ").append(formatPercent(time.top3Share()))
                .append("（E.hour.top3）。这两个数只引用一个，另一个改成「其余时段更分散」这类说法；正文不要写「占比」，说成「占了大半」「只剩一成」这类日常说法。\n");
        sb.append("上午 6 到 12 点 ").append(formatPercent(time.morningShare()))
                .append("（E.hour.morning），下午 12 到 18 点 ").append(formatPercent(time.afternoonShare()))
                .append("（E.hour.afternoon），晚上 18 到 23 点 ").append(formatPercent(time.eveningShare()))
                .append("（E.hour.evening），深夜 23 到 6 点 ").append(formatPercent(time.lateNightShare()))
                .append("（E.hour.lateNight）。四段只挑一段或两段引用，其余用「几乎没有」「不多」概括，不要排成时段表。\n\n");
    }

    /** 收尾章需要知道没读完的书停了多久，才能给出具体的重新开始动作 */
    private void appendStale(StringBuilder sb, TimeDerivedFeatures.Result time) {
        if (time.staleSamples() <= 0) {
            return;
        }
        sb.append("【E. 未读完的书停了多久（以今天为基准）】\n");
        sb.append("打开过但没读完的书 ").append(time.staleSamples()).append(" 本，距最近一次阅读的中位天数 ")
                .append(time.staleMedianDays()).append(" 天（E.stale.medianDays）；超过 90 天没碰 ")
                .append(time.staleOver90()).append(" 本（E.stale.over90），超过 180 天 ")
                .append(time.staleOver180()).append(" 本（E.stale.over180）。")
                .append("（正文不要写「中位天数」，说成「大多两个多月没翻」；中位天数和两个「超过多少天」只挑一个引用，其余用「多数」「个别」概括。）\n\n");
    }

    /** 未读完的书停在哪个进度，用来看弃读是停在开头、中段还是临门一脚 */
    private void appendAbandonPoints(StringBuilder sb, List<ShelfItem> items) {
        List<ShelfItem> opened = items.stream()
                .filter(s -> Boolean.TRUE.equals(s.getEverRead()) && !Boolean.TRUE.equals(s.getEverFinished()))
                .toList();
        if (opened.isEmpty()) {
            return;
        }
        int zero = 0, early = 0, middle = 0, near = 0;
        for (ShelfItem item : opened) {
            int progress = item.getReadingProgress() == null ? 0 : item.getReadingProgress();
            if (progress <= 0) {
                zero++;
            } else if (progress <= 30) {
                early++;
            } else if (progress <= 90) {
                middle++;
            } else {
                near++;
            }
        }
        List<String> parts = new ArrayList<>();
        if (zero > 0) {
            parts.add("打开就停在开头 " + zero + " 本");
        }
        if (early > 0) {
            parts.add("读了三成以内 " + early + " 本");
        }
        if (middle > 0) {
            parts.add("读到中段 " + middle + " 本");
        }
        if (near > 0) {
            parts.add("只差临门一脚 " + near + " 本");
        }
        sb.append("【E. 未读完的书停在哪】\n");
        sb.append("打开过但没读完的书 ").append(opened.size()).append(" 本：")
                .append(String.join("，", parts)).append("。\n");
        sb.append("（这里只挑最有意味的一档写进正文，不要四档全报；重点说这说明了什么，")
                .append("比如很多书停在开头，说明选书时的冲动大过真正投入的时间。）\n\n");
    }

    /** 总览章：书架积累的时间跨度，用来判断收藏是长期行为还是短期集中 */
    private void appendShelfAge(StringBuilder sb, TimeDerivedFeatures.Result time) {
        TimeDerivedFeatures.ShelfAge age = time.shelfAge();
        if (age.samples() <= 0) {
            return;
        }
        sb.append("【E. 书架积累的时间特征】\n");
        sb.append("有加入时间的书 ").append(age.samples()).append(" 本，书龄中位 ")
                .append(age.medianAgeDays()).append(" 天（E.age.medianDays），最早的一本已经 ")
                .append(age.oldestDays()).append(" 天（E.age.oldestDays），跨度覆盖 ")
                .append(age.months()).append(" 个月（E.age.months）。\n");
        sb.append("最近 90 天加入 ").append(age.last90()).append(" 本（E.age.last90），最近 30 天加入 ")
                .append(age.last30()).append(" 本（E.age.last30）。\n");
        sb.append("这些只用来解释书架是慢慢积累还是短期集中收藏，不要单独罗列月份。")
                .append("（正文不要写「中位」，说成「大多放了快一年」这类说法。）\n\n");
    }

    /** 偏好章：读完行为的时间集中度，用来判断口味是长期稳定还是阶段性集中 */
    private void appendFinishWindow(StringBuilder sb, TimeDerivedFeatures.Result time) {
        TimeDerivedFeatures.FinishWindow window = time.finishWindow();
        if (window.samples() <= 0) {
            return;
        }
        sb.append("【E. 读完行为的时间集中度】\n");
        sb.append("有读完时间的书 ").append(window.samples()).append(" 本，最早到最晚跨 ")
                .append(window.spanDays()).append(" 天（E.finish.spanDays），读完月份最集中的 3 个月占 ")
                .append(formatPercent(window.top3Share())).append("（E.finish.top3Share）。\n");
        sb.append("最近 180 天读完 ").append(window.last180()).append(" 本（E.finish.last180），距最近一次读完中位 ")
                .append(window.medianAgoDays()).append(" 天（E.finish.medianAgoDays）。\n");
        sb.append("这些只用来判断口味是长期稳定还是阶段性集中，不要写成时间线叙事，也不要提加入时间。")
                .append("（正文不要写「中位」和「占比」，说成「大多集中在某几个月」「一半左右」这类说法。）\n\n");
    }

    /** 书架章：打开过书籍的时间新鲜度，用来区分「当前入口」和「理想自我」 */
    private void appendRecency(StringBuilder sb, TimeDerivedFeatures.Result time) {
        TimeDerivedFeatures.Recency recency = time.recency();
        if (recency.samples() <= 0) {
            return;
        }
        sb.append("【E. 打开过的时间新鲜度】\n");
        sb.append("打开过的书 ").append(recency.samples()).append(" 本，距最近一次阅读中位 ")
                .append(recency.medianAgoDays()).append(" 天（E.recency.medianAgoDays），最近 30 天打开过 ")
                .append(recency.last30()).append(" 本（E.recency.last30）。")
                .append("（中位天数和最近 30 天打开数只挑一个引用，另一个用「少数还在翻」这类说法概括。）\n");
        sb.append("这些只用来区分「当前还在读的入口」和「长期没打开的旧书」，不要复述读完时间。")
                .append("（正文不要写「中位」，说成「大多快一年没碰」这类说法；中位天数和最近 30 天打开数只挑一个引用。）\n\n");
    }

    /** 推荐章：按当前速度估算读完所需时间，判断推荐是否现实 */
    private void appendPace(StringBuilder sb, TimeDerivedFeatures.Result time) {
        TimeDerivedFeatures.Pace pace = time.pace();
        if (pace.avgMinutes() <= 0 || time.hoursPer10k() <= 0) {
            return;
        }
        sb.append("【E. 阅读节奏与可行性】\n");
        sb.append("日均阅读 ").append(pace.avgMinutes()).append(" 分钟（E.pace.avgMinutes），每万字中位 ")
                .append(formatDecimal(time.hoursPer10k())).append(" 小时（E.pace.hoursPer10k），按这个速度一本 20 万字的书大约要 ")
                .append(pace.daysFor200k()).append(" 天读完（E.pace.daysFor200k）。\n");
        sb.append("这些只用来判断推荐的书读不读得完，不要复述累计时长或阅读天数。")
                .append("（正文不要写「日均」「中位」，说成「平均一天读四十来分钟」「每万字大概花多少时间」这类说法。）\n\n");
    }

    private static String formatPercent(double value) {
        if (Math.abs(value - Math.rint(value)) < 0.0001) {
            return (long) Math.rint(value) + "%";
        }
        return String.format("%.1f%%", value);
    }

    private static String formatDecimal(double value) {
        if (Math.abs(value - Math.rint(value)) < 0.0001) {
            return String.valueOf((long) Math.rint(value));
        }
        return String.format("%.1f", value);
    }

    private static String titleOf(ShelfItem item, Map<String, Book> bookMap) {
        Book book = bookMap.get(item.getBookId());
        return book != null && book.getTitle() != null ? cleanTitle(book.getTitle()) : "未知书名";
    }

    private static String categoryOf(ShelfItem item, Map<String, Book> bookMap) {
        Book book = bookMap.get(item.getBookId());
        return book != null && book.getCategory() != null && !book.getCategory().isBlank()
                ? book.getCategory() : "未分类";
    }

    /** 时间线里用短名：取第一个括号前的内容，避免「（经典译林）」这类出版社后缀占地方 */
    public static String shortTitleOf(ShelfItem item, Map<String, Book> bookMap) {
        Book book = bookMap.get(item.getBookId());
        if (book == null || book.getTitle() == null) {
            return "未知书名";
        }
        String title = book.getTitle();
        int idx = firstBracketIndex(title);
        String base = idx > 1 ? title.substring(0, idx).trim() : title;
        return base.length() > 20 ? base.substring(0, 20) + "…" : base;
    }

    private static int firstBracketIndex(String title) {
        for (int i = 0; i < title.length(); i++) {
            char c = title.charAt(i);
            if (c == '（' || c == '(') {
                return i;
            }
        }
        return -1;
    }

    public static String statusText(ShelfItem item) {
        if (Boolean.TRUE.equals(item.getEverFinished())) {
            return "已读完";
        }
        if (Boolean.TRUE.equals(item.getEverRead())) {
            int progress = item.getReadingProgress() == null ? 0 : item.getReadingProgress();
            return progress <= 0 ? "打开过停在 0%" : "读到 " + progress + "%";
        }
        return "从未打开";
    }

    /** 微信读书「传书」导入的电子书 bookId 以 CB_ 开头，书店版是纯数字；用来区分二刷和换版本 */
    private static boolean isImported(ShelfItem item) {
        return item.getBookId() != null && item.getBookId().startsWith("CB_");
    }

    public static String normalizeTitle(String title) {
        int idx = firstBracketIndex(title);
        String base = idx > 1 ? title.substring(0, idx) : title;
        return base.replaceAll("[^\\u4e00-\\u9fa5a-zA-Z0-9]", "").toLowerCase();
    }

    private void appendNotes(StringBuilder sb) {
        sb.append("【E. 数据口径】\n");
        sb.append("- 阅读时长与时段来自微信读书累计统计，单位已换算为小时。\n");
        sb.append("- 「收藏未读」指加入书架但从未打开，不能当作不喜欢。\n");
        sb.append("- 「短篇集」来自逐本内容复核后的篇幅类型，与章节数、均章字数一起给出，不再单独用规则猜测。\n");
        sb.append("- 「内容信息未抓取」的书没有简介，不要臆测它的内容。\n");
    }

    public static String cleanTitle(String title) {
        String cleaned = title.replaceAll("【[^】]*】", "")
                .replaceAll("\\.txt$", "")
                .replaceAll("\\s+", " ")
                .trim();
        return cleaned.isEmpty() ? title : truncate(cleaned, 40);
    }

    private static int statusWeight(ShelfItem item) {
        if (Boolean.TRUE.equals(item.getEverFinished())) {
            return 0;
        }
        if (Boolean.TRUE.equals(item.getEverRead())) {
            return 1;
        }
        return 2;
    }

    private static int nz(Integer value) {
        return value == null ? 0 : value;
    }

    private static String formatDate(LocalDateTime time) {
        return time == null ? "未知" : DATE.format(time);
    }

    private static String formatMonth(LocalDateTime time) {
        return time == null ? "未知" : YearMonth.from(time).toString();
    }

    private static String formatWords(int words) {
        if (words >= 10000) {
            return String.format("%.1f 万", words / 10000.0);
        }
        return words + "";
    }

    private static String formatHours(long seconds) {
        if (seconds <= 0) {
            return "0 小时";
        }
        if (seconds < 3600) {
            return (seconds / 60) + " 分钟";
        }
        return String.format("%.1f 小时", seconds / 3600.0);
    }

    private static String formatMinutes(long seconds) {
        return Math.max(1, seconds / 60) + " 分钟";
    }

    private static String truncate(String text, int max) {
        return text.length() <= max ? text : text.substring(0, max) + "…";
    }
}
