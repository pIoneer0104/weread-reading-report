package com.readingreport.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.readingreport.client.WeReadClient;
import com.readingreport.entity.Book;
import com.readingreport.entity.PreferTime;
import com.readingreport.entity.ReadStat;
import com.readingreport.entity.ShelfItem;
import com.readingreport.exception.WeReadException;
import com.readingreport.mapper.BookMapper;
import com.readingreport.mapper.PreferTimeMapper;
import com.readingreport.mapper.ReadStatMapper;
import com.readingreport.mapper.ShelfItemMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * 行为数据同步：书架 + 阅读统计 + 24 小时分布。
 * <p>
 * 三个接口先全部拉完再进事务，避免在事务里做网络 IO 占着数据库连接。
 * 落库按唯一键做 upsert：已存在就更新，不存在才插入，重复跑不会产生脏数据。
 */
@Service
public class BehaviorSyncService {

    private static final Logger log = LoggerFactory.getLogger(BehaviorSyncService.class);

    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private static final LocalDate OVERALL_START = LocalDate.of(1970, 1, 1);
    private static final String PERIOD_OVERALL = "overall";

    private final WeReadClient weReadClient;
    private final BookMapper bookMapper;
    private final ShelfItemMapper shelfItemMapper;
    private final ReadStatMapper readStatMapper;
    private final PreferTimeMapper preferTimeMapper;
    private final TransactionTemplate transactionTemplate;

    public BehaviorSyncService(WeReadClient weReadClient,
                               BookMapper bookMapper,
                               ShelfItemMapper shelfItemMapper,
                               ReadStatMapper readStatMapper,
                               PreferTimeMapper preferTimeMapper,
                               TransactionTemplate transactionTemplate) {
        this.weReadClient = weReadClient;
        this.bookMapper = bookMapper;
        this.shelfItemMapper = shelfItemMapper;
        this.readStatMapper = readStatMapper;
        this.preferTimeMapper = preferTimeMapper;
        this.transactionTemplate = transactionTemplate;
    }

    public SyncResult sync(long userId, String apiKey) {
        long start = System.currentTimeMillis();

        JsonNode shelf = weReadClient.call("/shelf/sync", Map.of(), apiKey);
        JsonNode readData = weReadClient.call("/readdata/detail", Map.of("mode", PERIOD_OVERALL), apiKey);
        JsonNode notebooks = weReadClient.call("/user/notebooks", Map.<String, Object>of("count", 200), apiKey);

        JsonNode shelfBooks = shelf.path("books");
        if (!shelfBooks.isArray()) {
            throw new WeReadException(-6, "书架接口未返回 books 数组，无法同步");
        }

        JsonNode shareInfo = readData.path("shareInfo");
        Set<String> readIds = textSet(shareInfo.path("hadReadingBookIds"));
        Set<String> finishedIds = textSet(shareInfo.path("finishReadingBookIds"));
        Map<String, Integer> bookSeconds = readLongestMap(readData.path("readLongest"));

        Map<String, JsonNode> notebookByBook = new HashMap<>();
        for (JsonNode note : notebooks.path("books")) {
            String bookId = note.path("book").path("bookId").asText("");
            if (!bookId.isBlank()) {
                notebookByBook.put(bookId, note);
            }
        }

        SyncResult result = transactionTemplate.execute(status ->
                writeAll(userId, shelfBooks, readData, readIds, finishedIds, bookSeconds, notebookByBook, start));
        log.info("行为同步完成 userId={} 书架={} 读过={} 读完={} 耗时={}ms",
                userId, result.shelfCount(), result.everReadCount(), result.everFinishedCount(), result.elapsedMs());
        return result;
    }

    private SyncResult writeAll(long userId,
                                JsonNode shelfBooks,
                                JsonNode readData,
                                Set<String> readIds,
                                Set<String> finishedIds,
                                Map<String, Integer> bookSeconds,
                                Map<String, JsonNode> notebookByBook,
                                long start) {
        Map<String, Book> existingBooks = new HashMap<>();
        for (Book book : bookMapper.selectList(null)) {
            existingBooks.put(book.getBookId(), book);
        }

        Map<String, ShelfItem> existingItems = new HashMap<>();
        for (ShelfItem item : shelfItemMapper.selectList(
                new LambdaQueryWrapper<ShelfItem>().eq(ShelfItem::getUserId, userId))) {
            existingItems.put(item.getBookId(), item);
        }

        LocalDateTime now = LocalDateTime.now();
        int bookCount = 0;
        int shelfCount = 0;
        int everReadCount = 0;
        int everFinishedCount = 0;

        for (JsonNode node : shelfBooks) {
            String bookId = node.path("bookId").asText("");
            if (bookId.isBlank()) {
                continue;
            }
            LocalDateTime refTime = epochToDateTime(node.path("readUpdateTime"));
            boolean everRead = readIds.contains(bookId);
            boolean everFinished = finishedIds.contains(bookId);

            Book book = existingBooks.get(bookId);
            boolean newBook = book == null;
            if (newBook) {
                book = new Book();
            }
            book.setBookId(bookId);
            book.setTitle(node.path("title").asText(""));
            book.setAuthor(textOrNull(node, "author"));
            book.setCategory(textOrNull(node, "category"));
            book.setCoverUrl(textOrNull(node, "cover"));
            if (newBook) {
                bookMapper.insert(book);
                existingBooks.put(bookId, book);
            } else {
                bookMapper.updateById(book);
            }
            bookCount++;

            ShelfItem item = existingItems.get(bookId);
            boolean newItem = item == null;
            if (newItem) {
                item = new ShelfItem();
            }
            item.setUserId(userId);
            item.setBookId(bookId);
            item.setEverRead(everRead);
            item.setEverFinished(everFinished);
            item.setLastReadAt(everRead ? refTime : null);
            item.setShelfRefAt(refTime);
            item.setFinishAt(everFinished ? refTime : null);
            item.setReadTimeSeconds(bookSeconds.get(bookId));
            item.setIsSecret(node.path("secret").asInt(0) == 1);
            item.setIsTop(false);

            JsonNode note = notebookByBook.get(bookId);
            if (note != null) {
                item.setReadingProgress(intOrNull(note, "readingProgress"));
                item.setMarkedStatus(intOrNull(note, "markedStatus"));
                item.setNoteCount(intOrZero(note, "noteCount"));
                item.setBookmarkCount(intOrZero(note, "bookmarkCount"));
            } else if (newItem) {
                item.setNoteCount(0);
                item.setBookmarkCount(0);
            }
            item.setSyncedAt(now);

            if (newItem) {
                shelfItemMapper.insert(item);
                existingItems.put(bookId, item);
            } else {
                shelfItemMapper.updateById(item);
            }
            shelfCount++;
            if (everRead) {
                everReadCount++;
            }
            if (everFinished) {
                everFinishedCount++;
            }
        }

        int statRows = upsertReadStat(userId, readData, now);
        int hourRows = upsertPreferTime(userId, readData.path("preferTime"), now);

        return new SyncResult(userId, bookCount, shelfCount, everReadCount, everFinishedCount,
                statRows, hourRows, System.currentTimeMillis() - start, now);
    }

    private int upsertReadStat(long userId, JsonNode readData, LocalDateTime now) {
        int totalReadTime = readData.path("totalReadTime").asInt(0);
        int readDays = readData.path("readDays").asInt(0);
        Integer dayAvg = intOrNull(readData, "dayAverageReadTime");
        if (dayAvg == null) {
            dayAvg = readDays > 0 ? totalReadTime / readDays : 0;
        }

        ReadStat stat = readStatMapper.selectOne(new LambdaQueryWrapper<ReadStat>()
                .eq(ReadStat::getUserId, userId)
                .eq(ReadStat::getPeriodType, PERIOD_OVERALL)
                .eq(ReadStat::getPeriodStart, OVERALL_START));
        boolean newRow = stat == null;
        if (newRow) {
            stat = new ReadStat();
        }
        stat.setUserId(userId);
        stat.setPeriodType(PERIOD_OVERALL);
        stat.setPeriodStart(OVERALL_START);
        stat.setTotalReadTime(totalReadTime);
        stat.setReadDays(readDays);
        stat.setDayAvgReadTime(dayAvg);
        stat.setListenTime(0);
        stat.setSyncedAt(now);
        if (newRow) {
            readStatMapper.insert(stat);
        } else {
            readStatMapper.updateById(stat);
        }
        return 1;
    }

    /**
     * preferTime 的索引 0 实际是早上 6 点，落库前统一平移成真实小时，后续算法只认真实小时。
     */
    private int upsertPreferTime(long userId, JsonNode preferTime, LocalDateTime now) {
        if (!preferTime.isArray()) {
            return 0;
        }

        Map<Integer, PreferTime> existing = new HashMap<>();
        for (PreferTime row : preferTimeMapper.selectList(new LambdaQueryWrapper<PreferTime>()
                .eq(PreferTime::getUserId, userId)
                .eq(PreferTime::getPeriodType, PERIOD_OVERALL)
                .eq(PreferTime::getPeriodStart, OVERALL_START))) {
            existing.put(row.getHourIndex(), row);
        }

        int rows = 0;
        int limit = Math.min(preferTime.size(), 24);
        for (int index = 0; index < limit; index++) {
            int realHour = (index + 6) % 24;
            PreferTime row = existing.get(realHour);
            boolean newRow = row == null;
            if (newRow) {
                row = new PreferTime();
            }
            row.setUserId(userId);
            row.setPeriodType(PERIOD_OVERALL);
            row.setPeriodStart(OVERALL_START);
            row.setHourIndex(realHour);
            row.setSeconds(preferTime.get(index).asInt(0));
            row.setSyncedAt(now);
            if (newRow) {
                preferTimeMapper.insert(row);
            } else {
                preferTimeMapper.updateById(row);
            }
            rows++;
        }
        return rows;
    }

    private static Set<String> textSet(JsonNode array) {
        Set<String> set = new HashSet<>();
        if (array != null && array.isArray()) {
            for (JsonNode node : array) {
                set.add(node.asText());
            }
        }
        return set;
    }

    private static Map<String, Integer> readLongestMap(JsonNode array) {
        Map<String, Integer> map = new HashMap<>();
        if (array != null && array.isArray()) {
            for (JsonNode node : array) {
                String bookId = node.path("book").path("bookId").asText("");
                if (!bookId.isBlank()) {
                    map.put(bookId, node.path("readTime").asInt(0));
                }
            }
        }
        return map;
    }

    private static LocalDateTime epochToDateTime(JsonNode node) {
        long seconds = node.asLong(0);
        if (seconds <= 0) {
            return null;
        }
        return LocalDateTime.ofInstant(Instant.ofEpochSecond(seconds), ZONE);
    }

    private static String textOrNull(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value == null || value.isNull() ? null : value.asText();
    }

    private static Integer intOrNull(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value == null || value.isNull() || !value.isNumber() ? null : value.asInt();
    }

    private static int intOrZero(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value == null || value.isNull() || !value.isNumber() ? 0 : value.asInt();
    }
}
