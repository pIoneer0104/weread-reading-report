package com.readingreport.service;

import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 章节降级模板：模型超时或不可用时，用事实索引直接拼出可读的一章。
 * 只陈述数据库里有的事实，不做模型式的推论，保证断网时报告仍然完整可打开。
 */
@Service
public class ChapterFallbackService {

    public String build(FactRefService.FactIndex index, String chapterKey, List<String> priorConclusions) {
        switch (chapterKey) {
            case "overview":
                return overview(index);
            case "preference":
                return preference(index);
            case "timeline":
                return timeline(index);
            case "clock":
                return clock(index);
            case "shelf":
                return shelf(index);
            case "recommend":
                return recommend(index);
            case "closing":
                return closing(index, priorConclusions);
            default:
                return overview(index);
        }
    }

    private String overview(FactRefService.FactIndex index) {
        List<FactRefService.BookFact> finished = index.books().stream()
                .filter(b -> "已读完".equals(b.status()))
                .toList();
        String examples = joinTitles(finished, 4);
        StringBuilder sb = new StringBuilder();
        sb.append("书架上一共 ").append(index.shelfTotal()).append(" 本书，真正打开过的有 ")
                .append(index.readCount()).append(" 本，其中读完 ").append(index.finishedCount())
                .append(" 本，还有 ").append(index.unopened()).append(" 本从加入书架那天起就没有打开过。");
        sb.append("累计阅读 ").append(formatHours(index.totalSeconds())).append("，分布在 ")
                .append(index.readDays()).append(" 天里，平均每天 ").append(index.avgMinutes())
                .append(" 分钟，听书时长 ").append(formatHours(index.listenSeconds())).append("。");
        sb.append("在阅读过程中留下 ").append(index.noteCount()).append(" 条笔记、")
                .append(index.bookmarkCount()).append(" 个书签。");
        if (!examples.isEmpty()) {
            sb.append("读完的书里包括").append(examples).append("，体量和题材的跨度都不小。");
        }
        sb.append("这些数字先摆在这里，后面几章会解释它们是怎么形成的。");
        return sb.toString();
    }

    private String preference(FactRefService.FactIndex index) {
        Map<String, Integer> categories = new LinkedHashMap<>();
        for (FactRefService.BookFact book : index.books()) {
            categories.merge(book.category(), 1, Integer::sum);
        }
        List<Map.Entry<String, Integer>> topCategories = categories.entrySet().stream()
                .sorted(Map.Entry.<String, Integer>comparingByValue().reversed())
                .limit(3)
                .toList();
        List<FactRefService.BookFact> finished = index.books().stream()
                .filter(b -> "已读完".equals(b.status()))
                .toList();
        long anthology = finished.stream().filter(FactRefService.BookFact::anthology).count();

        StringBuilder sb = new StringBuilder();
        if (!topCategories.isEmpty()) {
            sb.append("按内容类别看，书架上占比最高的是");
            List<String> parts = new ArrayList<>();
            for (Map.Entry<String, Integer> entry : topCategories) {
                parts.add(entry.getKey() + " " + entry.getValue() + " 本");
            }
            sb.append(String.join("、", parts)).append("。");
        }
        sb.append("读完的 ").append(index.finishedCount()).append(" 本里，")
                .append(joinTitles(finished, 6)).append("构成了主要的阅读样本。");
        if (anthology > 0) {
            sb.append("其中有 ").append(anthology).append(" 本是短篇集或合集，说明能被分段读完的文本更容易被读完。");
        }
        sb.append("把已读完、读到一半和从未打开的书放在一起看，能确认的是哪些类别被真正消费掉了，哪些只是被收藏。");
        return sb.toString();
    }

    private String timeline(FactRefService.FactIndex index) {
        StringBuilder sb = new StringBuilder();
        if (!index.batchMonths().isEmpty()) {
            sb.append("加入书架最集中的月份是");
            List<String> parts = new ArrayList<>();
            for (FactRefService.MonthFact month : index.batchMonths().stream().limit(3).toList()) {
                parts.add(month.month() + "（" + month.count() + " 本）");
            }
            sb.append(String.join("、", parts)).append("，收藏行为明显集中在少数几个月。");
        }
        if (!index.finishMonths().isEmpty()) {
            sb.append("读完的时间分布是");
            List<String> parts = new ArrayList<>();
            for (FactRefService.MonthFact month : index.finishMonths().stream().limit(3).toList()) {
                parts.add(month.month() + " 读完 " + month.count() + " 本");
            }
            sb.append(String.join("、", parts)).append("。");
        }
        if (!index.versions().isEmpty()) {
            sb.append("同一本书收了多个版本的有").append(joinTitles2(index.versions(), 5))
                    .append("，换版本继续读，本身就是偏好强度的证据。");
        }
        if (!index.authors().isEmpty()) {
            FactRefService.AuthorFact author = index.authors().get(0);
            sb.append("重复出现最多的作者是").append(author.author()).append("，共 ")
                    .append(author.count()).append(" 本。");
        }
        sb.append("把这些时间点排在一起，能看到收藏和读完并不同步，收藏往往先行。");
        return sb.toString();
    }

    private String clock(FactRefService.FactIndex index) {
        if (index.hours().isEmpty()) {
            return "当前的时段统计里没有可用的阅读时长，无法判断阅读集中在哪些小时。";
        }
        StringBuilder sb = new StringBuilder("累计阅读时长的时段分布里，");
        List<String> parts = new ArrayList<>();
        for (FactRefService.HourFact hour : index.hours().stream().limit(3).toList()) {
            parts.add(String.format("%02d:00 前后占 %.1f%%", hour.hour(), hour.percent()));
        }
        sb.append(String.join("，", parts)).append("。");
        sb.append("这说明阅读主要发生在一天中的这几个窗口，其他时段几乎没有留下时长记录。");
        sb.append("时段只能说明阅读发生的时间，不能据此推断作息或生活状态。");
        return sb.toString();
    }

    private String shelf(FactRefService.FactIndex index) {
        StringBuilder sb = new StringBuilder();
        sb.append("停留超过 350 天且从未打开的书有 ").append(index.longStay().size()).append(" 本");
        if (!index.longStay().isEmpty()) {
            sb.append("，例如").append(joinTitles(index.longStay(), 5));
        }
        sb.append("。");
        sb.append("最近 70 天内加入、还没打开的有 ").append(index.shortStay().size()).append(" 本");
        if (!index.shortStay().isEmpty()) {
            sb.append("，例如").append(joinTitles(index.shortStay(), 5));
        }
        sb.append("。");
        sb.append("两层书架的差别在于时间：放得久的更像长期想读却没开始的书，最近加入的更接近当下真正想打开的书。");
        return sb.toString();
    }

    private String recommend(FactRefService.FactIndex index) {
        List<FactRefService.BookFact> candidates = index.shortStay().stream()
                .sorted(Comparator.comparing(FactRefService.BookFact::shelfAt).reversed())
                .limit(3)
                .toList();
        if (candidates.isEmpty()) {
            return "最近没有新加入且尚未打开的书，暂时给不出书架内的下一本建议。";
        }
        StringBuilder sb = new StringBuilder("从最近加入、还没打开的书里，");
        sb.append(joinTitles(candidates, 3)).append("的停留时间最短。");
        sb.append("先打开《").append(candidates.get(0).title()).append("》");
        if (candidates.get(0).wordCount() > 0) {
            sb.append("，它的体量是 ").append(formatWords(candidates.get(0).wordCount())).append(" 字");
        }
        sb.append("，已经在书架里放了一段时间却一直没翻开。");
        sb.append("这几本的共同点是加入时间近、内容信息完整，适合作为下一步的入口。");
        return sb.toString();
    }

    private String closing(FactRefService.FactIndex index, List<String> priorConclusions) {
        StringBuilder sb = new StringBuilder();
        sb.append("把前面的内容收拢一下：书架 ").append(index.shelfTotal()).append(" 本，读完 ")
                .append(index.finishedCount()).append(" 本，累计阅读 ")
                .append(formatHours(index.totalSeconds())).append("。");
        if (priorConclusions != null && priorConclusions.size() > 1) {
            sb.append("第二章给出的偏好结论是：").append(priorConclusions.get(1)).append("。");
        }
        List<FactRefService.BookFact> candidates = index.shortStay().stream()
                .sorted(Comparator.comparing(FactRefService.BookFact::shelfAt).reversed())
                .limit(1)
                .toList();
        if (!candidates.isEmpty()) {
            sb.append("下一步最直接的动作，是把最近加入还没打开的《")
                    .append(candidates.get(0).title()).append("》打开。");
        } else {
            sb.append("下一步可以从书架上挑一本读完过半的书继续。");
        }
        return sb.toString();
    }

    private static String joinTitles(List<FactRefService.BookFact> books, int limit) {
        List<String> titles = new ArrayList<>();
        for (FactRefService.BookFact book : books.stream().limit(limit).toList()) {
            titles.add("《" + book.title() + "》");
        }
        return String.join("", titles);
    }

    private static String joinTitles2(List<String> titles, int limit) {
        List<String> result = new ArrayList<>();
        for (String title : titles.stream().limit(limit).toList()) {
            result.add("《" + title + "》");
        }
        return String.join("", result);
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

    private static String formatWords(int words) {
        if (words >= 10000) {
            return String.format("%.1f 万", words / 10000.0);
        }
        return String.valueOf(words);
    }
}
