package com.readingreport.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.readingreport.entity.Book;
import com.readingreport.entity.PreferTime;
import com.readingreport.entity.ReadStat;
import com.readingreport.entity.ShelfItem;
import com.readingreport.mapper.BookMapper;
import com.readingreport.mapper.PreferTimeMapper;
import com.readingreport.mapper.ReadStatMapper;
import com.readingreport.mapper.ShelfItemMapper;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 生成内容的事实校验：把模型写的书名、阅读进度、小时数逐一回查数据库。
 * 只做硬事实核对，不判断观点对错——观点没法用 SQL 校验。
 */
@Service
public class ReportValidator {

    private static final Pattern TITLE_PATTERN = Pattern.compile("《([^》]{1,40})》");
    /** 只在「读到 / 停在 / 进度」这类语境后取百分比，避免把时段占比误判为阅读进度 */
    private static final Pattern PROGRESS_PATTERN =
            Pattern.compile("(?:读到|停在|进度停在|进度)\\s*(\\d{1,3})\\s*%");
    /** 「1 个小时」「3 个小时」指时段窗口，不是阅读时长，不能拿来和时长记录比对 */
    private static final Pattern HOURS_PATTERN = Pattern.compile("(\\d+(?:\\.\\d+)?)\\s*小时");

    private static final double HOURS_TOLERANCE = 0.11;

    private final ShelfItemMapper shelfItemMapper;
    private final BookMapper bookMapper;
    private final ReadStatMapper readStatMapper;
    private final PreferTimeMapper preferTimeMapper;

    public ReportValidator(ShelfItemMapper shelfItemMapper,
                           BookMapper bookMapper,
                           ReadStatMapper readStatMapper,
                           PreferTimeMapper preferTimeMapper) {
        this.shelfItemMapper = shelfItemMapper;
        this.bookMapper = bookMapper;
        this.readStatMapper = readStatMapper;
        this.preferTimeMapper = preferTimeMapper;
    }

    public record ValidationResult(boolean passed, List<String> issues) {
    }

    public ValidationResult validate(long userId, String text) {
        List<ShelfItem> shelf = shelfItemMapper.selectList(
                new LambdaQueryWrapper<ShelfItem>().eq(ShelfItem::getUserId, userId));
        Map<String, Book> bookMap = new HashMap<>();
        for (Book book : bookMapper.selectList(null)) {
            bookMap.put(book.getBookId(), book);
        }

        Set<String> allowedTitles = new HashSet<>();
        for (ShelfItem item : shelf) {
            Book book = bookMap.get(item.getBookId());
            if (book != null && book.getTitle() != null) {
                String normalized = normalizeTitle(book.getTitle());
                if (!normalized.isEmpty()) {
                    allowedTitles.add(normalized);
                }
            }
        }

        Set<Integer> allowedProgress = new HashSet<>();
        Set<Double> allowedHours = new HashSet<>();
        // 事实包把空的进度字段显示为 0%，模型引用 0% 不算错
        allowedProgress.add(0);
        for (ShelfItem item : shelf) {
            if (item.getReadingProgress() != null) {
                allowedProgress.add(item.getReadingProgress());
            }
            if (item.getReadTimeSeconds() != null) {
                allowedHours.add(round1(item.getReadTimeSeconds() / 3600.0));
            }
        }

        ReadStat overall = readStatMapper.selectOne(new LambdaQueryWrapper<ReadStat>()
                .eq(ReadStat::getUserId, userId)
                .eq(ReadStat::getPeriodType, "overall")
                .orderByDesc(ReadStat::getPeriodStart)
                .last("LIMIT 1"));
        if (overall != null) {
            if (overall.getTotalReadTime() != null) {
                allowedHours.add(round1(overall.getTotalReadTime() / 3600.0));
            }
            if (overall.getListenTime() != null) {
                allowedHours.add(round1(overall.getListenTime() / 3600.0));
            }
        }

        List<PreferTime> hours = preferTimeMapper.selectList(new LambdaQueryWrapper<PreferTime>()
                .eq(PreferTime::getUserId, userId)
                .eq(PreferTime::getPeriodType, "overall"));
        for (PreferTime hour : hours) {
            if (hour.getSeconds() != null) {
                allowedHours.add(round1(hour.getSeconds() / 3600.0));
            }
        }

        List<String> issues = new ArrayList<>();

        Matcher titleMatcher = TITLE_PATTERN.matcher(text);
        Set<String> seenTitles = new HashSet<>();
        while (titleMatcher.find()) {
            String raw = titleMatcher.group(1);
            String key = normalizeTitle(raw);
            if (key.length() < 2 || !seenTitles.add(key)) {
                continue;
            }
            boolean matched = allowedTitles.stream()
                    .anyMatch(allowed -> allowed.contains(key) || key.contains(allowed));
            if (!matched) {
                issues.add("书名《" + raw + "》不在书架数据里，不要写这本书");
            }
        }

        Matcher progressMatcher = PROGRESS_PATTERN.matcher(text);
        Set<Integer> reportedProgress = new HashSet<>();
        while (progressMatcher.find()) {
            int value = Integer.parseInt(progressMatcher.group(1));
            if (!allowedProgress.contains(value) && reportedProgress.add(value)) {
                issues.add("阅读进度 " + value + "% 与任何书籍记录都不一致");
            }
        }

        Matcher hoursMatcher = HOURS_PATTERN.matcher(text);
        Set<String> reportedHours = new HashSet<>();
        while (hoursMatcher.find()) {
            String raw = hoursMatcher.group(1);
            double value = Double.parseDouble(raw);
            boolean matched = allowedHours.stream()
                    .anyMatch(allowed -> Math.abs(allowed - value) <= HOURS_TOLERANCE);
            if (!matched && reportedHours.add(raw)) {
                issues.add("阅读时长 " + raw + " 小时与任何记录都不一致");
            }
        }

        return new ValidationResult(issues.isEmpty(), issues);
    }

    /**
     * 去掉括号内容与所有标点空格，让「窄门（读客三个圈经典文库）」和「窄门」能对上。
     */
    private static String normalizeTitle(String title) {
        return title.replaceAll("[（(][^）)]*[）)]", "")
                .replaceAll("[^\\u4e00-\\u9fa5a-zA-Z0-9]", "")
                .toLowerCase();
    }

    private static double round1(double value) {
        return Math.round(value * 10) / 10.0;
    }
}
