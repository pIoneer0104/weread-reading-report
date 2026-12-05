package com.readingreport.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.readingreport.client.DeepSeekClient;
import com.readingreport.config.DeepSeekProperties;
import com.readingreport.config.ReportProperties;
import com.readingreport.entity.AiCallLog;
import com.readingreport.entity.Report;
import com.readingreport.entity.ReportChapter;
import com.readingreport.entity.ReportOutline;
import com.readingreport.exception.ForbiddenException;
import com.readingreport.exception.NotFoundException;
import com.readingreport.mapper.AiCallLogMapper;
import com.readingreport.mapper.ReportChapterMapper;
import com.readingreport.mapper.ReportMapper;
import com.readingreport.mapper.ReportOutlineMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 长文报告：先生成七章大纲并落库，再按大纲逐章生成，每章完成立即入库。
 * 每段必须挂 factRef，后端逐段回查事实索引；对不上就丢弃该段，不渲染进正文。
 * 单章 20 秒超时回落规则模板；整篇失败仍会产出可打开的统计版报告。
 */
@Service
public class LongformReportService {

    private static final Logger log = LoggerFactory.getLogger(LongformReportService.class);

    private static final String REPORT_TYPE = "longform";
    /** 单次生成最多带入的书，避免大书架把提示词顶爆 */
    private static final int MAX_BOOKS = 80;

    private static final List<String> CHAPTER_KEYS = List.of(
            "overview", "preference", "timeline", "clock", "shelf", "recommend", "closing");

    private static final Map<String, String> DEFAULT_TITLES = Map.of(
            "overview", "总览",
            "preference", "阅读偏好画像",
            "timeline", "偏好时间线",
            "clock", "阅读时间点",
            "shelf", "书架分层",
            "recommend", "精细推荐",
            "closing", "收尾与下一步");

    private static final Map<String, List<String>> DEFAULT_POINTS = Map.of(
            "overview", List.of("书架规模与完成度", "累计时长与阅读天数", "笔记与划线行为"),
            "preference", List.of("六维偏好分布", "母题候选与证据", "读完年份之间的口味迁移"),
            "timeline", List.of("加入书架的批次节奏", "读完时间线", "换版黏性与重复作者"),
            "clock", List.of("时段分布与峰值窗口", "时长与时段的关系"),
            "shelf", List.of("长期停留未读", "近期加入未读", "分层与偏好结论的关系"),
            "recommend", List.of("书架内候选与六因子", "站外检索候选", "为什么是这几本"),
            "closing", List.of("回扣前文结论", "下一步阅读动作"));

    private static final String OUTLINE_SYSTEM_PROMPT = """
            你是一位资深阅读报告主编，负责为一份七章深度阅读报告设计写作大纲。
            大纲要让七章形成一条论证链，而不是七个互不相干的板块。
            只输出 JSON，不要输出任何解释文字，不要使用 markdown 代码块。
            """;

    private static final String OUTLINE_USER_PROMPT = """
            下面是这位微信读书用户的事实包（精简版，只含全局统计、书籍索引与时间线，书籍内容细节在逐章生成时补充）。

            ===== 事实包开始 =====
            %s
            ===== 事实包结束 =====

            请设计七章报告大纲，章节顺序和 key 固定为：
            1. overview 总览
            2. preference 阅读偏好画像
            3. timeline 偏好时间线
            4. clock 阅读时间点
            5. shelf 书架分层
            6. recommend 精细推荐
            7. closing 收尾与下一步

            每一章给出：
            - title：不超过 12 个字的章节标题
            - points：3 到 5 条写作要点，每条一句话，必须能对应事实包里的具体数据
            - continuity：这一章承接上一章的什么结论，又要给下一章留下什么

            其中第二章要给出明确的口味结论，第五章必须回扣这个结论。
            只输出如下结构的 JSON：
            {"chapters":[{"key":"overview","title":"...","points":["..."],"continuity":"..."}]}
            """;

    private static final String CHAPTER_PROMPT = """
            下面是这位微信读书用户的完整事实包。

            ===== 事实包开始 =====
            %s
            ===== 事实包结束 =====

            可用事实引用清单（factRef 只能从下面这份清单里原样复制，不能自造）：
            ===== 引用清单开始 =====
            %s
            ===== 引用清单结束 =====

            整份报告的大纲如下：
            %s

            已经写完的章节结论：
            %s

            现在请写第 %d 章《%s》。
            本章要点：
            %s

            本章承接关系：
            %s
            %s
            输出格式：只输出 JSON，不要 markdown 代码块，不要任何解释。
            {"paragraphs":[{"text":"...","factRef":"A.finishedCount"}]}

            写作要求：
            1. 6 到 10 段，每段 90 到 180 字，用连续叙述，不要小标题、不要编号列表。
            2. 每一段都必须挂一个 factRef，且正文里出现的书名和数字必须与这个 factRef 的取值一致。
            3. 全章至少具体提到 5 本书，说清它们的题材、写法或叙事结构如何构成证据。
            4. 只使用事实包和引用清单里的信息，不要编造书名、作者和数字。
            5. 如果本章承接上一章结论，要明确写出回扣，不要另起炉灶。
            """;

    private final FactPackService factPackService;
    private final FactRefService factRefService;
    private final ChapterFallbackService chapterFallbackService;
    private final DeepSeekClient deepSeekClient;
    private final DeepSeekProperties deepSeekProperties;
    private final ReportValidator reportValidator;
    private final ReportCacheService reportCacheService;
    private final ReportProperties reportProperties;
    private final ReportMapper reportMapper;
    private final ReportOutlineMapper outlineMapper;
    private final ReportChapterMapper chapterMapper;
    private final AiCallLogMapper aiCallLogMapper;
    private final AiQuotaService aiQuotaService;
    private final ObjectMapper objectMapper;
    private final Map<String, CompletableFuture<GenerateResult>> inFlight = new ConcurrentHashMap<>();

    public LongformReportService(FactPackService factPackService,
                                 FactRefService factRefService,
                                 ChapterFallbackService chapterFallbackService,
                                 DeepSeekClient deepSeekClient,
                                 DeepSeekProperties deepSeekProperties,
                                 ReportValidator reportValidator,
                                 ReportCacheService reportCacheService,
                                 ReportProperties reportProperties,
                                 ReportMapper reportMapper,
                                 ReportOutlineMapper outlineMapper,
                                 ReportChapterMapper chapterMapper,
                                 AiCallLogMapper aiCallLogMapper,
                                 AiQuotaService aiQuotaService,
                                 ObjectMapper objectMapper) {
        this.factPackService = factPackService;
        this.factRefService = factRefService;
        this.chapterFallbackService = chapterFallbackService;
        this.deepSeekClient = deepSeekClient;
        this.deepSeekProperties = deepSeekProperties;
        this.reportValidator = reportValidator;
        this.reportCacheService = reportCacheService;
        this.reportProperties = reportProperties;
        this.reportMapper = reportMapper;
        this.outlineMapper = outlineMapper;
        this.chapterMapper = chapterMapper;
        this.aiCallLogMapper = aiCallLogMapper;
        this.aiQuotaService = aiQuotaService;
        this.objectMapper = objectMapper;
    }

    public record OutlineChapter(String key, String title, List<String> points, String continuity) {
    }

    public record ChapterResult(String key, String title, String content, String summary, int wordCount,
                                String status, boolean passed, int attempts, int promptTokens,
                                int completionTokens, long elapsedMs, int droppedCount,
                                List<String> dropReasons) {
    }

    public record GenerateResult(long reportId, String dataHash, boolean outlineFromModel, boolean cached,
                                 boolean degraded, int totalWords, long elapsedMs,
                                 int totalPromptTokens, int totalCompletionTokens, long modelElapsedMs,
                                 List<OutlineChapter> outline, List<ChapterResult> chapters) {
    }

    public record OutlineView(long reportId, List<OutlineChapter> chapters) {
    }

    public record OutlineUpdate(String key, String title, List<String> points, String continuity) {
    }

    public record ReportView(long reportId, String dataHash, boolean degraded, int totalWords,
                             List<OutlineChapter> outline, List<ChapterResult> chapters) {
    }

    public GenerateResult generate(long userId, String apiKey) {
        return generate(userId, apiKey, false);
    }

    public GenerateResult generate(long userId, String apiKey, boolean force) {
        long start = System.currentTimeMillis();
        FactPackService.PackSet packs = factPackService.buildPackSet(userId, MAX_BOOKS, CHAPTER_KEYS);
        String dataHash = sha256(packs.full().text());

        if (!force) {
            Optional<ReportCacheService.CacheHit> cached =
                    reportCacheService.get(userId, dataHash, REPORT_TYPE);
            if (cached.isPresent()) {
                long reportId = cached.get().reportId();
                List<OutlineChapter> outline = loadOutline(reportId);
                List<ChapterResult> chapters = loadChapters(reportId);
                int totalWords = chapters.stream().mapToInt(ChapterResult::wordCount).sum();
                int promptTokens = chapters.stream().mapToInt(ChapterResult::promptTokens).sum();
                int completionTokens = chapters.stream().mapToInt(ChapterResult::completionTokens).sum();
                long modelElapsed = chapters.stream().mapToLong(ChapterResult::elapsedMs).sum();
                log.info("长文报告缓存命中 userId={} reportId={} dataHash={}", userId, reportId, dataHash);
                return new GenerateResult(reportId, dataHash, true, true, allFallback(chapters),
                        totalWords, System.currentTimeMillis() - start, promptTokens, completionTokens,
                        modelElapsed, outline, chapters);
            }
        }

        String inFlightKey = userId + ":" + dataHash;
        CompletableFuture<GenerateResult> mine = new CompletableFuture<>();
        CompletableFuture<GenerateResult> running = inFlight.putIfAbsent(inFlightKey, mine);
        if (running != null) {
            log.info("长文报告并发请求合并 userId={} dataHash={}", userId, dataHash);
            try {
                return running.join();
            } catch (CompletionException e) {
                throw e.getCause() instanceof RuntimeException runtime ? runtime : e;
            }
        }

        try {
            GenerateResult result = doGenerate(userId, apiKey, packs, dataHash, start);
            mine.complete(result);
            return result;
        } catch (RuntimeException e) {
            mine.completeExceptionally(e);
            throw e;
        } finally {
            inFlight.remove(inFlightKey, mine);
        }
    }

    private GenerateResult doGenerate(long userId, String apiKey, FactPackService.PackSet packs,
                                      String dataHash, long start) {
        try (AiQuotaService.Permit ignored = aiQuotaService.acquire(userId)) {
            FactRefService.FactIndex index = factRefService.build(userId);

            Report report = new Report();
            report.setUserId(userId);
            report.setReportType(REPORT_TYPE);
            report.setDataHash(dataHash);
            report.setCreatedAt(LocalDateTime.now());
            reportMapper.insert(report);
            long reportId = report.getId();

            OutlineDraft draft = generateOutline(userId, reportId, outlinePack(packs).text(), apiKey);
            persistOutline(userId, reportId, draft.chapters());

            List<ChapterResult> chapters = new ArrayList<>();
            List<String> priorConclusions = new ArrayList<>();
            for (int i = 0; i < draft.chapters().size(); i++) {
                ChapterResult result = generateChapter(userId, reportId, packs, index,
                        draft.chapters(), i, priorConclusions, apiKey);
                chapters.add(result);
                priorConclusions.add("第" + (i + 1) + "章《" + result.title() + "》：" + result.summary());
                log.info("长文报告章节完成 reportId={} chapter={} words={} status={} dropped={}",
                        reportId, result.key(), result.wordCount(), result.status(), result.droppedCount());
            }

            int totalWords = chapters.stream().mapToInt(ChapterResult::wordCount).sum();
            boolean degraded = allFallback(chapters);
            int totalPromptTokens = draft.promptTokens()
                    + chapters.stream().mapToInt(ChapterResult::promptTokens).sum();
            int totalCompletionTokens = draft.completionTokens()
                    + chapters.stream().mapToInt(ChapterResult::completionTokens).sum();
            long modelElapsed = draft.elapsedMs() + chapters.stream().mapToLong(ChapterResult::elapsedMs).sum();

            String json = assembleJson(userId, dataHash, draft.chapters(), chapters, totalWords, degraded);
            report.setContentJson(json);
            reportMapper.updateById(report);
            reportCacheService.remember(userId, dataHash, json, reportId, REPORT_TYPE);

            return new GenerateResult(reportId, dataHash, draft.fromModel(), false, degraded, totalWords,
                    System.currentTimeMillis() - start, totalPromptTokens, totalCompletionTokens, modelElapsed,
                    draft.chapters(), chapters);
        }
    }

    public OutlineView getOutline(long userId, long reportId) {
        requireOwned(userId, reportId);
        return new OutlineView(reportId, loadOutline(reportId));
    }

    public OutlineView updateOutline(long userId, long reportId, List<OutlineUpdate> updates) {
        requireOwned(userId, reportId);
        if (updates != null) {
            for (OutlineUpdate update : updates) {
                if (update.key() == null || !CHAPTER_KEYS.contains(update.key())) {
                    throw new IllegalArgumentException("未知章节：" + update.key());
                }
                ReportOutline row = outlineMapper.selectOne(new LambdaQueryWrapper<ReportOutline>()
                        .eq(ReportOutline::getReportId, reportId)
                        .eq(ReportOutline::getChapterKey, update.key())
                        .last("LIMIT 1"));
                if (row == null) {
                    throw new NotFoundException("章节不存在：" + update.key());
                }
                if (update.title() != null && !update.title().isBlank()) {
                    row.setTitle(update.title().trim());
                }
                if (update.points() != null) {
                    row.setPoints(pointsToJson(update.points()));
                }
                if (update.continuity() != null) {
                    row.setContinuity(update.continuity().trim());
                }
                row.setUpdatedAt(LocalDateTime.now());
                outlineMapper.updateById(row);
            }
        }
        return new OutlineView(reportId, loadOutline(reportId));
    }

    public ReportView getReport(long userId, long reportId) {
        Report report = requireOwned(userId, reportId);
        List<ChapterResult> chapters = loadChapters(reportId);
        int totalWords = chapters.stream().mapToInt(ChapterResult::wordCount).sum();
        return new ReportView(reportId, report.getDataHash(), allFallback(chapters), totalWords,
                loadOutline(reportId), chapters);
    }

    public List<AiCallLog> getCalls(long userId, long reportId) {
        requireOwned(userId, reportId);
        return aiCallLogMapper.selectList(new LambdaQueryWrapper<AiCallLog>()
                .eq(AiCallLog::getReportId, reportId)
                .orderByAsc(AiCallLog::getId));
    }

    private record OutlineDraft(List<OutlineChapter> chapters, boolean fromModel,
                                int promptTokens, int completionTokens, long elapsedMs) {
    }

    /** 大纲只需要全局统计、书籍索引和时间线，不必把全部书籍细节塞进提示词 */
    private static FactPackService.FactPack outlinePack(FactPackService.PackSet packs) {
        return packs.byChapter().getOrDefault("timeline", packs.full());
    }

    private OutlineDraft generateOutline(long userId, long reportId, String factPack, String apiKey) {
        try {
            DeepSeekClient.Completion completion = deepSeekClient.chat(
                    OUTLINE_SYSTEM_PROMPT, OUTLINE_USER_PROMPT.formatted(factPack), apiKey,
                    deepSeekProperties.getTemperature(), reportProperties.getOutlineTimeoutSeconds());
            recordCall(userId, reportId, "outline", null, completion.promptTokens(),
                    completion.completionTokens(), completion.elapsedMs(), true, null);
            List<OutlineChapter> parsed = parseOutline(completion.content());
            if (parsed != null && parsed.size() == CHAPTER_KEYS.size()) {
                return new OutlineDraft(parsed, true, completion.promptTokens(),
                        completion.completionTokens(), completion.elapsedMs());
            }
            log.warn("大纲解析不完整，回落到默认大纲");
            return new OutlineDraft(defaultOutline(), false, completion.promptTokens(),
                    completion.completionTokens(), completion.elapsedMs());
        } catch (RuntimeException e) {
            log.warn("大纲生成失败，回落到默认大纲：{}", e.getMessage());
            recordCall(userId, reportId, "outline", null, 0, 0, 0, false, e.getMessage());
            return new OutlineDraft(defaultOutline(), false, 0, 0, 0);
        }
    }

    private List<OutlineChapter> parseOutline(String raw) {
        String json = stripCodeFence(raw);
        try {
            JsonNode root = objectMapper.readTree(json);
            JsonNode array = root.path("chapters");
            if (!array.isArray()) {
                return null;
            }
            List<OutlineChapter> chapters = new ArrayList<>();
            for (int i = 0; i < CHAPTER_KEYS.size(); i++) {
                String key = CHAPTER_KEYS.get(i);
                JsonNode node = i < array.size() ? array.get(i) : null;
                String title = node == null ? null : textOrNull(node.path("title"));
                List<String> points = node == null ? List.of() : readPoints(node.path("points"));
                String continuity = node == null ? null : textOrNull(node.path("continuity"));
                chapters.add(new OutlineChapter(
                        key,
                        title == null ? DEFAULT_TITLES.get(key) : title,
                        points.isEmpty() ? DEFAULT_POINTS.get(key) : points,
                        continuity == null ? "" : continuity));
            }
            return chapters;
        } catch (JsonProcessingException e) {
            log.warn("大纲 JSON 解析失败：{}", e.getMessage());
            return null;
        }
    }

    private List<OutlineChapter> defaultOutline() {
        List<OutlineChapter> chapters = new ArrayList<>();
        for (String key : CHAPTER_KEYS) {
            chapters.add(new OutlineChapter(key, DEFAULT_TITLES.get(key), DEFAULT_POINTS.get(key), ""));
        }
        return chapters;
    }

    private void persistOutline(long userId, long reportId, List<OutlineChapter> chapters) {
        for (int i = 0; i < chapters.size(); i++) {
            OutlineChapter chapter = chapters.get(i);
            ReportOutline row = new ReportOutline();
            row.setUserId(userId);
            row.setReportId(reportId);
            row.setChapterKey(chapter.key());
            row.setTitle(chapter.title());
            row.setPoints(pointsToJson(chapter.points()));
            row.setContinuity(chapter.continuity());
            row.setSortOrder(i);
            row.setCreatedAt(LocalDateTime.now());
            row.setUpdatedAt(LocalDateTime.now());
            outlineMapper.insert(row);
        }
    }

    private ChapterResult generateChapter(long userId, long reportId, FactPackService.PackSet packs,
                                          FactRefService.FactIndex index,
                                          List<OutlineChapter> outline, int chapterIndex,
                                          List<String> priorConclusions, String apiKey) {
        OutlineChapter current = outline.get(chapterIndex);
        FactPackService.FactPack pack = packs.byChapter().getOrDefault(current.key(), packs.full());
        String basePrompt = buildChapterPrompt(pack.text(),
                factRefService.catalogFor(index, current.key()), outline, chapterIndex, priorConclusions);

        int promptTokens = 0;
        int completionTokens = 0;
        long modelElapsed = 0;
        int attempts = 0;
        String content = null;
        String status = null;
        int droppedCount = 0;
        List<String> dropReasons = List.of();
        String feedback = null;

        for (int attempt = 1; attempt <= 2; attempt++) {
            attempts = attempt;
            String prompt = feedback == null ? basePrompt : basePrompt + "\n" + feedback;
            DeepSeekClient.Completion completion;
            try {
                completion = deepSeekClient.chat(ReportDraftService.SYSTEM_PROMPT, prompt, apiKey,
                        deepSeekProperties.getTemperature(), reportProperties.getChapterTimeoutSeconds());
            } catch (RuntimeException e) {
                log.warn("第 {} 章第 {} 次生成失败，准备降级：{}", chapterIndex + 1, attempt, e.getMessage());
                recordCall(userId, reportId, "chapter", current.key(), 0, 0, 0, false, e.getMessage());
                break;
            }
            recordCall(userId, reportId, "chapter", current.key(), completion.promptTokens(),
                    completion.completionTokens(), completion.elapsedMs(), true, null);
            promptTokens += completion.promptTokens();
            completionTokens += completion.completionTokens();
            modelElapsed += completion.elapsedMs();

            List<FactRefService.Observation> paragraphs = parseParagraphs(completion.content());
            if (paragraphs == null) {
                ReportValidator.ValidationResult check =
                        reportValidator.validate(userId, completion.content());
                if (check.passed()) {
                    content = completion.content().trim();
                    status = "done";
                    break;
                }
                feedback = "上一版没有按 JSON 输出。必须只输出 {\"paragraphs\":[{\"text\":\"...\",\"factRef\":\"...\"}]}，"
                        + "并且每段都挂清单里真实存在的 factRef。\n";
                continue;
            }

            FactRefService.FilterResult filtered = factRefService.filter(index, paragraphs);
            droppedCount = filtered.dropped().size();
            dropReasons = filtered.dropped().stream().limit(6)
                    .map(d -> shorten(d.text(), 24) + "：" + d.reason())
                    .toList();

            boolean enough = filtered.kept().size() >= 4
                    && filtered.kept().size() * 2 >= paragraphs.size();
            ReportValidator.ValidationResult check =
                    reportValidator.validate(userId, filtered.content());
            if (enough && check.passed()) {
                content = filtered.content();
                status = "done";
                break;
            }
            if (!filtered.content().isBlank()) {
                content = filtered.content();
                status = "needs_review";
            }

            StringBuilder fb = new StringBuilder("上一版存在以下问题，必须逐条修正后重写整章：\n");
            if (!enough) {
                fb.append("- 有效段落不足：").append(filtered.dropped().size())
                        .append(" 段因 factRef 校验未通过被丢弃。每段都必须挂引用清单里真实存在、且正文数值与之一致的 factRef。\n");
            }
            filtered.dropped().stream().limit(5)
                    .forEach(d -> fb.append("- ").append(d.reason()).append("：")
                            .append(shorten(d.text(), 30)).append('\n'));
            check.issues().forEach(issue -> fb.append("- ").append(issue).append('\n'));
            feedback = fb.toString();
        }

        if (content == null || content.isBlank()) {
            content = chapterFallbackService.build(index, current.key(), priorConclusions);
            status = "fallback";
            dropReasons = List.of("模型调用超时或不可用，本章由规则模板生成");
        }

        String summary = summarize(content);
        int wordCount = countWords(content);
        boolean passed = "done".equals(status);

        ReportChapter row = new ReportChapter();
        row.setUserId(userId);
        row.setReportId(reportId);
        row.setChapterKey(current.key());
        row.setTitle(current.title());
        row.setContent(content);
        row.setSummary(summary);
        row.setWordCount(wordCount);
        row.setStatus(status);
        row.setPromptTokens(promptTokens);
        row.setCompletionTokens(completionTokens);
        row.setElapsedMs(modelElapsed);
        row.setCreatedAt(LocalDateTime.now());
        row.setUpdatedAt(LocalDateTime.now());
        chapterMapper.insert(row);

        return new ChapterResult(current.key(), current.title(), content, summary, wordCount, status,
                passed, attempts, promptTokens, completionTokens, modelElapsed, droppedCount, dropReasons);
    }

    private String buildChapterPrompt(String factPack, String catalog, List<OutlineChapter> outline,
                                      int chapterIndex, List<String> priorConclusions) {
        OutlineChapter current = outline.get(chapterIndex);
        String priorText = priorConclusions.isEmpty()
                ? "这是第一章，没有前文结论。"
                : String.join("\n", priorConclusions);
        String recall = "";
        if ("shelf".equals(current.key()) && priorConclusions.size() > 1) {
            recall = "这一章必须明确回扣第二章的偏好结论：" + priorConclusions.get(1)
                    + " 写清书架分层与这个结论之间的关系。\n";
        }
        return CHAPTER_PROMPT.formatted(factPack, catalog, buildOutlineText(outline), priorText,
                chapterIndex + 1, current.title(), String.join("\n", current.points()),
                current.continuity() == null || current.continuity().isBlank()
                        ? "无特殊承接要求。" : current.continuity(),
                recall);
    }

    private List<FactRefService.Observation> parseParagraphs(String raw) {
        String json = stripCodeFence(raw);
        try {
            JsonNode root = objectMapper.readTree(json);
            JsonNode array = root.path("paragraphs");
            if (!array.isArray() || array.isEmpty()) {
                return null;
            }
            List<FactRefService.Observation> paragraphs = new ArrayList<>();
            for (JsonNode node : array) {
                String text = textOrNull(node.path("text"));
                if (text == null) {
                    continue;
                }
                paragraphs.add(new FactRefService.Observation(text, textOrNull(node.path("factRef"))));
            }
            return paragraphs.isEmpty() ? null : paragraphs;
        } catch (JsonProcessingException e) {
            log.warn("章节段落 JSON 解析失败：{}", e.getMessage());
            return null;
        }
    }

    private String buildOutlineText(List<OutlineChapter> outline) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < outline.size(); i++) {
            OutlineChapter chapter = outline.get(i);
            sb.append(i + 1).append(". 《").append(chapter.title()).append("》");
            if (chapter.points() != null && !chapter.points().isEmpty()) {
                sb.append("：").append(String.join("；", chapter.points()));
            }
            sb.append('\n');
        }
        return sb.toString();
    }

    private String assembleJson(long userId, String dataHash, List<OutlineChapter> outline,
                                List<ChapterResult> chapters, int totalWords, boolean degraded) {
        ObjectNode root = objectMapper.createObjectNode();
        root.put("reportType", REPORT_TYPE);
        root.put("userId", userId);
        root.put("dataHash", dataHash);
        root.put("generatedAt", LocalDateTime.now().toString());
        root.put("totalWords", totalWords);
        root.put("degraded", degraded);

        ArrayNode outlineArray = root.putArray("outline");
        for (OutlineChapter chapter : outline) {
            ObjectNode node = outlineArray.addObject();
            node.put("key", chapter.key());
            node.put("title", chapter.title());
            ArrayNode points = node.putArray("points");
            chapter.points().forEach(points::add);
            node.put("continuity", chapter.continuity());
        }

        ArrayNode chapterArray = root.putArray("chapters");
        for (ChapterResult chapter : chapters) {
            ObjectNode node = chapterArray.addObject();
            node.put("key", chapter.key());
            node.put("title", chapter.title());
            node.put("content", chapter.content());
            node.put("summary", chapter.summary());
            node.put("wordCount", chapter.wordCount());
            node.put("status", chapter.status());
            node.put("passed", chapter.passed());
            node.put("droppedCount", chapter.droppedCount());
        }

        try {
            return objectMapper.writeValueAsString(root);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("长文报告序列化失败：" + e.getMessage());
        }
    }

    private List<OutlineChapter> loadOutline(long reportId) {
        List<ReportOutline> rows = outlineMapper.selectList(new LambdaQueryWrapper<ReportOutline>()
                .eq(ReportOutline::getReportId, reportId)
                .orderByAsc(ReportOutline::getSortOrder));
        List<OutlineChapter> chapters = new ArrayList<>();
        for (ReportOutline row : rows) {
            chapters.add(new OutlineChapter(row.getChapterKey(), row.getTitle(),
                    jsonToPoints(row.getPoints()), row.getContinuity()));
        }
        return chapters;
    }

    private List<ChapterResult> loadChapters(long reportId) {
        List<ReportChapter> rows = chapterMapper.selectList(new LambdaQueryWrapper<ReportChapter>()
                .eq(ReportChapter::getReportId, reportId)
                .orderByAsc(ReportChapter::getId));
        List<ChapterResult> chapters = new ArrayList<>();
        for (ReportChapter row : rows) {
            String status = row.getStatus() == null ? "done" : row.getStatus();
            chapters.add(new ChapterResult(row.getChapterKey(), row.getTitle(), row.getContent(),
                    row.getSummary(), row.getWordCount() == null ? 0 : row.getWordCount(), status,
                    "done".equals(status), 0,
                    row.getPromptTokens() == null ? 0 : row.getPromptTokens(),
                    row.getCompletionTokens() == null ? 0 : row.getCompletionTokens(),
                    row.getElapsedMs() == null ? 0 : row.getElapsedMs(), 0, List.of()));
        }
        return chapters;
    }

    private void recordCall(long userId, long reportId, String stage, String chapterKey,
                            int promptTokens, int completionTokens, long elapsedMs,
                            boolean success, String errorMsg) {
        AiCallLog call = new AiCallLog();
        call.setUserId(userId);
        call.setReportId(reportId);
        call.setStage(stage);
        call.setChapterKey(chapterKey);
        call.setPromptTokens(promptTokens);
        call.setCompletionTokens(completionTokens);
        call.setElapsedMs(elapsedMs);
        call.setSuccess(success);
        call.setErrorMsg(errorMsg == null ? null : truncate(errorMsg, 500));
        call.setCreatedAt(LocalDateTime.now());
        aiCallLogMapper.insert(call);
    }

    private Report requireOwned(long userId, long reportId) {
        Report report = reportMapper.selectById(reportId);
        if (report == null) {
            throw new NotFoundException("报告不存在");
        }
        if (!Objects.equals(report.getUserId(), userId)) {
            throw new ForbiddenException("无权访问该报告");
        }
        return report;
    }

    private static boolean allFallback(List<ChapterResult> chapters) {
        return !chapters.isEmpty() && chapters.stream().allMatch(c -> "fallback".equals(c.status()));
    }

    private String pointsToJson(List<String> points) {
        try {
            return objectMapper.writeValueAsString(points == null ? List.of() : points);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("大纲要点序列化失败：" + e.getMessage());
        }
    }

    private List<String> jsonToPoints(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            return objectMapper.readValue(json, new TypeReference<List<String>>() {
            });
        } catch (JsonProcessingException e) {
            return List.of(json);
        }
    }

    private static List<String> readPoints(JsonNode node) {
        List<String> points = new ArrayList<>();
        if (node != null && node.isArray()) {
            node.forEach(item -> {
                String text = textOrNull(item);
                if (text != null) {
                    points.add(text);
                }
            });
        }
        return points;
    }

    private static String textOrNull(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return null;
        }
        String text = node.asText().trim();
        return text.isEmpty() ? null : text;
    }

    private static String stripCodeFence(String raw) {
        String text = raw == null ? "" : raw.trim();
        if (text.startsWith("```")) {
            text = text.replaceFirst("^```[a-zA-Z]*\\s*", "");
            text = text.replaceFirst("\\s*```$", "");
        }
        int start = text.indexOf('{');
        int end = text.lastIndexOf('}');
        return start >= 0 && end > start ? text.substring(start, end + 1) : text;
    }

    /** 取正文最后两句作为本章结论，供下一章回扣 */
    private static String summarize(String content) {
        String text = content.replaceAll("\\s+", " ").trim();
        String[] sentences = text.split("[。！？]");
        List<String> tail = new ArrayList<>();
        for (int i = sentences.length - 1; i >= 0 && tail.size() < 2; i--) {
            String sentence = sentences[i].trim();
            if (!sentence.isEmpty()) {
                tail.add(0, sentence);
            }
        }
        String summary = tail.isEmpty() ? text : String.join("。", tail) + "。";
        return summary.length() > 200 ? summary.substring(summary.length() - 200) : summary;
    }

    private static int countWords(String content) {
        return content == null ? 0 : content.replaceAll("\\s", "").length();
    }

    private static String shorten(String text, int max) {
        if (text == null) {
            return "";
        }
        String cleaned = text.replaceAll("\\s+", " ").trim();
        return cleaned.length() <= max ? cleaned : cleaned.substring(0, max) + "…";
    }

    private static String truncate(String text, int max) {
        return text.length() <= max ? text : text.substring(0, max);
    }

    private static String sha256(String raw) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] bytes = digest.digest(raw.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(bytes.length * 2);
            for (byte b : bytes) {
                hex.append(Character.forDigit((b >> 4) & 0xF, 16));
                hex.append(Character.forDigit(b & 0xF, 16));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }
}
