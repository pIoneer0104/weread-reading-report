package com.readingreport.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.readingreport.entity.Book;
import com.readingreport.entity.ShelfItem;
import com.readingreport.mapper.BookMapper;
import com.readingreport.mapper.ShelfItemMapper;
import org.springframework.stereotype.Service;

import java.time.YearMonth;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * 偏好时间线的结构化版本：四条证据链拆成 JSON，供报告页直接渲染。
 * 口径与事实包里的 D 块保持一致，只是从纯文本改成可序列化结构。
 */
@Service
public class TimelineService {

    private static final DateTimeFormatter MONTH = DateTimeFormatter.ofPattern("yyyy-MM");
    private static final int MAX_BATCH_MONTHS = 6;
    private static final int MAX_AUTHORS = 8;

    private final ShelfItemMapper shelfItemMapper;
    private final BookMapper bookMapper;

    public TimelineService(ShelfItemMapper shelfItemMapper, BookMapper bookMapper) {
        this.shelfItemMapper = shelfItemMapper;
        this.bookMapper = bookMapper;
    }

    public record AddBatch(String month, int count, List<String> sampleTitles) {
    }

    public record FinishGroup(String month, List<String> titles) {
    }

    public record VersionEntry(String shelfDate, String status, String finishDate) {
    }

    public record VersionGroup(String title, int count, List<VersionEntry> entries) {
    }

    public record AuthorGroup(String author, int count, List<String> titles) {
    }

    public record TimelineData(List<AddBatch> addBatches, List<FinishGroup> finishes,
                               List<VersionGroup> versions, List<AuthorGroup> authors) {
    }

    public TimelineData build(long userId) {
        List<ShelfItem> shelf = shelfItemMapper.selectList(
                new LambdaQueryWrapper<ShelfItem>().eq(ShelfItem::getUserId, userId));
        Map<String, Book> bookMap = new HashMap<>();
        for (Book book : bookMapper.selectList(null)) {
            bookMap.put(book.getBookId(), book);
        }
        return new TimelineData(addBatches(shelf, bookMap), finishes(shelf, bookMap),
                versions(shelf, bookMap), authors(shelf, bookMap));
    }

    private List<AddBatch> addBatches(List<ShelfItem> shelf, Map<String, Book> bookMap) {
        Map<YearMonth, List<ShelfItem>> byMonth = new TreeMap<>();
        for (ShelfItem item : shelf) {
            if (item.getShelfRefAt() != null) {
                byMonth.computeIfAbsent(YearMonth.from(item.getShelfRefAt()), k -> new ArrayList<>())
                        .add(item);
            }
        }
        List<Map.Entry<YearMonth, List<ShelfItem>>> ordered = new ArrayList<>(byMonth.entrySet());
        ordered.sort(Comparator.comparingInt(
                (Map.Entry<YearMonth, List<ShelfItem>> e) -> e.getValue().size()).reversed());

        List<AddBatch> batches = new ArrayList<>();
        for (int i = 0; i < ordered.size() && i < MAX_BATCH_MONTHS; i++) {
            Map.Entry<YearMonth, List<ShelfItem>> entry = ordered.get(i);
            List<String> samples = entry.getValue().stream()
                    .sorted(Comparator.comparing((ShelfItem s) -> !Boolean.TRUE.equals(s.getEverFinished())))
                    .limit(3)
                    .map(s -> "《" + FactPackService.shortTitleOf(s, bookMap) + "》")
                    .toList();
            batches.add(new AddBatch(MONTH.format(entry.getKey()), entry.getValue().size(), samples));
        }
        return batches;
    }

    private List<FinishGroup> finishes(List<ShelfItem> shelf, Map<String, Book> bookMap) {
        Map<YearMonth, List<String>> byMonth = new TreeMap<>();
        shelf.stream()
                .filter(s -> s.getFinishAt() != null)
                .sorted(Comparator.comparing(ShelfItem::getFinishAt))
                .forEach(s -> byMonth.computeIfAbsent(YearMonth.from(s.getFinishAt()), k -> new ArrayList<>())
                        .add("《" + FactPackService.shortTitleOf(s, bookMap) + "》"));

        List<FinishGroup> groups = new ArrayList<>();
        byMonth.forEach((month, titles) -> groups.add(new FinishGroup(MONTH.format(month), titles)));
        return groups;
    }

    private List<VersionGroup> versions(List<ShelfItem> shelf, Map<String, Book> bookMap) {
        Map<String, List<ShelfItem>> byTitle = new LinkedHashMap<>();
        Map<String, String> displayNames = new HashMap<>();
        for (ShelfItem item : shelf) {
            Book book = bookMap.get(item.getBookId());
            String display = book == null || book.getTitle() == null
                    ? "" : FactPackService.cleanTitle(book.getTitle());
            String key = FactPackService.normalizeTitle(display);
            if (!key.isEmpty()) {
                byTitle.computeIfAbsent(key, k -> new ArrayList<>()).add(item);
                displayNames.putIfAbsent(key, display);
            }
        }
        List<VersionGroup> groups = new ArrayList<>();
        for (Map.Entry<String, List<ShelfItem>> entry : byTitle.entrySet()) {
            if (entry.getValue().size() < 2) {
                continue;
            }
            List<VersionEntry> versions = entry.getValue().stream()
                    .map(item -> new VersionEntry(
                            item.getShelfRefAt() == null ? "未知" : item.getShelfRefAt().toLocalDate().toString(),
                            FactPackService.statusText(item),
                            item.getFinishAt() == null ? null : item.getFinishAt().toLocalDate().toString()))
                    .toList();
            groups.add(new VersionGroup(displayNames.get(entry.getKey()), versions.size(), versions));
        }
        return groups;
    }

    private List<AuthorGroup> authors(List<ShelfItem> shelf, Map<String, Book> bookMap) {
        Map<String, List<ShelfItem>> byAuthor = new LinkedHashMap<>();
        for (ShelfItem item : shelf) {
            Book book = bookMap.get(item.getBookId());
            String author = book != null && book.getAuthor() != null ? book.getAuthor().trim() : "";
            if (!author.isEmpty()) {
                byAuthor.computeIfAbsent(author, k -> new ArrayList<>()).add(item);
            }
        }
        return byAuthor.entrySet().stream()
                .filter(e -> e.getValue().size() > 1)
                .sorted(Comparator.comparingInt(
                        (Map.Entry<String, List<ShelfItem>> e) -> e.getValue().size()).reversed())
                .limit(MAX_AUTHORS)
                .map(e -> new AuthorGroup(e.getKey(), e.getValue().size(),
                        e.getValue().stream()
                                .map(s -> "《" + FactPackService.shortTitleOf(s, bookMap) + "》"
                                        + FactPackService.statusText(s))
                                .toList()))
                .toList();
    }
}
