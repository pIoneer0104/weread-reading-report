package com.readingreport.service;

import com.readingreport.entity.BookMeta;
import com.readingreport.entity.PreferTime;
import com.readingreport.entity.ReadStat;
import com.readingreport.entity.ShelfItem;

import java.time.LocalDate;
import java.time.YearMonth;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 把加入、读完、最近阅读这些时间戳换算成可推理的特征。
 * 事实包与 factRef 共用同一份计算，避免两边口径漂移。
 */
public final class TimeDerivedFeatures {

    private TimeDerivedFeatures() {
    }

    public record Batch(String month, int total, int finished) {
        public int rate() {
            return total == 0 ? 0 : Math.round(finished * 100f / total);
        }
    }

    public record Result(
            int lagSamples, int lagMedianDays,
            int sameDay, int withinWeek, int withinMonth, int withinQuarter, int longer,
            int shortN, int shortDays, int mediumN, int mediumDays, int longN, int longDays,
            int speedSamples, double hoursPer10k,
            int abandonSamples, int abandonMedian,
            int b1, int b2, int b3, int b4, int b5,
            List<Batch> batches,
            int cadenceMedianGap, int cadenceMaxGap, int multiFinishDays,
            int staleSamples, int staleMedianDays, int staleOver90, int staleOver180,
            long hourTotal, double top1Share, double top3Share,
            double morningShare, double afternoonShare, double eveningShare, double lateNightShare,
            ShelfAge shelfAge, FinishWindow finishWindow, Recency recency, Pace pace) {
    }

    /** 书架积累节奏：加入时间跨度、书龄中位、最近新增 */
    public record ShelfAge(int samples, int medianAgeDays, int oldestDays, int last90, int last30, int months) {
    }

    /** 读完行为的时间集中度：跨度、最集中的三个月占比、最近半年读完数 */
    public record FinishWindow(int samples, int spanDays, double top3Share, int last180, int medianAgoDays) {
    }

    /** 打开过的书最近一次阅读距今，用来区分「当前入口」和「理想自我」 */
    public record Recency(int samples, int medianAgoDays, int last30) {
    }

    /** 阅读节奏与推荐可行性：日均分钟、按当前速度读完 20 万字大约要几天 */
    public record Pace(int avgMinutes, int daysFor200k) {
    }

    public static Result compute(List<ShelfItem> shelf, Map<String, BookMeta> metaMap,
                                 List<PreferTime> hours, ReadStat overall) {
        List<Integer> lags = new ArrayList<>();
        int sameDay = 0;
        int withinWeek = 0;
        int withinMonth = 0;
        int withinQuarter = 0;
        int longer = 0;

        List<Integer> shortDays = new ArrayList<>();
        List<Integer> mediumDays = new ArrayList<>();
        List<Integer> longDays = new ArrayList<>();

        List<Double> speeds = new ArrayList<>();
        List<Integer> abandonProgress = new ArrayList<>();
        int b1 = 0;
        int b2 = 0;
        int b3 = 0;
        int b4 = 0;
        int b5 = 0;

        List<Integer> staleDays = new ArrayList<>();
        int staleOver90 = 0;
        int staleOver180 = 0;

        LocalDate today = LocalDate.now();

        List<Integer> shelfAges = new ArrayList<>();
        int addedLast90 = 0;
        int addedLast30 = 0;
        Set<YearMonth> addMonths = new HashSet<>();

        List<Integer> finishAgo = new ArrayList<>();
        Map<YearMonth, Integer> finishByMonth = new LinkedHashMap<>();
        LocalDate firstFinish = null;
        LocalDate lastFinish = null;
        int finishedLast180 = 0;

        List<Integer> openedAgo = new ArrayList<>();
        int openedLast30 = 0;

        for (ShelfItem item : shelf) {
            if (item.getShelfRefAt() != null) {
                int age = (int) Math.max(0, ChronoUnit.DAYS.between(item.getShelfRefAt().toLocalDate(), today));
                shelfAges.add(age);
                addMonths.add(YearMonth.from(item.getShelfRefAt()));
                if (age <= 90) {
                    addedLast90++;
                }
                if (age <= 30) {
                    addedLast30++;
                }
            }
            if (item.getFinishAt() != null) {
                LocalDate finished = item.getFinishAt().toLocalDate();
                int ago = (int) Math.max(0, ChronoUnit.DAYS.between(finished, today));
                finishAgo.add(ago);
                finishByMonth.merge(YearMonth.from(finished), 1, Integer::sum);
                if (firstFinish == null || finished.isBefore(firstFinish)) {
                    firstFinish = finished;
                }
                if (lastFinish == null || finished.isAfter(lastFinish)) {
                    lastFinish = finished;
                }
                if (ago <= 180) {
                    finishedLast180++;
                }
            }
            if (Boolean.TRUE.equals(item.getEverRead()) && item.getLastReadAt() != null) {
                int ago = (int) Math.max(0, ChronoUnit.DAYS.between(item.getLastReadAt().toLocalDate(), today));
                openedAgo.add(ago);
                if (ago <= 30) {
                    openedLast30++;
                }
            }

            BookMeta meta = metaMap.get(item.getBookId());
            int words = meta != null && meta.getWordCount() != null ? meta.getWordCount() : 0;
            int seconds = item.getReadTimeSeconds() == null ? 0 : item.getReadTimeSeconds();
            int progress = item.getReadingProgress() == null ? 0 : item.getReadingProgress();

            if (Boolean.TRUE.equals(item.getEverFinished())
                    && item.getShelfRefAt() != null && item.getFinishAt() != null) {
                int days = (int) Math.max(0, ChronoUnit.DAYS.between(
                        item.getShelfRefAt().toLocalDate(), item.getFinishAt().toLocalDate()));
                lags.add(days);
                if (days == 0) {
                    sameDay++;
                } else if (days <= 7) {
                    withinWeek++;
                } else if (days <= 30) {
                    withinMonth++;
                } else if (days <= 90) {
                    withinQuarter++;
                } else {
                    longer++;
                }
                if (words > 0) {
                    if (words < 150_000) {
                        shortDays.add(days);
                    } else if (words <= 250_000) {
                        mediumDays.add(days);
                    } else {
                        longDays.add(days);
                    }
                }
            }

            if (Boolean.TRUE.equals(item.getEverRead()) && seconds > 0 && words > 0) {
                speeds.add((seconds / 3600.0) / (words / 10_000.0));
            }

            if (Boolean.TRUE.equals(item.getEverRead()) && !Boolean.TRUE.equals(item.getEverFinished())) {
                abandonProgress.add(Math.max(0, Math.min(99, progress)));
                if (progress <= 10) {
                    b1++;
                } else if (progress <= 30) {
                    b2++;
                } else if (progress <= 50) {
                    b3++;
                } else if (progress <= 70) {
                    b4++;
                } else {
                    b5++;
                }
                if (item.getLastReadAt() != null) {
                    int days = (int) Math.max(0, ChronoUnit.DAYS.between(
                            item.getLastReadAt().toLocalDate(), today));
                    staleDays.add(days);
                    if (days > 90) {
                        staleOver90++;
                    }
                    if (days > 180) {
                        staleOver180++;
                    }
                }
            }
        }

        List<Batch> batches = batches(shelf);
        int[] cadence = cadence(shelf);
        long hourTotal = hours == null ? 0 : hours.stream()
                .mapToLong(h -> h.getSeconds() == null ? 0 : h.getSeconds()).sum();
        double top1 = 0;
        double top3 = 0;
        double morning = 0;
        double afternoon = 0;
        double evening = 0;
        double lateNight = 0;
        if (hourTotal > 0) {
            List<Integer> sorted = new ArrayList<>();
            for (PreferTime hour : hours) {
                sorted.add(hour.getSeconds() == null ? 0 : hour.getSeconds());
            }
            sorted.sort(Collections.reverseOrder());
            top1 = share(sorted.get(0), hourTotal);
            long top3Sum = 0;
            for (int i = 0; i < Math.min(3, sorted.size()); i++) {
                top3Sum += sorted.get(i);
            }
            top3 = share(top3Sum, hourTotal);
            long m = 0;
            long a = 0;
            long e = 0;
            long n = 0;
            for (PreferTime hour : hours) {
                int h = hour.getHourIndex() == null ? 0 : hour.getHourIndex();
                long s = hour.getSeconds() == null ? 0 : hour.getSeconds();
                if (h >= 6 && h < 12) {
                    m += s;
                } else if (h >= 12 && h < 18) {
                    a += s;
                } else if (h >= 18 && h < 23) {
                    e += s;
                } else {
                    n += s;
                }
            }
            morning = share(m, hourTotal);
            afternoon = share(a, hourTotal);
            evening = share(e, hourTotal);
            lateNight = share(n, hourTotal);
        }

        double hoursPer10k = medianDouble(speeds);
        int readDays = overall != null && overall.getReadDays() != null ? overall.getReadDays() : 0;
        long totalReadSeconds = overall != null && overall.getTotalReadTime() != null
                ? overall.getTotalReadTime()
                : shelf.stream().mapToLong(s -> s.getReadTimeSeconds() == null ? 0 : s.getReadTimeSeconds()).sum();
        int avgMinutes = readDays > 0 ? (int) (totalReadSeconds / readDays / 60) : 0;
        int daysFor200k = 0;
        if (avgMinutes > 0 && hoursPer10k > 0) {
            daysFor200k = (int) Math.max(1, Math.round(20 * hoursPer10k * 60 / avgMinutes));
        }

        int finishSpan = firstFinish == null ? 0 : (int) ChronoUnit.DAYS.between(firstFinish, lastFinish);
        double finishTop3 = 0;
        if (!finishByMonth.isEmpty()) {
            List<Integer> monthCounts = new ArrayList<>(finishByMonth.values());
            monthCounts.sort(Collections.reverseOrder());
            long top3Sum = 0;
            for (int i = 0; i < Math.min(3, monthCounts.size()); i++) {
                top3Sum += monthCounts.get(i);
            }
            finishTop3 = share(top3Sum, finishAgo.size());
        }

        return new Result(
                lags.size(), medianInt(lags),
                sameDay, withinWeek, withinMonth, withinQuarter, longer,
                shortDays.size(), medianInt(shortDays),
                mediumDays.size(), medianInt(mediumDays),
                longDays.size(), medianInt(longDays),
                speeds.size(), hoursPer10k,
                abandonProgress.size(), medianInt(abandonProgress),
                b1, b2, b3, b4, b5,
                batches,
                cadence[0], cadence[1], cadence[2],
                staleDays.size(), medianInt(staleDays), staleOver90, staleOver180,
                hourTotal, top1, top3, morning, afternoon, evening, lateNight,
                new ShelfAge(shelfAges.size(), medianInt(shelfAges),
                        shelfAges.isEmpty() ? 0 : Collections.max(shelfAges),
                        addedLast90, addedLast30, addMonths.size()),
                new FinishWindow(finishAgo.size(), finishSpan, finishTop3, finishedLast180, medianInt(finishAgo)),
                new Recency(openedAgo.size(), medianInt(openedAgo), openedLast30),
                new Pace(avgMinutes, daysFor200k));
    }

    private static List<Batch> batches(List<ShelfItem> shelf) {
        Map<YearMonth, int[]> grouped = new LinkedHashMap<>();
        for (ShelfItem item : shelf) {
            if (item.getShelfRefAt() == null) {
                continue;
            }
            YearMonth month = YearMonth.from(item.getShelfRefAt());
            int[] counts = grouped.computeIfAbsent(month, k -> new int[2]);
            counts[0]++;
            if (Boolean.TRUE.equals(item.getEverFinished())) {
                counts[1]++;
            }
        }
        return grouped.entrySet().stream()
                .filter(e -> e.getValue()[0] >= 3)
                .sorted((a, b) -> Integer.compare(b.getValue()[0], a.getValue()[0]))
                .limit(6)
                .map(e -> new Batch(e.getKey().toString(), e.getValue()[0], e.getValue()[1]))
                .toList();
    }

    /** 返回 {中位间隔, 最长间隔, 同一天读完多本的天数} */
    private static int[] cadence(List<ShelfItem> shelf) {
        Map<LocalDate, Integer> perDay = new LinkedHashMap<>();
        for (ShelfItem item : shelf) {
            if (item.getFinishAt() != null) {
                LocalDate day = item.getFinishAt().toLocalDate();
                perDay.merge(day, 1, Integer::sum);
            }
        }
        List<LocalDate> days = new ArrayList<>(perDay.keySet());
        Collections.sort(days);
        List<Integer> gaps = new ArrayList<>();
        for (int i = 1; i < days.size(); i++) {
            gaps.add((int) ChronoUnit.DAYS.between(days.get(i - 1), days.get(i)));
        }
        int multi = (int) perDay.values().stream().filter(v -> v >= 2).count();
        int max = gaps.isEmpty() ? 0 : Collections.max(gaps);
        return new int[]{medianInt(gaps), max, multi};
    }

    private static double share(long part, long total) {
        return Math.round(part * 1000.0 / total) / 10.0;
    }

    private static int medianInt(List<Integer> values) {
        if (values.isEmpty()) {
            return 0;
        }
        List<Integer> sorted = new ArrayList<>(values);
        Collections.sort(sorted);
        int mid = sorted.size() / 2;
        if (sorted.size() % 2 == 1) {
            return sorted.get(mid);
        }
        return (int) Math.round((sorted.get(mid - 1) + sorted.get(mid)) / 2.0);
    }

    private static double medianDouble(List<Double> values) {
        if (values.isEmpty()) {
            return 0;
        }
        List<Double> sorted = new ArrayList<>(values);
        Collections.sort(sorted);
        int mid = sorted.size() / 2;
        double median = sorted.size() % 2 == 1
                ? sorted.get(mid)
                : (sorted.get(mid - 1) + sorted.get(mid)) / 2.0;
        return Math.round(median * 10.0) / 10.0;
    }
}
