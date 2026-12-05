package com.readingreport.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.readingreport.client.DeepSeekClient;
import com.readingreport.client.WeReadClient;
import com.readingreport.config.RecommendationProperties;
import com.readingreport.entity.BookFeature;
import com.readingreport.entity.ShelfItem;
import com.readingreport.mapper.ShelfItemMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 联网检索层：用偏好画像生成检索词，去微信读书站内搜索书架外的候选，
 * 再用与书架内推荐完全相同的六因子模型排序。
 * <p>
 * 站外书没有加入书架时间与站内阅读记录，内容特征只能现场抽取；
 * 抽取结果按 bookId 缓存在内存里，避免同一次进程内重复调用模型。
 */
@Service
public class SearchRecommendationService {

    private static final Logger log = LoggerFactory.getLogger(SearchRecommendationService.class);

    private static final String EXTRACT_VERSION = "search-v1";
    private static final int MIN_CHAPTER_WORDS = 500;
    private static final int MAX_CHAPTER_TITLES = 20;
    private static final int INTRO_MAX_CHARS = 300;

    private static final String EXTRACT_SYSTEM_PROMPT = """
            你是书籍内容特征抽取器。只能依据用户提供的材料判断，
            不得根据书名联想或外部记忆补充内容。材料不足时降低 confidence，不要编造。只输出 JSON。
            """;

    private static final String EXTRACT_PROMPT_TEMPLATE = """
            请根据以下材料，为这本书抽取结构化特征。

            【书目】
            书名：%s
            作者：%s
            分类：%s
            体量：约 %d 字

            【官方简介】
            %s

            【章节标题（仅列出前 %d 个，不代表全书章数）】
            %s

            【输出要求】
            严格输出一个 JSON 对象，不要 markdown 代码块，不要任何解释文字：
            {
              "perspective": "第一人称/第三人称限知/全知/群像/多视角，不超过 12 字",
              "themes": ["2-4 个主题标签，名词短语"],
              "tone": "2-4 个词描述情感基调，用顿号分隔",
              "length_type": "只能是 短章/中篇/长篇/短篇集/合集 之一",
              "motif_tags": ["1-3 个隐性母题"],
              "confidence": 0.0 到 1.0 之间的小数
            }

            判断规则：
            1. 章节标题只是样本，不要推断总章数，也不要编造未给出的章节；
            2. 短篇集看章节是否各自独立成篇，章节多不等于短篇集；
            3. themes 和 motif_tags 用中文，避免空泛词（如 人生、人性）；
            4. 简介被截断时不要猜测后半部分。
            """;

    private final WeReadClient weReadClient;
    private final DeepSeekClient deepSeekClient;
    private final RecommendationService recommendationService;
    private final PreferenceVectorService preferenceVectorService;
    private final ShelfItemMapper shelfItemMapper;
    private final RecommendationProperties properties;
    private final ObjectMapper objectMapper;

    private final Map<String, BookFeature> featureCache = new ConcurrentHashMap<>();

    public SearchRecommendationService(WeReadClient weReadClient,
                                       DeepSeekClient deepSeekClient,
                                       RecommendationService recommendationService,
                                       PreferenceVectorService preferenceVectorService,
                                       ShelfItemMapper shelfItemMapper,
                                       RecommendationProperties properties,
                                       ObjectMapper objectMapper) {
        this.weReadClient = weReadClient;
        this.deepSeekClient = deepSeekClient;
        this.recommendationService = recommendationService;
        this.preferenceVectorService = preferenceVectorService;
        this.shelfItemMapper = shelfItemMapper;
        this.properties = properties;
        this.objectMapper = objectMapper;
    }

    public record Hit(String bookId, String title, String author, int readingCount, int rating,
                      Set<String> keywords) {
    }

    public record Item(String bookId, String title, String author, String category,
                       int readingCount, Integer wordCount, boolean needStockCheck,
                       List<String> matchedKeywords,
                       RecommendationService.Recommendation recommendation) {
    }

    public record Result(List<String> keywords, int searchedBooks, int uniqueBooks,
                         int excludedShelf, int excludedFinished, int excludedAuthor,
                         int excludedLowQuality, int excludedCategory,
                         int extractionFailed, int scored,
                         List<Item> items) {
    }

    public Result recommend(long userId, int candidateLimit, int topN) {
        PreferenceVectorService.PreferenceProfile profile =
                preferenceVectorService.build(userId, false);
        List<String> keywords = buildKeywords(profile);

        SearchOutcome outcome = search(keywords);
        Map<String, Hit> hits = outcome.hits();

        Set<String> shelfIds = new HashSet<>();
        Set<String> finishedIds = new HashSet<>();
        for (ShelfItem item : shelfItemMapper.selectList(
                new LambdaQueryWrapper<ShelfItem>().eq(ShelfItem::getUserId, userId))) {
            shelfIds.add(item.getBookId());
            if (Boolean.TRUE.equals(item.getEverFinished())) {
                finishedIds.add(item.getBookId());
            }
        }
        Set<String> readAuthors = new HashSet<>();
        for (PreferenceVectorService.BookWeight book : profile.books()) {
            for (String author : PreferenceVectorService.splitAuthors(book.author())) {
                String name = RecommendationService.normalizeAuthorName(author);
                if (!name.isEmpty()) {
                    readAuthors.add(name);
                }
            }
        }

        int excludedShelf = 0;
        int excludedFinished = 0;
        int excludedAuthor = 0;
        int excludedLowQuality = 0;
        List<Hit> candidates = new ArrayList<>();
        for (Hit hit : hits.values()) {
            if (finishedIds.contains(hit.bookId())) {
                excludedFinished++;
                continue;
            }
            if (shelfIds.contains(hit.bookId())) {
                excludedShelf++;
                continue;
            }
            if (RecommendationService.isSuspiciousTitle(hit.title())) {
                excludedLowQuality++;
                continue;
            }
            if (readAuthors.contains(RecommendationService.normalizeAuthorName(hit.author()))) {
                excludedAuthor++;
                continue;
            }
            candidates.add(hit);
        }

        int limit = candidateLimit > 0 ? candidateLimit : properties.getExternalCandidateLimit();
        candidates.sort(Comparator.comparingInt(Hit::readingCount).reversed()
                .thenComparing(Comparator.comparingInt(Hit::rating).reversed())
                .thenComparing(Hit::title));
        List<Hit> shortlist = candidates.stream().limit(limit).toList();

        RecommendationService.ScoringContext context = recommendationService.contextOf(profile);
        List<Item> items = new ArrayList<>();
        int extractionFailed = 0;
        int excludedCategory = 0;
        for (Hit hit : shortlist) {
            try {
                JsonNode info = weReadClient.call("/book/info", Map.of("bookId", hit.bookId()));
                JsonNode chapters = weReadClient.call("/book/chapterinfo",
                        Map.of("bookId", hit.bookId()));

                String title = info.path("title").asText(hit.title());
                String author = info.path("author").asText(hit.author());
                String category = info.path("category").asText("");
                if (!categoryAllowed(category)) {
                    excludedCategory++;
                    continue;
                }
                String intro = normalizeIntro(info.path("intro").asText(""));

                ChapterStats stats = chapterStats(chapters);
                BookFeature feature = featureOf(hit.bookId(), title, author, category, intro, stats);
                if (feature == null) {
                    extractionFailed++;
                }

                RecommendationService.Recommendation recommendation =
                        recommendationService.scoreExternal(hit.bookId(), title, author,
                                feature, stats.totalWords(), context);
                items.add(new Item(hit.bookId(), recommendation.title(), author, category,
                        hit.readingCount(), stats.totalWords() > 0 ? stats.totalWords() : null,
                        true, new ArrayList<>(hit.keywords()), recommendation));
            } catch (RuntimeException e) {
                extractionFailed++;
                log.warn("书架外候选处理失败 bookId={} title={}：{}",
                        hit.bookId(), hit.title(), e.getMessage());
            }
        }

        items.sort(Comparator.comparingDouble(
                (Item item) -> item.recommendation().score()).reversed()
                .thenComparing(Item::title));

        return new Result(keywords, outcome.rawBooks(), hits.size(), excludedShelf, excludedFinished,
                excludedAuthor, excludedLowQuality, excludedCategory, extractionFailed, items.size(),
                items.stream().limit(topN).toList());
    }

    private boolean categoryAllowed(String category) {
        String keyword = properties.getExternalCategoryKeyword();
        return keyword == null || keyword.isBlank() || category.contains(keyword);
    }

    /** 检索词只用内容词：母题、主题、基调。视角与篇幅是过滤条件，不是好的搜索词 */
    private List<String> buildKeywords(PreferenceVectorService.PreferenceProfile profile) {
        List<String> motifs = topLabels(profile, "母题", 3);
        List<String> themes = topLabels(profile, "主题", 3);
        List<String> tones = topLabels(profile, "基调", 2);

        LinkedHashSet<String> keywords = new LinkedHashSet<>();
        if (motifs.size() >= 2) {
            keywords.add(motifs.get(0) + " " + motifs.get(1));
        }
        if (themes.size() >= 2) {
            keywords.add(themes.get(0) + " " + themes.get(1));
        }
        if (!motifs.isEmpty() && !tones.isEmpty()) {
            keywords.add(motifs.get(0) + " " + tones.get(0));
        }
        if (!themes.isEmpty() && !tones.isEmpty()) {
            keywords.add(themes.get(0) + " " + tones.get(0));
        }
        if (motifs.size() >= 2 && !themes.isEmpty()) {
            keywords.add(motifs.get(1) + " " + themes.get(0));
        }
        return keywords.stream()
                .filter(k -> !k.contains("未知"))
                .limit(properties.getKeywordLimit())
                .toList();
    }

    private List<String> topLabels(PreferenceVectorService.PreferenceProfile profile,
                                   String dimension, int count) {
        PreferenceVectorService.Dimension detail = profile.dimensions().get(dimension);
        if (detail == null || detail.normalized().isEmpty()) {
            return List.of();
        }
        return detail.normalized().keySet().stream().limit(count).toList();
    }

    private record SearchOutcome(int rawBooks, Map<String, Hit> hits) {
    }

    private SearchOutcome search(List<String> keywords) {
        Map<String, Hit> hits = new LinkedHashMap<>();
        int rawBooks = 0;
        for (String keyword : keywords) {
            JsonNode data = weReadClient.call("/store/search", Map.of("keyword", keyword));
            for (JsonNode group : data.path("results")) {
                for (JsonNode node : group.path("books")) {
                    rawBooks++;
                    JsonNode info = node.path("bookInfo");
                    String bookId = info.path("bookId").asText("");
                    String title = info.path("title").asText("");
                    if (bookId.isEmpty() || title.isEmpty() || info.path("soldout").asInt(0) != 0) {
                        continue;
                    }
                    int readingCount = node.path("readingCount").asInt(0);
                    int rating = info.path("newRating").asInt(0);
                    Hit previous = hits.get(bookId);
                    if (previous == null) {
                        Set<String> matched = new LinkedHashSet<>();
                        matched.add(keyword);
                        hits.put(bookId, new Hit(bookId, title, info.path("author").asText(""),
                                readingCount, rating, matched));
                    } else {
                        previous.keywords().add(keyword);
                        if (readingCount > previous.readingCount()) {
                            hits.put(bookId, new Hit(bookId, title, previous.author(),
                                    readingCount, rating, previous.keywords()));
                        }
                    }
                }
            }
        }
        return new SearchOutcome(rawBooks, hits);
    }

    private record ChapterStats(int totalWords, List<String> titles) {
    }

    private ChapterStats chapterStats(JsonNode chapters) {
        int totalWords = 0;
        List<String> titles = new ArrayList<>();
        for (JsonNode chapter : chapters.path("chapters")) {
            int words = chapter.path("wordCount").asInt(0);
            if (words < MIN_CHAPTER_WORDS) {
                continue;
            }
            totalWords += words;
            if (titles.size() < MAX_CHAPTER_TITLES) {
                titles.add(chapter.path("title").asText(""));
            }
        }
        return new ChapterStats(totalWords, titles);
    }

    private BookFeature featureOf(String bookId, String title, String author, String category,
                                  String intro, ChapterStats stats) {
        BookFeature cached = featureCache.get(bookId);
        if (cached != null) {
            return cached;
        }
        if (intro.isBlank() && stats.titles().isEmpty()) {
            return null;
        }
        try {
            String prompt = String.format(EXTRACT_PROMPT_TEMPLATE, title, author,
                    category.isBlank() ? "未提供" : category, stats.totalWords(),
                    intro.isBlank() ? "（无）" : intro,
                    stats.titles().size(), String.join("\n", stats.titles()));
            DeepSeekClient.Completion completion =
                    deepSeekClient.chat(EXTRACT_SYSTEM_PROMPT, prompt, null, 0.2);
            BookFeature feature = parseFeature(bookId, completion.content());
            if (feature != null) {
                featureCache.put(bookId, feature);
            }
            return feature;
        } catch (RuntimeException e) {
            log.warn("书架外特征抽取失败 bookId={}：{}", bookId, e.getMessage());
            return null;
        }
    }

    private BookFeature parseFeature(String bookId, String content) {
        String json = content.trim().replaceAll("^```(?:json)?\\s*", "").replaceAll("```$", "").trim();
        int start = json.indexOf('{');
        int end = json.lastIndexOf('}');
        if (start < 0 || end <= start) {
            return null;
        }
        try {
            JsonNode node = objectMapper.readTree(json.substring(start, end + 1));
            BookFeature feature = new BookFeature();
            feature.setBookId(bookId);
            feature.setPerspective(text(node.path("perspective")));
            feature.setThemes(objectMapper.writeValueAsString(list(node.path("themes"))));
            feature.setTone(tone(node.path("tone")));
            feature.setLengthType(text(node.path("length_type")));
            feature.setMotifTags(objectMapper.writeValueAsString(list(node.path("motif_tags"))));
            feature.setExtractVersion(EXTRACT_VERSION);
            feature.setExtractedAt(LocalDateTime.now());
            return feature;
        } catch (Exception e) {
            log.warn("书架外特征 JSON 解析失败 bookId={}：{}", bookId, e.getMessage());
            return null;
        }
    }

    private String normalizeIntro(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        String cleaned = raw.replaceAll("[\\r\\n]+", " ").replaceAll("\\s{2,}", " ").trim();
        return cleaned.length() <= INTRO_MAX_CHARS
                ? cleaned : cleaned.substring(0, INTRO_MAX_CHARS) + "…";
    }

    private static String text(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return null;
        }
        return node.isArray() ? String.join("、", list(node)) : node.asText(null);
    }

    private static String tone(JsonNode node) {
        return node != null && node.isArray() ? String.join("、", list(node)) : text(node);
    }

    private static List<String> list(JsonNode node) {
        List<String> values = new ArrayList<>();
        if (node == null || !node.isArray()) {
            return values;
        }
        for (JsonNode item : node) {
            String value = item.asText("").trim();
            if (!value.isEmpty()) {
                values.add(value);
            }
        }
        return values;
    }
}
