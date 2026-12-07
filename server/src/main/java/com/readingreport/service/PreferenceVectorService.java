package com.readingreport.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.readingreport.client.DeepSeekClient;
import com.readingreport.config.PreferenceProperties;
import com.readingreport.entity.Book;
import com.readingreport.entity.BookFeature;
import com.readingreport.entity.ShelfItem;
import com.readingreport.mapper.BookFeatureMapper;
import com.readingreport.mapper.BookMapper;
import com.readingreport.mapper.ShelfItemMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;

/**
 * 偏好向量聚合：按行为权重把每本书的内容特征累加成六维分布，
 * 再算母题覆盖率与按读完年份的偏好迁移。
 */
@Service
public class PreferenceVectorService {

    private static final Logger log = LoggerFactory.getLogger(PreferenceVectorService.class);

    private static final List<String> DIMENSIONS = List.of("视角", "主题", "基调", "长度", "母题", "作者");
    private static final String MOTIF_SYSTEM_PROMPT = """
            你是阅读偏好分析助手，任务只有一件：把给定的母题标签归纳成一句中文短语。
            规则：
            1. 只能使用给定标签的含义，不得引入新的主题、书名、作者或数字；
            2. 只输出一句话，不超过 30 个字，不要引号、不要解释、不要列表；
            3. 如果标签之间没有共同点，就组合最靠前的两个标签，不要强行拔高。
            """;

    private final ShelfItemMapper shelfItemMapper;
    private final BookMapper bookMapper;
    private final BookFeatureMapper bookFeatureMapper;
    private final DeepSeekClient deepSeekClient;
    private final PreferenceProperties properties;
    private final ObjectMapper objectMapper;

    public PreferenceVectorService(ShelfItemMapper shelfItemMapper,
                                   BookMapper bookMapper,
                                   BookFeatureMapper bookFeatureMapper,
                                   DeepSeekClient deepSeekClient,
                                   PreferenceProperties properties,
                                   ObjectMapper objectMapper) {
        this.shelfItemMapper = shelfItemMapper;
        this.bookMapper = bookMapper;
        this.bookFeatureMapper = bookFeatureMapper;
        this.deepSeekClient = deepSeekClient;
        this.properties = properties;
        this.objectMapper = objectMapper;
    }

    public record BookWeight(String bookId, String title, String author, double weight,
                             String reason, int finishYear, int versions) {
    }

    public record Dimension(String name, Map<String, Double> normalized) {
    }

    public record MotifCoverage(String tag, int hits, int total, double coverage) {
    }

    public record YearComparison(int earlierYear, int laterYear, int earlierBooks, int laterBooks,
                                 double cosine, String summary) {
    }

    public record PreferenceProfile(double totalWeight, int weightedBooks, int weightedRecords,
                                    Map<String, Dimension> dimensions,
                                    List<BookWeight> books,
                                    List<MotifCoverage> motifCandidates,
                                    boolean motifRelaxed,
                                    String motifSentence,
                                    List<String> motifEvidence,
                                    String motifError,
                                    YearComparison yearComparison,
                                    List<String> highlights) {
    }

    public PreferenceProfile build(long userId, boolean nameMotif) {
        List<ShelfItem> shelf = shelfItemMapper.selectList(
                new LambdaQueryWrapper<ShelfItem>().eq(ShelfItem::getUserId, userId));
        if (shelf.isEmpty()) {
            throw new IllegalStateException("还没有同步阅读数据，请先同步书架数据");
        }

        Map<String, Book> bookMap = new HashMap<>();
        for (Book book : bookMapper.selectList(null)) {
            bookMap.put(book.getBookId(), book);
        }
        Map<String, BookFeature> featureMap = new HashMap<>();
        for (BookFeature feature : bookFeatureMapper.selectList(null)) {
            featureMap.put(feature.getBookId(), feature);
        }

        List<BookWeight> weighted = new ArrayList<>();
        for (ShelfItem item : shelf) {
            Weight weight = weightOf(item);
            if (weight.value <= 0) {
                continue;
            }
            Book book = bookMap.get(item.getBookId());
            weighted.add(new BookWeight(
                    item.getBookId(),
                    cleanTitle(book == null ? null : book.getTitle()),
                    book == null || book.getAuthor() == null ? "未知作者" : book.getAuthor().trim(),
                    weight.value,
                    weight.reason,
                    item.getFinishAt() == null ? 0 : item.getFinishAt().getYear(),
                    1));
        }
        List<BookWeight> books = dedupeByTitle(weighted);

        Map<String, Dimension> dimensions = aggregate(books, featureMap);

        List<BookWeight> strong = books.stream()
                .filter(b -> b.weight() >= properties.getMotifMinWeight())
                .sorted(Comparator.comparingDouble(BookWeight::weight).reversed())
                .toList();
        MotifMining mining = mineMotifs(strong, featureMap);
        List<String> evidence = collectEvidence(mining.candidates(), strong, featureMap);

        String motifSentence = null;
        String motifError = null;
        if (nameMotif && !mining.candidates().isEmpty()) {
            try {
                motifSentence = nameMotif(mining.candidates(), evidence);
            } catch (RuntimeException e) {
                log.warn("母题命名失败：{}", e.getMessage());
                motifError = e.getMessage();
            }
        }

        YearComparison yearComparison = compareYears(books, featureMap);
        List<String> highlights = buildHighlights(dimensions, motifSentence, yearComparison);

        return new PreferenceProfile(
                books.stream().mapToDouble(BookWeight::weight).sum(),
                books.size(),
                weighted.size(),
                dimensions,
                books,
                mining.candidates(),
                mining.relaxed(),
                motifSentence,
                evidence,
                motifError,
                yearComparison,
                highlights);
    }

    private record Weight(double value, String reason) {
    }

    private Weight weightOf(ShelfItem item) {
        int progress = item.getReadingProgress() == null ? 0 : item.getReadingProgress();
        if (Boolean.TRUE.equals(item.getEverFinished())) {
            return new Weight(properties.getWeightFinished(), "读完");
        }
        if (progress >= properties.getProgressThreshold()) {
            return new Weight(properties.getWeightProgress(), "读到 " + progress + "%");
        }
        int marks = nz(item.getBookmarkCount()) + nz(item.getNoteCount());
        if (marks > 0) {
            return new Weight(properties.getWeightMarked(), "划线/笔记 " + marks + " 条");
        }
        if (Boolean.TRUE.equals(item.getEverRead())) {
            return new Weight(properties.getWeightLight(), "读过一点");
        }
        return new Weight(0, "未打开");
    }

    /** 同一本书的多个版本只算一次，取权重最高的版本，避免换版本把偏好放大一倍 */
    private List<BookWeight> dedupeByTitle(List<BookWeight> books) {
        Map<String, BookWeight> best = new LinkedHashMap<>();
        Map<String, Integer> versions = new HashMap<>();
        for (BookWeight book : books) {
            String key = normalizeTitle(book.title());
            versions.merge(key, 1, Integer::sum);
            BookWeight previous = best.get(key);
            boolean better = previous == null
                    || book.weight() > previous.weight()
                    || (book.weight() == previous.weight()
                        && previous.finishYear() == 0 && book.finishYear() != 0);
            if (better) {
                best.put(key, book);
            }
        }
        List<BookWeight> result = new ArrayList<>();
        best.forEach((key, book) -> result.add(new BookWeight(
                book.bookId(), book.title(), book.author(), book.weight(), book.reason(),
                book.finishYear(), versions.getOrDefault(key, 1))));
        return result;
    }

    private Map<String, Dimension> aggregate(List<BookWeight> books, Map<String, BookFeature> features) {
        Map<String, Map<String, Double>> scores = new LinkedHashMap<>();
        for (String dimension : DIMENSIONS) {
            scores.put(dimension, new HashMap<>());
        }

        for (BookWeight book : books) {
            BookFeature feature = features.get(book.bookId());
            if (feature == null) {
                continue;
            }
            add(scores.get("视角"), canonicalPerspective(feature.getPerspective()), book.weight());
            addAll(scores.get("主题"), parseList(feature.getThemes()), book.weight());
            addAll(scores.get("基调"), splitTone(feature.getTone()), book.weight());
            add(scores.get("长度"), blankTo(feature.getLengthType(), "未知"), book.weight());
            addAll(scores.get("母题"), parseList(feature.getMotifTags()), book.weight());
            addAll(scores.get("作者"), splitAuthors(book.author()), book.weight());
        }

        Map<String, Dimension> result = new LinkedHashMap<>();
        for (String dimension : DIMENSIONS) {
            Map<String, Double> raw = scores.get(dimension);
            double sum = raw.values().stream().mapToDouble(Double::doubleValue).sum();
            Map<String, Double> normalized = raw.entrySet().stream()
                    .sorted(Map.Entry.<String, Double>comparingByValue().reversed())
                    .collect(Collectors.toMap(
                            Map.Entry::getKey,
                            e -> sum > 0 ? e.getValue() / sum : 0,
                            (a, b) -> a,
                            LinkedHashMap::new));
            result.put(dimension, new Dimension(dimension, normalized));
        }
        return result;
    }

    private record MotifMining(List<MotifCoverage> candidates, boolean relaxed) {
    }

    private MotifMining mineMotifs(List<BookWeight> strongBooks, Map<String, BookFeature> features) {
        Map<String, Integer> hits = new HashMap<>();
        int total = 0;
        for (BookWeight book : strongBooks) {
            BookFeature feature = features.get(book.bookId());
            if (feature == null) {
                continue;
            }
            List<String> tags = parseList(feature.getMotifTags());
            if (tags.isEmpty()) {
                continue;
            }
            total++;
            for (String tag : new HashSet<>(tags)) {
                hits.merge(tag, 1, Integer::sum);
            }
        }
        if (total == 0) {
            return new MotifMining(List.of(), false);
        }

        int denominator = total;
        List<MotifCoverage> all = hits.entrySet().stream()
                .map(e -> new MotifCoverage(e.getKey(), e.getValue(), denominator,
                        e.getValue() / (double) denominator))
                .sorted(Comparator.comparingDouble(MotifCoverage::coverage).reversed()
                        .thenComparing(Comparator.comparingInt(MotifCoverage::hits).reversed()))
                .toList();

        List<MotifCoverage> candidates = all.stream()
                .filter(c -> c.coverage() >= properties.getMotifCoverageThreshold())
                .toList();
        if (!candidates.isEmpty()) {
            return new MotifMining(candidates, false);
        }
        return new MotifMining(all.stream().limit(properties.getMotifFallbackTopN()).toList(), true);
    }

    private List<String> collectEvidence(List<MotifCoverage> candidates,
                                         List<BookWeight> strongBooks,
                                         Map<String, BookFeature> features) {
        Set<String> tags = candidates.stream().map(MotifCoverage::tag).collect(Collectors.toSet());
        LinkedHashSet<String> evidence = new LinkedHashSet<>();
        for (BookWeight book : strongBooks) {
            BookFeature feature = features.get(book.bookId());
            if (feature == null) {
                continue;
            }
            List<String> bookTags = parseList(feature.getMotifTags());
            if (bookTags.stream().noneMatch(tags::contains)) {
                continue;
            }
            String snippet = firstNonBlank(
                    evidenceField(feature.getEvidence(), "mark"),
                    evidenceField(feature.getEvidence(), "intro"));
            if (snippet != null) {
                evidence.add(truncate(snippet.replaceAll("\\s+", " ").trim(), 80));
            }
            if (evidence.size() >= 5) {
                break;
            }
        }
        return new ArrayList<>(evidence);
    }

    private String nameMotif(List<MotifCoverage> candidates, List<String> evidence) {
        String tags = candidates.stream().map(MotifCoverage::tag).collect(Collectors.joining("、"));
        StringBuilder prompt = new StringBuilder("候选母题标签（按覆盖率排序）：").append(tags).append('\n');
        if (!evidence.isEmpty()) {
            prompt.append("用户划线/简介摘录：\n");
            for (String line : evidence) {
                prompt.append("- ").append(line).append('\n');
            }
        }
        prompt.append("请输出一句母题命名。");

        DeepSeekClient.Completion completion = deepSeekClient.chat(
                MOTIF_SYSTEM_PROMPT, prompt.toString(), null, 0.3);
        String text = completion.content().trim()
                .replaceAll("^[\"'“”‘’《》\\s]+|[\"'“”‘’《》\\s]+$", "")
                .replaceAll("^(母题|命名|核心母题)\\s*[：:]\\s*", "");
        return truncate(text, 60);
    }

    private YearComparison compareYears(List<BookWeight> books, Map<String, BookFeature> features) {
        Map<Integer, List<BookWeight>> byYear = new TreeMap<>();
        for (BookWeight book : books) {
            if (book.finishYear() > 0) {
                byYear.computeIfAbsent(book.finishYear(), k -> new ArrayList<>()).add(book);
            }
        }
        List<Integer> years = byYear.entrySet().stream()
                .filter(e -> e.getValue().size() >= properties.getYearMinBooks())
                .map(Map.Entry::getKey)
                .sorted()
                .toList();
        if (years.size() < 2) {
            return null;
        }

        int earlier = years.get(years.size() - 2);
        int later = years.get(years.size() - 1);
        Map<String, Dimension> earlierDimensions = aggregate(byYear.get(earlier), features);
        Map<String, Dimension> laterDimensions = aggregate(byYear.get(later), features);
        double cosine = cosine(flatten(earlierDimensions), flatten(laterDimensions));

        String earlierPerspective = topLabel(earlierDimensions, "视角", 1);
        String laterPerspective = topLabel(laterDimensions, "视角", 1);
        String earlierLength = topLabel(earlierDimensions, "长度", 1);
        String laterLength = topLabel(laterDimensions, "长度", 1);
        String perspectiveShift = earlierPerspective.equals(laterPerspective)
                ? "视角仍是「" + laterPerspective + "」"
                : "视角转为「" + laterPerspective + "」";
        String lengthShift = earlierLength.equals(laterLength)
                ? "篇幅仍是「" + laterLength + "」"
                : "篇幅转为「" + laterLength + "」";

        String summary = String.format(
                "%d 年读完 %d 本，视角以「%s」为主、篇幅以「%s」为主，主题多在%s，反复绕不开%s；"
                        + "%d 年读完 %d 本，%s、%s，主题在%s，母题仍是%s。%s",
                earlier, byYear.get(earlier).size(), earlierPerspective, earlierLength,
                topLabels(earlierDimensions, "主题", 2), topLabels(earlierDimensions, "母题", 2),
                later, byYear.get(later).size(), perspectiveShift, lengthShift,
                topLabels(laterDimensions, "主题", 2), topLabels(laterDimensions, "母题", 2),
                describeChange(cosine));
        return new YearComparison(earlier, later, byYear.get(earlier).size(),
                byYear.get(later).size(), cosine, summary);
    }

    private Map<String, Double> flatten(Map<String, Dimension> dimensions) {
        Map<String, Double> flat = new HashMap<>();
        dimensions.forEach((name, dimension) ->
                dimension.normalized().forEach((label, value) -> flat.put(name + ":" + label, value)));
        return flat;
    }

    private double cosine(Map<String, Double> a, Map<String, Double> b) {
        double dot = 0;
        double normA = 0;
        double normB = 0;
        for (Map.Entry<String, Double> entry : a.entrySet()) {
            normA += entry.getValue() * entry.getValue();
            Double other = b.get(entry.getKey());
            if (other != null) {
                dot += entry.getValue() * other;
            }
        }
        for (double value : b.values()) {
            normB += value * value;
        }
        if (normA == 0 || normB == 0) {
            return 0;
        }
        return dot / (Math.sqrt(normA) * Math.sqrt(normB));
    }

    /** 把余弦值翻成一句口语化的「变了多少」，正文里不出现相似度这类术语和具体数值。 */
    private String describeChange(double cosine) {
        if (cosine >= 0.85) {
            return "两年的口味整体很接近，几乎没怎么变。";
        }
        if (cosine >= 0.70) {
            return "两年的口味大体延续，但已经能看出转向。";
        }
        if (cosine >= 0.50) {
            return "两年的口味有明显变化，像是在往另一条路上走。";
        }
        return "两年的口味几乎换了一条路。";
    }

    private List<String> buildHighlights(Map<String, Dimension> dimensions,
                                         String motifSentence,
                                         YearComparison yearComparison) {
        List<String> lines = new ArrayList<>();
        for (String name : DIMENSIONS) {
            Dimension dimension = dimensions.get(name);
            if (dimension == null || dimension.normalized().isEmpty()) {
                continue;
            }
            String content = dimension.normalized().entrySet().stream()
                    .limit(4)
                    .map(e -> e.getKey() + " " + Math.round(e.getValue() * 100) + "%")
                    .collect(Collectors.joining("、"));
            lines.add(name + "：" + content);
        }
        lines.add("母题句：" + (motifSentence == null ? "候选不足，未命名" : motifSentence));
        lines.add("偏好迁移：" + (yearComparison == null
                ? "读完年份不足两年，无法比较" : yearComparison.summary()));
        return lines;
    }

    private void add(Map<String, Double> scores, String label, double weight) {
        scores.merge(label, weight, Double::sum);
    }

    private void addAll(Map<String, Double> scores, List<String> labels, double weight) {
        for (String label : new HashSet<>(labels)) {
            add(scores, label, weight);
        }
    }

    public List<String> parseList(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            List<String> values = objectMapper.readValue(json, new TypeReference<List<String>>() {
            });
            return values.stream()
                    .filter(Objects::nonNull)
                    .map(String::trim)
                    .filter(s -> !s.isEmpty())
                    .distinct()
                    .toList();
        } catch (Exception e) {
            return List.of();
        }
    }

    private String evidenceField(String json, String key) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            JsonNode node = objectMapper.readTree(json).path(key);
            return node.isMissingNode() || node.isNull() ? null : node.asText(null);
        } catch (Exception e) {
            return null;
        }
    }

    public static List<String> splitTone(String tone) {
        if (tone == null || tone.isBlank()) {
            return List.of();
        }
        return Arrays.stream(tone.split("[、，,;；/]"))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .distinct()
                .toList();
    }

    public static List<String> splitAuthors(String author) {
        if (author == null || author.isBlank()) {
            return List.of("未知作者");
        }
        List<String> authors = Arrays.stream(author.split("[、/]"))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .distinct()
                .toList();
        return authors.isEmpty() ? List.of("未知作者") : authors;
    }

    public static String canonicalPerspective(String perspective) {
        if (perspective == null || perspective.isBlank()) {
            return "未知";
        }
        if (perspective.contains("多视角") || perspective.contains("轮唱") || perspective.contains("群像")) {
            return "多视角";
        }
        if (perspective.contains("第一人称")) {
            return "第一人称";
        }
        if (perspective.contains("第三人称") || perspective.contains("全知") || perspective.contains("限知")) {
            return "第三人称";
        }
        return perspective.trim();
    }

    private String topLabel(Map<String, Dimension> dimensions, String name, int rank) {
        Dimension dimension = dimensions.get(name);
        if (dimension == null || dimension.normalized().isEmpty()) {
            return "无";
        }
        List<String> labels = new ArrayList<>(dimension.normalized().keySet());
        return labels.get(Math.min(rank - 1, labels.size() - 1));
    }

    private String topLabels(Map<String, Dimension> dimensions, String name, int count) {
        Dimension dimension = dimensions.get(name);
        if (dimension == null || dimension.normalized().isEmpty()) {
            return "无";
        }
        return dimension.normalized().keySet().stream()
                .limit(count)
                .collect(Collectors.joining("、"));
    }

    private static String firstNonBlank(String first, String second) {
        if (first != null && !first.isBlank()) {
            return first;
        }
        return second != null && !second.isBlank() ? second : null;
    }

    private static String blankTo(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value.trim();
    }

    private static int nz(Integer value) {
        return value == null ? 0 : value;
    }

    private static String cleanTitle(String title) {
        if (title == null) {
            return "未知书名";
        }
        String cleaned = title.replaceAll("【[^】]*】", "")
                .replaceAll("\\.txt$", "")
                .replaceAll("\\s+", " ")
                .trim();
        return truncate(cleaned.isEmpty() ? title : cleaned, 40);
    }

    private static String normalizeTitle(String title) {
        if (title == null) {
            return "";
        }
        int idx = firstBracketIndex(title);
        String base = idx > 1 ? title.substring(0, idx) : title;
        return base.replaceAll("[^\\u4e00-\\u9fa5a-zA-Z0-9]", "").toLowerCase();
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

    private static String truncate(String text, int max) {
        return text.length() <= max ? text : text.substring(0, max) + "…";
    }
}
