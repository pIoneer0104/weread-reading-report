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
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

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

    private record PackContext(List<ShelfItem> shelf, List<ShelfItem> ordered,
                               Map<String, Book> bookMap, Map<String, BookMeta> metaMap,
                               Map<String, BookFeature> featureMap, ReadStat overall,
                               List<PreferTime> hours) {
    }

    public FactPack build(long userId, int maxBooks) {
        return build(userId, maxBooks, true);
    }

    public FactPack build(long userId, int maxBooks, boolean includeBooks) {
        PackContext ctx = loadContext(userId, maxBooks);
        StringBuilder sb = new StringBuilder();
        appendGlobal(sb, ctx.shelf(), ctx.overall());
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
        return new PackContext(shelf, ordered, bookMap, metaMap, featureMap, overall, hours);
    }

    private FactPack renderChapter(PackContext ctx, String chapterKey) {
        StringBuilder sb = new StringBuilder();
        appendGlobal(sb, ctx.shelf(), ctx.overall());
        switch (chapterKey) {
            case "overview" -> appendBookIndex(sb, ctx.ordered(), ctx.bookMap());
            case "preference" -> {
                appendBooks(sb, readBooks(ctx.ordered()), ctx.bookMap(), ctx.metaMap(), ctx.featureMap());
                appendTimeline(sb, ctx.shelf(), ctx.bookMap());
            }
            case "timeline" -> {
                appendBookIndex(sb, ctx.ordered(), ctx.bookMap());
                appendTimeline(sb, ctx.shelf(), ctx.bookMap());
            }
            case "clock" -> {
                appendHours(sb, ctx.hours());
                appendBookIndex(sb, ctx.ordered(), ctx.bookMap());
            }
            case "shelf" -> {
                appendBooks(sb, unopenedBooks(ctx.ordered()), ctx.bookMap(), ctx.metaMap(), ctx.featureMap());
                appendTimeline(sb, ctx.shelf(), ctx.bookMap());
            }
            case "recommend" -> {
                // 候选主要是未读书籍，给完整内容细节；已读书籍只留紧凑索引，避免事实包超长被截断
                appendBooks(sb, unopenedBooks(ctx.ordered()), ctx.bookMap(), ctx.metaMap(), ctx.featureMap());
                appendBookIndex(sb, readBooks(ctx.ordered()), ctx.bookMap());
                appendTimeline(sb, ctx.shelf(), ctx.bookMap());
            }
            case "closing" -> {
                appendBookIndex(sb, ctx.ordered(), ctx.bookMap());
                appendTimeline(sb, ctx.shelf(), ctx.bookMap());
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
        int readDays = overall != null && overall.getReadDays() != null ? overall.getReadDays() : 0;
        int listenSeconds = overall != null && overall.getListenTime() != null ? overall.getListenTime() : 0;
        int notes = shelf.stream().mapToInt(s -> nz(s.getNoteCount())).sum();
        int marks = shelf.stream().mapToInt(s -> nz(s.getBookmarkCount())).sum();

        long readCount = shelf.stream().filter(s -> Boolean.TRUE.equals(s.getEverRead())).count();
        long finishedCount = shelf.stream().filter(s -> Boolean.TRUE.equals(s.getEverFinished())).count();
        long unopened = shelf.size() - readCount;
        long reading = readCount - finishedCount;

        sb.append("【A. 全局统计】\n");
        sb.append("书架共 ").append(shelf.size()).append(" 本；读过 ").append(readCount)
                .append(" 本，其中读完 ").append(finishedCount).append(" 本、读到一半 ").append(reading)
                .append(" 本；加入书架但从未打开 ").append(unopened).append(" 本。\n");
        sb.append("累计阅读 ").append(formatHours(totalSeconds)).append("，覆盖 ").append(readDays)
                .append(" 天，日均 ").append(readDays > 0 ? formatMinutes(totalSeconds / readDays) : "未知")
                .append("；听书 ").append(formatHours(listenSeconds)).append("。\n");
        sb.append("写下笔记 ").append(notes).append(" 条、书签 ").append(marks).append(" 个。\n\n");
    }

    private void appendHours(StringBuilder sb, List<PreferTime> hours) {
        long total = hours.stream().mapToLong(h -> nz(h.getSeconds())).sum();
        if (total <= 0) {
            return;
        }
        List<PreferTime> top = new ArrayList<>(hours);
        top.sort(Comparator.comparingInt((PreferTime h) -> nz(h.getSeconds())).reversed());

        sb.append("【B. 阅读时段分布（北京时间，累计口径）】\n");
        int shown = 0;
        for (PreferTime hour : top) {
            if (shown >= 8 || nz(hour.getSeconds()) <= 0) {
                break;
            }
            int h = nz(hour.getHourIndex());
            double percent = nz(hour.getSeconds()) * 100.0 / total;
            sb.append(String.format("%02d:00-%02d:00  %s（%.1f%%）\n", h, (h + 1) % 24,
                    formatHours(nz(hour.getSeconds())), percent));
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
                    .append(" / ").append(category).append('\n');
        }
        sb.append('\n');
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
            sb.append("已读完");
        } else if (Boolean.TRUE.equals(item.getEverRead())) {
            int progress = item.getReadingProgress() == null ? 0 : item.getReadingProgress();
            if (progress <= 0) {
                sb.append("打开过，进度停在 0%");
            } else {
                sb.append("读到 ").append(progress).append("%");
            }
        } else {
            sb.append("收藏未读（从未打开）");
        }
        if (nz(item.getReadTimeSeconds()) > 0) {
            sb.append("，累计阅读 ").append(formatHours(nz(item.getReadTimeSeconds())));
        }
        if (item.getLastReadAt() != null) {
            sb.append("，最近阅读 ").append(formatDate(item.getLastReadAt()));
        }
        sb.append('\n');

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
                    .limit(3)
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
        finishByMonth.forEach((month, names) ->
                sb.append("- ").append(month).append("：").append(String.join("", names)).append('\n'));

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
                for (ShelfItem item : entry.getValue()) {
                    StringBuilder part = new StringBuilder();
                    part.append("加入 ").append(item.getShelfRefAt() == null ? "未知" : item.getShelfRefAt().toLocalDate());
                    part.append("，").append(statusText(item));
                    if (item.getFinishAt() != null) {
                        part.append("（读完于 ").append(item.getFinishAt().toLocalDate()).append("）");
                    }
                    parts.add(part.toString());
                }
                sb.append("- 《").append(entry.getKey()).append("》").append(entry.getValue().size())
                        .append(" 个版本：").append(String.join("；", parts)).append('\n');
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
                        .map(s -> "《" + shortTitleOf(s, bookMap) + "》" + statusText(s))
                        .toList();
                sb.append("- ").append(entry.getKey()).append("：").append(entry.getValue().size())
                        .append(" 本，").append(String.join("、", parts)).append('\n');
            }
        }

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
        sb.append("\n书架分层（以今天为基准）：\n");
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

    private static String titleOf(ShelfItem item, Map<String, Book> bookMap) {
        Book book = bookMap.get(item.getBookId());
        return book != null && book.getTitle() != null ? cleanTitle(book.getTitle()) : "未知书名";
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
