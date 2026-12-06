package com.readingreport.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.readingreport.client.WeReadClient;
import com.readingreport.config.WeReadProperties;
import com.readingreport.entity.User;
import com.readingreport.exception.WeReadException;
import com.readingreport.mapper.UserMapper;
import com.readingreport.service.BehaviorSyncService;
import com.readingreport.service.BookContentSyncService;
import com.readingreport.service.ChapterFallbackService;
import com.readingreport.service.ContentSyncResult;
import com.readingreport.service.DevUserService;
import com.readingreport.service.FactPackService;
import com.readingreport.service.FactRefService;
import com.readingreport.service.JwtService;
import com.readingreport.service.PreferenceVectorService;
import com.readingreport.service.RecommendationService;
import com.readingreport.service.ReportDraftService;
import com.readingreport.service.ReportValidator;
import com.readingreport.service.SearchRecommendationService;
import com.readingreport.service.SyncResult;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 开发期调试接口：用来肉眼确认第三方接口返回了什么。
 * 正式接口不暴露原始 JSON，Day 15 会加鉴权与统一异常处理。
 */
@RestController
@RequestMapping("/debug")
@ConditionalOnProperty(name = "debug.enabled", havingValue = "true", matchIfMissing = false)
public class DebugController {

    private final WeReadClient weReadClient;
    private final WeReadProperties weReadProperties;
    private final BehaviorSyncService behaviorSyncService;
    private final BookContentSyncService bookContentSyncService;
    private final FactPackService factPackService;
    private final FactRefService factRefService;
    private final ChapterFallbackService chapterFallbackService;
    private final PreferenceVectorService preferenceVectorService;
    private final RecommendationService recommendationService;
    private final SearchRecommendationService searchRecommendationService;
    private final ReportDraftService reportDraftService;
    private final ReportValidator reportValidator;
    private final UserMapper userMapper;
    private final JwtService jwtService;
    private final DevUserService devUserService;

    public DebugController(WeReadClient weReadClient,
                           WeReadProperties weReadProperties,
                           BehaviorSyncService behaviorSyncService,
                           BookContentSyncService bookContentSyncService,
                           FactPackService factPackService,
                           FactRefService factRefService,
                           ChapterFallbackService chapterFallbackService,
                           PreferenceVectorService preferenceVectorService,
                           RecommendationService recommendationService,
                           SearchRecommendationService searchRecommendationService,
                           ReportDraftService reportDraftService,
                           ReportValidator reportValidator,
                           UserMapper userMapper,
                           JwtService jwtService,
                           DevUserService devUserService) {
        this.weReadClient = weReadClient;
        this.weReadProperties = weReadProperties;
        this.behaviorSyncService = behaviorSyncService;
        this.bookContentSyncService = bookContentSyncService;
        this.factPackService = factPackService;
        this.factRefService = factRefService;
        this.chapterFallbackService = chapterFallbackService;
        this.preferenceVectorService = preferenceVectorService;
        this.recommendationService = recommendationService;
        this.searchRecommendationService = searchRecommendationService;
        this.reportDraftService = reportDraftService;
        this.reportValidator = reportValidator;
        this.userMapper = userMapper;
        this.jwtService = jwtService;
        this.devUserService = devUserService;
    }

    /**
     * 开发期签发 token，仅用于本地验证数据隔离；上线前必须关闭 /debug/**。
     */
    @PostMapping("/token")
    public Map<String, Object> token(@RequestParam long userId) {
        User user = userMapper.selectById(userId);
        if (user == null) {
            return Map.of("error", "用户不存在：" + userId);
        }
        String token = jwtService.issue(user.getId(), user.getVid());
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("token", token);
        result.put("userId", user.getId());
        result.put("vid", user.getVid());
        result.put("expiresIn", jwtService.getTtlSeconds());
        return result;
    }

    @GetMapping("/readdata")
    public Map<String, Object> readData(@RequestParam(defaultValue = "overall") String mode) {
        try {
            JsonNode data = weReadClient.call("/readdata/detail", Map.of("mode", mode));
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("mode", mode);
            result.put("fields", fieldNames(data));
            result.put("preferTimeCount", data.path("preferTime").isArray() ? data.path("preferTime").size() : 0);
            result.put("raw", data);
            return result;
        } catch (WeReadException e) {
            return Map.of("error", e.getMessage(), "errcode", e.getErrcode());
        }
    }

    @GetMapping("/shelf")
    public Map<String, Object> shelf() {
        try {
            JsonNode data = weReadClient.call("/shelf/sync", Map.of());
            JsonNode books = data.path("books");
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("bookCount", books.isArray() ? books.size() : 0);
            result.put("albumCount", data.path("albums").isArray() ? data.path("albums").size() : 0);
            result.put("sample", books.isArray() && !books.isEmpty() ? books.get(0) : null);
            result.put("raw", data);
            return result;
        } catch (WeReadException e) {
            return Map.of("error", e.getMessage(), "errcode", e.getErrcode());
        }
    }

    /**
     * 触发一次行为数据同步。开发阶段先用固定的 dev 用户，Day 15 换成真实登录后的用户。
     */
    @PostMapping("/sync")
    public Map<String, Object> sync(@RequestParam(required = false) String apiKey) {
        String key = apiKey == null || apiKey.isBlank() ? weReadProperties.getApiKey() : apiKey;
        if (key == null || key.isBlank()) {
            return Map.of("error", "没有可用的 API Key，请设置环境变量 WEREAD_API_KEY 或传 apiKey 参数");
        }
        try {
            User devUser = devUserService.get();
            SyncResult result = behaviorSyncService.sync(devUser.getId(), key);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("userId", result.userId());
            body.put("bookCount", result.bookCount());
            body.put("shelfCount", result.shelfCount());
            body.put("everReadCount", result.everReadCount());
            body.put("everFinishedCount", result.everFinishedCount());
            body.put("readStatRows", result.readStatRows());
            body.put("preferHourRows", result.preferHourRows());
            body.put("elapsedMs", result.elapsedMs());
            body.put("syncedAt", result.syncedAt());
            return body;
        } catch (WeReadException e) {
            return Map.of("error", e.getMessage(), "errcode", e.getErrcode());
        }
    }

    /**
     * 书籍内容同步：抓简介与章节结构写 book_meta。
     * limit 用于先小批量试跑，onlyMissing=true 可断点续跑。
     */
    @PostMapping("/sync-content")
    public Map<String, Object> syncContent(@RequestParam(defaultValue = "0") int limit,
                                           @RequestParam(defaultValue = "false") boolean onlyMissing,
                                           @RequestParam(defaultValue = "800") long intervalMs,
                                           @RequestParam(required = false) String apiKey) {
        String key = apiKey == null || apiKey.isBlank() ? weReadProperties.getApiKey() : apiKey;
        if (key == null || key.isBlank()) {
            return Map.of("error", "没有可用的 API Key，请设置环境变量 WEREAD_API_KEY 或传 apiKey 参数");
        }
        try {
            ContentSyncResult result = bookContentSyncService.sync(key, limit, onlyMissing, intervalMs);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("total", result.total());
            body.put("success", result.success());
            body.put("skipped", result.skipped());
            body.put("failed", result.failed());
            body.put("failures", result.failures());
            body.put("elapsedMs", result.elapsedMs());
            return body;
        } catch (WeReadException e) {
            return Map.of("error", e.getMessage(), "errcode", e.getErrcode());
        }
    }

    /**
     * 只返回事实包，不调模型。用来确认喂给模型的输入长什么样、有多长。
     */
    @GetMapping("/factpack")
    public Map<String, Object> factPack(@RequestParam(defaultValue = "0") int maxBooks,
                                        @RequestParam(defaultValue = "") String chapter) {
        try {
            User devUser = devUserService.get();
            FactPackService.FactPack pack = chapter.isBlank()
                    ? factPackService.build(devUser.getId(), maxBooks)
                    : factPackService.buildPackSet(devUser.getId(), maxBooks, List.of(chapter))
                            .byChapter().get(chapter);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("bookCount", pack.bookCount());
            body.put("charCount", pack.charCount());
            body.put("approxTokens", pack.charCount() / 2);
            body.put("text", pack.text());
            return body;
        } catch (IllegalStateException e) {
            return Map.of("error", e.getMessage());
        }
    }

    /**
     * 单章试跑：事实包 + DeepSeek，返回原始输出与 token 用量。
     */
    @PostMapping("/draft")
    public Map<String, Object> draft(@RequestParam(defaultValue = "preference") String chapter,
                                     @RequestParam(defaultValue = "0") int maxBooks,
                                     @RequestParam(defaultValue = "true") boolean withContent,
                                     @RequestParam(defaultValue = "true") boolean validate,
                                     @RequestParam(required = false) String extra,
                                     @RequestParam(required = false) String apiKey) {
        try {
            User devUser = devUserService.get();
            Map<String, Object> body = new LinkedHashMap<>();
            if (validate) {
                ReportDraftService.ValidatedDraft result = reportDraftService.draftWithValidation(
                        devUser.getId(), chapter, maxBooks, withContent, extra, apiKey);
                body.put("chapter", result.chapter());
                body.put("passed", result.passed());
                body.put("attempts", result.attempts());
                body.put("issues", result.issues());
                body.put("factPackBooks", result.factPackBooks());
                body.put("factPackChars", result.factPackChars());
                body.put("promptTokens", result.promptTokens());
                body.put("completionTokens", result.completionTokens());
                body.put("elapsedMs", result.elapsedMs());
                body.put("content", result.content());
            } else {
                ReportDraftService.DraftResult result =
                        reportDraftService.draft(devUser.getId(), chapter, maxBooks, withContent, extra, apiKey);
                body.put("chapter", result.chapter());
                body.put("model", result.model());
                body.put("factPackBooks", result.factPackBooks());
                body.put("factPackChars", result.factPackChars());
                body.put("promptTokens", result.promptTokens());
                body.put("completionTokens", result.completionTokens());
                body.put("elapsedMs", result.elapsedMs());
                body.put("content", result.content());
            }
            return body;
        } catch (IllegalStateException e) {
            return Map.of("error", e.getMessage());
        }
    }

    /**
     * 单独校验一段文本，用来测校验器本身能不能抓住编造的书名和数字。
     */
    @PostMapping("/validate")
    public Map<String, Object> validate(@RequestBody String text) {
        User devUser = devUserService.get();
        ReportValidator.ValidationResult result = reportValidator.validate(devUser.getId(), text);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("passed", result.passed());
        body.put("issueCount", result.issues().size());
        body.put("issues", result.issues());
        return body;
    }

    /**
     * 偏好向量：六维分布 + 母题候选/命名 + 按读完年份的迁移。
     * nameMotif=false 时只算统计量，不调用模型。
     */
    @GetMapping("/preference")
    public Map<String, Object> preference(@RequestParam(defaultValue = "true") boolean nameMotif,
                                          @RequestParam(defaultValue = "false") boolean includeBooks) {
        try {
            User devUser = devUserService.get();
            PreferenceVectorService.PreferenceProfile profile =
                    preferenceVectorService.build(devUser.getId(), nameMotif);

            Map<String, Object> body = new LinkedHashMap<>();
            body.put("totalWeight", round(profile.totalWeight()));
            body.put("weightedBooks", profile.weightedBooks());
            body.put("weightedRecords", profile.weightedRecords());

            Map<String, Object> dimensions = new LinkedHashMap<>();
            profile.dimensions().forEach((name, dimension) -> {
                List<Map<String, Object>> top = dimension.normalized().entrySet().stream()
                        .limit(8)
                        .map(e -> {
                            Map<String, Object> item = new LinkedHashMap<>();
                            item.put("label", e.getKey());
                            item.put("weight", round(e.getValue()));
                            return item;
                        })
                        .toList();
                Map<String, Object> detail = new LinkedHashMap<>();
                detail.put("labelCount", dimension.normalized().size());
                detail.put("top", top);
                dimensions.put(name, detail);
            });
            body.put("dimensions", dimensions);

            Map<String, Object> motif = new LinkedHashMap<>();
            motif.put("candidates", profile.motifCandidates().stream()
                    .map(c -> {
                        Map<String, Object> item = new LinkedHashMap<>();
                        item.put("tag", c.tag());
                        item.put("hits", c.hits());
                        item.put("total", c.total());
                        item.put("coverage", round(c.coverage()));
                        return item;
                    })
                    .toList());
            motif.put("relaxed", profile.motifRelaxed());
            motif.put("sentence", profile.motifSentence());
            motif.put("evidence", profile.motifEvidence());
            motif.put("error", profile.motifError());
            body.put("motif", motif);

            Map<String, Object> year = new LinkedHashMap<>();
            if (profile.yearComparison() == null) {
                year.put("available", false);
                year.put("summary", "读完年份不足两年，无法比较");
            } else {
                PreferenceVectorService.YearComparison comparison = profile.yearComparison();
                year.put("available", true);
                year.put("earlierYear", comparison.earlierYear());
                year.put("laterYear", comparison.laterYear());
                year.put("earlierBooks", comparison.earlierBooks());
                year.put("laterBooks", comparison.laterBooks());
                year.put("cosine", round(comparison.cosine()));
                year.put("summary", comparison.summary());
            }
            body.put("yearComparison", year);

            body.put("highlights", profile.highlights());

            if (includeBooks) {
                body.put("books", profile.books().stream()
                        .map(b -> {
                            Map<String, Object> item = new LinkedHashMap<>();
                            item.put("title", b.title());
                            item.put("author", b.author());
                            item.put("weight", b.weight());
                            item.put("reason", b.reason());
                            item.put("versions", b.versions());
                            return item;
                        })
                        .toList());
            }
            return body;
        } catch (IllegalStateException e) {
            return Map.of("error", e.getMessage());
        }
    }

    /**
     * 书架内推荐：六因子打分，默认返回 Top N，includeAll=true 时返回全部候选。
     */
    @GetMapping("/recommend")
    public Map<String, Object> recommend(@RequestParam(defaultValue = "4") int topN,
                                         @RequestParam(defaultValue = "false") boolean includeAll) {
        try {
            User devUser = devUserService.get();
            RecommendationService.Result result = recommendationService.recommend(devUser.getId());
            List<RecommendationService.Recommendation> items = includeAll
                    ? result.ranked()
                    : result.ranked().stream().limit(Math.max(1, topN)).toList();

            Map<String, Object> body = new LinkedHashMap<>();
            body.put("unopened", result.unopened());
            body.put("excludedLongStay", result.excludedLongStay());
            body.put("excludedLowQuality", result.excludedLowQuality());
            body.put("scored", result.scored());
            body.put("items", items.stream().map(item -> {
                Map<String, Object> detail = new LinkedHashMap<>();
                detail.put("title", item.title());
                detail.put("author", item.author());
                detail.put("score", item.score());
                detail.put("shelfDays", item.shelfDays());
                detail.put("shelfBucket", item.shelfBucket());
                detail.put("factors", item.factors().stream().map(f -> {
                    Map<String, Object> factor = new LinkedHashMap<>();
                    factor.put("name", f.name());
                    factor.put("value", f.value());
                    factor.put("weight", f.weight());
                    factor.put("points", f.points());
                    return factor;
                }).toList());
                detail.put("reasons", item.reasons().stream().map(r -> {
                    Map<String, Object> reason = new LinkedHashMap<>();
                    reason.put("text", r.text());
                    reason.put("factRef", r.factRef());
                    return reason;
                }).toList());
                return detail;
            }).toList());
            return body;
        } catch (IllegalStateException e) {
            return Map.of("error", e.getMessage());
        }
    }

    /**
     * 联网检索：画像生成检索词 → 站内搜索 → 过滤 → 与书架内同一套六因子打分。
     * candidateLimit=0 时用配置里的默认上限。
     */
    @GetMapping("/search-recommend")
    public Map<String, Object> searchRecommend(
            @RequestParam(defaultValue = "0") int candidateLimit,
            @RequestParam(defaultValue = "2") int topN) {
        try {
            User devUser = devUserService.get();
            SearchRecommendationService.Result result =
                    searchRecommendationService.recommend(devUser.getId(), candidateLimit, topN);

            Map<String, Object> body = new LinkedHashMap<>();
            body.put("keywords", result.keywords());
            body.put("searchedBooks", result.searchedBooks());
            body.put("uniqueBooks", result.uniqueBooks());
            body.put("excludedShelf", result.excludedShelf());
            body.put("excludedFinished", result.excludedFinished());
            body.put("excludedAuthor", result.excludedAuthor());
            body.put("excludedLowQuality", result.excludedLowQuality());
            body.put("excludedCategory", result.excludedCategory());
            body.put("extractionFailed", result.extractionFailed());
            body.put("scored", result.scored());
            body.put("items", result.items().stream().map(item -> {
                RecommendationService.Recommendation recommendation = item.recommendation();
                Map<String, Object> detail = new LinkedHashMap<>();
                detail.put("bookId", item.bookId());
                detail.put("title", item.title());
                detail.put("author", item.author());
                detail.put("category", item.category());
                detail.put("readingCount", item.readingCount());
                detail.put("wordCount", item.wordCount());
                detail.put("score", recommendation.score());
                detail.put("needStockCheck", item.needStockCheck());
                detail.put("matchedKeywords", item.matchedKeywords());
                detail.put("factors", recommendation.factors().stream().map(f -> {
                    Map<String, Object> factor = new LinkedHashMap<>();
                    factor.put("name", f.name());
                    factor.put("value", f.value());
                    factor.put("weight", f.weight());
                    factor.put("points", f.points());
                    return factor;
                }).toList());
                detail.put("reasons", recommendation.reasons().stream().map(r -> {
                    Map<String, Object> reason = new LinkedHashMap<>();
                    reason.put("text", r.text());
                    reason.put("factRef", r.factRef());
                    return reason;
                }).toList());
                return detail;
            }).toList());
            return body;
        } catch (IllegalStateException e) {
            return Map.of("error", e.getMessage());
        }
    }

    public record ParagraphRequest(List<FactRefService.Observation> paragraphs) {
    }

    /**
     * 事实引用清单：模型写段落时只能从这里取 factRef。
     */
    @GetMapping("/factrefs")
    public Map<String, Object> factRefs() {
        try {
            User devUser = devUserService.get();
            FactRefService.FactIndex index = factRefService.build(devUser.getId());
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("refCount", index.refs().size());
            body.put("catalog", index.catalog());
            body.put("longStay", index.longStay().stream()
                    .map(FactRefService.BookFact::title).toList());
            body.put("shortStay", index.shortStay().stream()
                    .map(FactRefService.BookFact::title).toList());
            return body;
        } catch (IllegalStateException e) {
            return Map.of("error", e.getMessage());
        }
    }

    /**
     * 逐段回查 factRef：引用了不存在的字段、或正文数值与字段值对不上，该段直接丢弃。
     * 用来验证「手动改坏一条 factRef，该条不会渲染到页面」。
     */
    @PostMapping("/factref-validate")
    public Map<String, Object> validateFactRefs(@RequestBody ParagraphRequest request) {
        try {
            User devUser = devUserService.get();
            FactRefService.FactIndex index = factRefService.build(devUser.getId());
            List<FactRefService.Observation> paragraphs =
                    request == null || request.paragraphs() == null ? List.of() : request.paragraphs();
            FactRefService.FilterResult result = factRefService.filter(index, "debug", paragraphs);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("total", paragraphs.size());
            body.put("keptCount", result.kept().size());
            body.put("droppedCount", result.dropped().size());
            body.put("kept", result.kept());
            body.put("dropped", result.dropped());
            body.put("content", result.content());
            body.put("wordCount", result.wordCount());
            return body;
        } catch (IllegalStateException e) {
            return Map.of("error", e.getMessage());
        }
    }

    /**
     * 章节降级模板：模型不可用时这一章会写成什么样。
     */
    @GetMapping("/longform/fallback")
    public Map<String, Object> longformFallback(
            @RequestParam(defaultValue = "overview") String chapter) {
        try {
            User devUser = devUserService.get();
            FactRefService.FactIndex index = factRefService.build(devUser.getId());
            String content = chapterFallbackService.build(index, chapter, List.of());
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("chapter", chapter);
            body.put("wordCount", content.replaceAll("\\s", "").length());
            body.put("content", content);
            return body;
        } catch (IllegalStateException e) {
            return Map.of("error", e.getMessage());
        }
    }

    private static double round(double value) {
        return Math.round(value * 1000) / 1000.0;
    }

    private List<String> fieldNames(JsonNode node) {
        List<String> names = new ArrayList<>();
        Iterator<String> it = node.fieldNames();
        while (it.hasNext()) {
            names.add(it.next());
        }
        return names;
    }
}
