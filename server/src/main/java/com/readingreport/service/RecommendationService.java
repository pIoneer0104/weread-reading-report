package com.readingreport.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.readingreport.config.RecommendationProperties;
import com.readingreport.entity.Book;
import com.readingreport.entity.BookFeature;
import com.readingreport.entity.BookMeta;
import com.readingreport.entity.ShelfItem;
import com.readingreport.mapper.BookFeatureMapper;
import com.readingreport.mapper.BookMapper;
import com.readingreport.mapper.BookMetaMapper;
import com.readingreport.mapper.ShelfItemMapper;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * 书架内推荐：候选为加入书架但从未打开的书，按六因子打分并给出可回指字段的理由。
 */
@Service
public class RecommendationService {

    private static final List<String> CONTENT_DIMENSIONS = List.of("视角", "主题", "基调", "长度", "母题");
    private static final Pattern NATIONALITY = Pattern.compile("^[\\[（(]([^\\]）)]{1,6})[\\]）)]");

    private final ShelfItemMapper shelfItemMapper;
    private final BookMapper bookMapper;
    private final BookFeatureMapper bookFeatureMapper;
    private final BookMetaMapper bookMetaMapper;
    private final PreferenceVectorService preferenceVectorService;
    private final RecommendationProperties properties;

    public RecommendationService(ShelfItemMapper shelfItemMapper,
                                 BookMapper bookMapper,
                                 BookFeatureMapper bookFeatureMapper,
                                 BookMetaMapper bookMetaMapper,
                                 PreferenceVectorService preferenceVectorService,
                                 RecommendationProperties properties) {
        this.shelfItemMapper = shelfItemMapper;
        this.bookMapper = bookMapper;
        this.bookFeatureMapper = bookFeatureMapper;
        this.bookMetaMapper = bookMetaMapper;
        this.preferenceVectorService = preferenceVectorService;
        this.properties = properties;
    }

    public record Factor(String name, double value, double weight, double points) {
    }

    public record Reason(String text, String factRef) {
    }

    public record Recommendation(String bookId, String title, String author, double score,
                                 int shelfDays, String shelfBucket,
                                 List<Factor> factors, List<Reason> reasons) {
    }

    public record Result(int unopened, int excludedLongStay, int excludedLowQuality,
                         int scored, List<Recommendation> ranked) {
    }

    public Result recommend(long userId) {
        PreferenceVectorService.PreferenceProfile profile = preferenceVectorService.build(userId, false);

        Map<String, Book> books = bookMapper.selectList(null).stream()
                .collect(Collectors.toMap(Book::getBookId, b -> b, (a, b) -> a));
        Map<String, BookFeature> features = bookFeatureMapper.selectList(null).stream()
                .collect(Collectors.toMap(BookFeature::getBookId, f -> f, (a, b) -> a));
        Map<String, BookMeta> metas = bookMetaMapper.selectList(null).stream()
                .collect(Collectors.toMap(BookMeta::getBookId, m -> m, (a, b) -> a));

        List<ShelfItem> unopened = shelfItemMapper.selectList(new LambdaQueryWrapper<ShelfItem>()
                .eq(ShelfItem::getUserId, userId)
                .eq(ShelfItem::getEverRead, false)
                .eq(ShelfItem::getEverFinished, false));

        ScoringContext context = buildContext(profile);
        List<Recommendation> ranked = new ArrayList<>();
        int excluded = 0;
        int lowQuality = 0;

        for (ShelfItem item : unopened) {
            int shelfDays = shelfDays(item);
            if (properties.isExcludeLongStay()
                    && shelfDays >= 0 && shelfDays > properties.getLongStayDays()) {
                excluded++;
                continue;
            }
            Book book = books.get(item.getBookId());
            if (book == null) {
                continue;
            }
            if (properties.isFilterSuspiciousTitles() && isSuspiciousTitle(book.getTitle())) {
                lowQuality++;
                continue;
            }
            BookMeta meta = metas.get(item.getBookId());
            ranked.add(score(book.getBookId(), book.getTitle(), book.getAuthor(),
                    features.get(item.getBookId()),
                    meta == null ? null : meta.getWordCount(),
                    shelfDays, false, context));
        }

        ranked.sort(Comparator.comparingDouble(Recommendation::score).reversed()
                .thenComparingInt(r -> r.shelfDays() < 0 ? Integer.MAX_VALUE : r.shelfDays())
                .thenComparing(Recommendation::title));

        return new Result(unopened.size(), excluded, lowQuality, ranked.size(), ranked);
    }

    /** 书架内与联网检索共用同一套评分上下文，避免两条链路口径漂移 */
    public record ScoringContext(Map<String, Double> preferenceVector,
                                 Map<String, Double> themeWeights,
                                 Map<String, Double> lengthWeights,
                                 Set<String> preferredThemes,
                                 Set<String> preferredTones,
                                 Set<String> preferredMotifs,
                                 Map<String, Integer> authorCounts,
                                 Set<String> nationalities) {
    }

    public ScoringContext context(long userId) {
        return buildContext(preferenceVectorService.build(userId, false));
    }

    /** 复用已经算好的画像，避免联网检索链路重复查库 */
    public ScoringContext contextOf(PreferenceVectorService.PreferenceProfile profile) {
        return buildContext(profile);
    }

    /** 书架外候选：没有加入书架时间，也没有站内阅读记录，只按内容与作者打分 */
    public Recommendation scoreExternal(String bookId, String title, String author,
                                        BookFeature feature, Integer wordCount,
                                        ScoringContext context) {
        return score(bookId, title, author, feature, wordCount, -1, true, context);
    }

    private ScoringContext buildContext(PreferenceVectorService.PreferenceProfile profile) {
        Map<String, PreferenceVectorService.Dimension> dimensions = profile.dimensions();

        Map<String, Double> preferenceVector = new HashMap<>();
        for (String dimension : CONTENT_DIMENSIONS) {
            PreferenceVectorService.Dimension detail = dimensions.get(dimension);
            if (detail != null) {
                detail.normalized().forEach((label, weight) ->
                        preferenceVector.put(dimension + ":" + label, weight));
            }
        }

        Map<String, Double> themeWeights = weightsOf(dimensions, "主题");
        Map<String, Double> lengthWeights = weightsOf(dimensions, "长度");
        Set<String> preferredThemes = new LinkedHashSet<>(
                themeWeights.keySet().stream().limit(properties.getThemeTopK()).toList());
        Set<String> preferredTones = new LinkedHashSet<>(
                weightsOf(dimensions, "基调").keySet().stream()
                        .limit(properties.getToneTopK())
                        .toList());

        Map<String, Integer> authorCounts = new HashMap<>();
        Set<String> nationalities = new HashSet<>();
        for (PreferenceVectorService.BookWeight book : profile.books()) {
            for (String author : PreferenceVectorService.splitAuthors(book.author())) {
                String name = normalizeAuthorName(author);
                if (!name.isEmpty()) {
                    authorCounts.merge(name, 1, Integer::sum);
                }
                String nationality = nationality(author);
                if (!nationality.isEmpty()) {
                    nationalities.add(nationality);
                }
            }
        }

        Set<String> preferredMotifs = new LinkedHashSet<>(
                weightsOf(dimensions, "母题").keySet().stream()
                        .limit(properties.getMotifTopK())
                        .toList());

        return new ScoringContext(preferenceVector, themeWeights, lengthWeights,
                preferredThemes, preferredTones, preferredMotifs, authorCounts, nationalities);
    }

    private Map<String, Double> weightsOf(
            Map<String, PreferenceVectorService.Dimension> dimensions, String name) {
        PreferenceVectorService.Dimension dimension = dimensions.get(name);
        return dimension == null ? Map.of() : dimension.normalized();
    }

    private Recommendation score(String bookId, String title, String author,
                                 BookFeature feature, Integer wordCount,
                                 int shelfDays, boolean external, ScoringContext context) {
        List<String> themes = feature == null ? List.of()
                : preferenceVectorService.parseList(feature.getThemes());
        List<String> motifs = feature == null ? List.of()
                : preferenceVectorService.parseList(feature.getMotifTags());
        List<String> tones = feature == null ? List.of()
                : PreferenceVectorService.splitTone(feature.getTone());
        String perspective = feature == null ? "未知"
                : PreferenceVectorService.canonicalPerspective(feature.getPerspective());
        String length = feature == null ? "未知"
                : blankTo(feature.getLengthType(), "未知");

        double cosine = cosine(context.preferenceVector(),
                candidateVector(perspective, themes, tones, length, motifs));

        AuthorMatch authorMatch = authorMatch(author, context);
        Set<String> themeHits = intersect(themes, context.preferredThemes());
        Set<String> motifHits = intersect(motifs, context.preferredMotifs());
        Set<String> toneHits = intersect(tones, context.preferredTones());
        double themeScore = weightedCoverage(themes, context.themeWeights());
        double lengthScore = context.lengthWeights().getOrDefault(length, 0.0);
        int readability = wordCount != null && wordCount > 0 ? 1 : 0;

        double score = 100 * (properties.getCosWeight() * cosine
                + properties.getAuthorWeight() * authorMatch.value()
                + properties.getThemeWeight() * themeScore
                + properties.getLengthWeight() * lengthScore
                + properties.getToneWeight() * (toneHits.isEmpty() ? 0 : 1)
                + properties.getReadabilityWeight() * readability);

        List<Factor> factors = List.of(
                factor("内容相似度", cosine, properties.getCosWeight()),
                factor("作者重合", authorMatch.value(), properties.getAuthorWeight()),
                factor("主题重合", themeScore, properties.getThemeWeight()),
                factor("长度匹配", lengthScore, properties.getLengthWeight()),
                factor("基调一致", toneHits.isEmpty() ? 0 : 1, properties.getToneWeight()),
                factor("可读性", readability, properties.getReadabilityWeight()));

        List<Reason> reasons = reasons(authorMatch, wordCount, themeHits, motifHits, toneHits,
                length, lengthScore, cosine, shelfDays, readability, external);

        return new Recommendation(bookId, cleanTitle(title), author, round(score), shelfDays,
                external ? "external" : shelfBucket(shelfDays), factors, reasons);
    }

    private record AuthorMatch(double value, String matchedAuthor, int books, String nationality) {
    }

    private AuthorMatch authorMatch(String author, ScoringContext context) {
        if (author == null || author.isBlank()) {
            return new AuthorMatch(0, null, 0, null);
        }
        String sameNationality = null;
        for (String single : PreferenceVectorService.splitAuthors(author)) {
            String name = normalizeAuthorName(single);
            Integer books = context.authorCounts().get(name);
            if (books != null && books > 0) {
                return new AuthorMatch(1.0, name, books, null);
            }
            String nationality = nationality(single);
            if (!nationality.isEmpty() && context.nationalities().contains(nationality)) {
                sameNationality = nationality;
            }
        }
        return new AuthorMatch(sameNationality == null ? 0 : properties.getSameNationalityWeight(),
                null, 0, sameNationality);
    }

    private List<Reason> reasons(AuthorMatch author, Integer wordCount,
                                 Set<String> themeHits, Set<String> motifHits, Set<String> toneHits,
                                 String length, double lengthScore, double cosine,
                                 int shelfDays, int readability, boolean external) {
        List<Reason> reasons = new ArrayList<>();
        if (external) {
            reasons.add(new Reason("微信读书站内检索到，需二次确认库存", "store.search"));
        }
        if (author.value() >= 1.0) {
            reasons.add(new Reason("同作者（" + author.matchedAuthor() + "），已读 " + author.books() + " 本",
                    "book.author"));
        } else if (author.value() > 0) {
            reasons.add(new Reason("同国籍作者（" + author.nationality() + "），性别未采集，按 "
                    + String.format("%.1f", author.value()) + " 计", "book.author"));
        }
        if (!themeHits.isEmpty()) {
            reasons.add(new Reason("主题命中「" + String.join("、", themeHits) + "」",
                    "book_feature.themes"));
        }
        if (!motifHits.isEmpty()) {
            reasons.add(new Reason("母题命中「" + String.join("、", motifHits) + "」",
                    "book_feature.motif_tags"));
        }
        if (!toneHits.isEmpty()) {
            reasons.add(new Reason("基调延续「" + String.join("、", toneHits) + "」",
                    "book_feature.tone"));
        }
        if (lengthScore > 0) {
            reasons.add(new Reason("篇幅为「" + length + "」，占你阅读权重的 "
                    + Math.round(lengthScore * 100) + "%", "book_feature.length_type"));
        }
        reasons.add(new Reason("六维内容相似度 " + String.format("%.2f", cosine), "book_feature"));
        if (shelfDays >= 0) {
            String bucket = "short".equals(shelfBucket(shelfDays))
                    ? "，属于短滞留区（≤" + properties.getShortStayDays() + " 天）" : "";
            reasons.add(new Reason("加入书架 " + shelfDays + " 天仍未打开" + bucket,
                    "shelf_item.shelf_ref_at"));
        }
        if (readability == 1 && reasons.size() < 3) {
            reasons.add(new Reason("电子版约 "
                    + Math.round(wordCount / 10000.0) + " 万字，可直接阅读", "book_meta.word_count"));
        }
        return reasons.stream().limit(3).toList();
    }

    private Map<String, Double> candidateVector(String perspective, List<String> themes,
                                                List<String> tones, String length,
                                                List<String> motifs) {
        Map<String, Double> vector = new HashMap<>();
        putNormalized(vector, "视角", List.of(perspective));
        putNormalized(vector, "主题", themes);
        putNormalized(vector, "基调", tones);
        putNormalized(vector, "长度", List.of(length));
        putNormalized(vector, "母题", motifs);
        return vector;
    }

    private void putNormalized(Map<String, Double> vector, String dimension, List<String> labels) {
        List<String> distinct = labels.stream().filter(l -> l != null && !l.isBlank())
                .distinct().toList();
        if (distinct.isEmpty()) {
            return;
        }
        double unit = 1.0 / distinct.size();
        for (String label : distinct) {
            vector.put(dimension + ":" + label, unit);
        }
    }

    private double cosine(Map<String, Double> preference, Map<String, Double> candidate) {
        double dot = 0;
        double normPreference = 0;
        double normCandidate = 0;
        for (Map.Entry<String, Double> entry : preference.entrySet()) {
            normPreference += entry.getValue() * entry.getValue();
            Double other = candidate.get(entry.getKey());
            if (other != null) {
                dot += entry.getValue() * other;
            }
        }
        for (double value : candidate.values()) {
            normCandidate += value * value;
        }
        if (normPreference == 0 || normCandidate == 0) {
            return 0;
        }
        return dot / (Math.sqrt(normPreference) * Math.sqrt(normCandidate));
    }

    /** 主题标签高度分散，用加权覆盖率代替 Jaccard，避免被 10 个偏好标签稀释 */
    private double weightedCoverage(List<String> labels, Map<String, Double> weights) {
        if (labels.isEmpty() || weights.isEmpty()) {
            return 0;
        }
        double max = weights.values().stream().mapToDouble(Double::doubleValue).max().orElse(0);
        if (max <= 0) {
            return 0;
        }
        double sum = labels.stream()
                .distinct()
                .mapToDouble(label -> weights.getOrDefault(label, 0.0))
                .sum();
        return Math.min(1.0, sum / (labels.stream().distinct().count() * max));
    }

    private Set<String> intersect(List<String> labels, Set<String> preferred) {
        Set<String> hits = new LinkedHashSet<>();
        for (String label : labels) {
            if (preferred.contains(label)) {
                hits.add(label);
            }
        }
        return hits;
    }

    private Factor factor(String name, double value, double weight) {
        return new Factor(name, round(value), weight, round(100 * value * weight));
    }

    private int shelfDays(ShelfItem item) {
        if (item.getShelfRefAt() == null) {
            return -1;
        }
        return (int) ChronoUnit.DAYS.between(item.getShelfRefAt().toLocalDate(), LocalDate.now());
    }

    private String shelfBucket(int shelfDays) {
        if (shelfDays < 0) {
            return "unknown";
        }
        if (shelfDays <= properties.getShortStayDays()) {
            return "short";
        }
        return shelfDays > properties.getLongStayDays() ? "long" : "neutral";
    }

    public static boolean isSuspiciousTitle(String title) {
        if (title == null || title.isBlank()) {
            return false;
        }
        String lower = title.toLowerCase();
        if (lower.contains("z-library") || lower.contains("z-lib")
                || lower.contains("1lib") || lower.contains("libgen")) {
            return true;
        }
        return title.matches(".*\\d{8,}.*");
    }

    public static String normalizeAuthorName(String author) {
        if (author == null) {
            return "";
        }
        return author.trim()
                .replaceFirst("^[\\[（(][^\\]）)]{1,6}[\\]）)]", "")
                .replace("•", "·")
                .replaceAll("\\s+", "");
    }

    private static String nationality(String author) {
        if (author == null) {
            return "";
        }
        Matcher matcher = NATIONALITY.matcher(author.trim());
        return matcher.find() ? matcher.group(1) : "";
    }

    private static String blankTo(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value.trim();
    }

    private static String cleanTitle(String title) {
        if (title == null) {
            return "未知书名";
        }
        String cleaned = title.replaceAll("【[^】]*】", "")
                .replaceAll("\\.txt$", "")
                .replaceAll("\\s+", " ")
                .trim();
        if (cleaned.isEmpty()) {
            cleaned = title;
        }
        return cleaned.length() <= 40 ? cleaned : cleaned.substring(0, 40) + "…";
    }

    private static double round(double value) {
        return Math.round(value * 1000) / 1000.0;
    }
}
