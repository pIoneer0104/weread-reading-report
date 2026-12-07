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
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 长文报告：先生成七章大纲并落库，再按大纲逐章生成，每章完成立即入库。
 * 每段必须挂 factRef，后端逐段回查事实索引；对不上就丢弃该段，不渲染进正文。
 * 单章 20 秒超时回落规则模板；整篇失败仍会产出可打开的统计版报告。
 */
@Service
public class LongformReportService {

    private static final Logger log = LoggerFactory.getLogger(LongformReportService.class);

    private static final String REPORT_TYPE = "longform";
    /** 提示词改版后升版本号，让缓存自然失效；老报告仍按旧哈希保留。 */
    private static final String PROMPT_VERSION = "longform-v37";
    /** 单次生成最多带入的书，避免大书架把提示词顶爆 */
    private static final int MAX_BOOKS = 80;
    /** 单章对比句式上限：按句子计数，一个「不是 A 而是 B」只算一处。两处是自然行文的极限，再多就成了模板 */
    private static final int MAX_CONTRAST = 2;
    /** 单章成对排比上限：一个……一个……、要么……要么……、都……都…… 这类对仗最多留一处 */
    private static final int MAX_PARALLEL = 1;
    /** 单章「数据清单句」上限：一句话里并排 3 个及以上带单位数字就算一处，超过就重写 */
    private static final int MAX_NUMBER_LIST = 1;
    /** 前文已重点展开的书最多带 40 本，既保证避让覆盖，又不至于把提示词撑爆 */
    private static final int MAX_USED_BOOKS = 40;
    /** 这些章节的书目避让要硬校验，命中就重写；时间线章只允许避开偏好章已展开的书 */
    private static final Set<String> HARD_AVOID_CHAPTERS =
            Set.of("preference", "timeline", "shelf", "recommend", "closing");
    /** 推荐章允许把已读书当口味参照提及的上限，超过说明在推荐已读的书 */
    private static final int MAX_READ_MENTIONS = 3;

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
            "preference", List.of("六维偏好分布", "母题候选与证据", "母题的例外与边界"),
            "timeline", List.of("加入书架的批次节奏", "读完时间线", "换版黏性与重复作者"),
            "clock", List.of("时段分布与峰值窗口", "时长与时段的关系"),
            "shelf", List.of("长期停留未读", "近期加入未读", "分层与偏好结论的关系"),
            "recommend", List.of("书架内候选与六因子", "站外检索候选", "为什么是这几本"),
            "closing", List.of("回扣前文结论", "下一步阅读动作"));

    /** 大纲生成失败时的兜底主线：只描述取舍方向，不带任何数字与书名 */
    private static final String DEFAULT_THESIS =
            "从书架到读完，你的阅读有一条可以追踪的取舍线：什么被打开，什么被留下。";

    private static final String OUTLINE_SYSTEM_PROMPT = """
            你是一位资深阅读报告主编，负责为一份七章深度阅读报告设计写作大纲。
            大纲要先立一条贯穿全篇的主线，再让七章各自为这条主线补一块证据，而不是七个互不相干的板块。
            主线必须能解释事实包里最明显的矛盾，尤其是「标记读完」与「真实阅读」之间的落差，不能只写「你偏爱某类书」这种静态总结。
            只输出 JSON，不要输出任何解释文字，不要使用 markdown 代码块。
            """;

    private static final String OUTLINE_USER_PROMPT = """
            下面是这位微信读书用户的事实包（精简版：含全局统计、标记读完与真实阅读的区分、时间派生特征、读完书的内容特征、书籍索引与时间线；单本简介在逐章生成时补充）。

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

            先写一条全篇主线 thesis：一句话，不超过 40 字，给出整份报告的核心判断，说明你的阅读到底呈现出怎样一条取舍线。七章都要围绕这句话展开。thesis 用「你」称呼读者，不要用「这位读者」「用户」；只用方向性表述，不要出现任何数字、书名或统计值，也不要写成「本报告将分析」这类空话。

            先搭骨架，再分章节。整份报告要能看出三个阶段：从哪里开始（建号时把以前看过的书标成读完，真正的阅读从哪个月才发生）、中间怎么走（哪几本是真读完的、口味怎样成形）、现在停在哪（哪些书读不下去、哪些一直没打开）。thesis 必须落在这条链的转折上，不能只写「你偏爱某类书」这种静态总结；每一章至少有一条 points 推进骨架上的一个节点，continuity 要写清这一章接的是哪个节点、又把读者推向哪个节点。

            每一章给出：
            - title：不超过 12 个字的章节标题
            - points：3 到 5 条写作要点，每条一句话，写清这一章要回答什么问题、从哪个角度展开；其中至少有一条要落在「为什么」上，比如读者为什么这样选、这种偏好说明他在找什么，而不是只问「是什么」；不要写任何具体数字、统计值或进度百分比，具体数字留到逐章写作时从事实包里取
            - continuity：一句话说明这一章承接上一章的什么结论、又给下一章留下什么，并且要点明它为主线的哪一部分提供了证据；只描述关系，不要写具体数字和统计

            各章的数据边界，points 不要越界：
            - overview：只讲书架规模、读完的比例、打开过的比例、累计时长、笔记和书签总量，以及读完了却没有任何阅读记录的那批书——它们是阅读史的起点，不是最近读完的书。
            - preference：只讲书目和内容特征，不要讲时间跨度，也不要写口味随时间迁移，迁移放到 timeline。
            - timeline：只讲加入和读完集中在哪些月份、换版、重复作者，以及真实阅读从哪个月才开始。
            - clock：只讲一天里哪些时段读得多、峰值窗口、有记录的天数和平均每天读多久，不要讲笔记、书签、听书时长。
            - shelf：只讲未打开的书如何分层，不要复述已读完的书单。
            - recommend：只讲推荐哪些书、为什么，不要复述前文的统计。
            - closing：只给下一步的行动建议，可以点名还没读完的书，并结合它们停了多久来判断续读还是放下；不要复述书架规模、累计时长、打开过的比例这类全局统计。

            所有 points 和 continuity 都用方向性表述，例如「书架规模与读完比例」「读得最多的时段与空档」「未打开的书如何分层」，不要写成「共 60 本」「平均每天 30 分钟」「停在 5%%」这种带数字的句子。

            各章书目边界：preference 只用已读完的书，timeline 只做时间角度、不展开书目内容，shelf 和 recommend 只用从未打开的书，closing 只用还没读完的书。相邻章节不要围绕同一批书展开。

            只输出如下结构的 JSON：
            {"thesis":"...","chapters":[{"key":"overview","title":"...","points":["..."],"continuity":"..."}]}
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

            全篇主线（七章都围绕这一句展开，本章只提供自己那块证据，不要逐段复述这句话）：
            %s

            已经写完的上一章结论：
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
            1. %s，段落长短交错：长段 120 到 180 字，短段可以只有一两句话，用来停顿。用连续叙述，不要小标题、不要编号列表。
            2. 每一段都必须挂一个 factRef，且正文里出现的书名和数字必须与这个 factRef 的取值一致。
            3. 涉及书籍时，只挑 3 到 4 本写透，写它们里面具体的人、场景或写法，其余的书一笔带过，不要排成清单。事实包里没有这本书的内容细节时，不要凭印象展开。
            4. 只使用事实包和引用清单里的信息，不要编造书名、作者和数字。
            5. 如果本章需要承接前文结论，要明确写出回扣，不要另起炉灶。
            6. 本章只写本章要点范围内的内容。其他章节已经讲过的数据和观察，不要在这里重复，尤其不要把总览章的书架规模、读完数、累计时长再讲一遍。
            """;

    private static final String CHAPTER_STYLE_PROMPT = """

            这一章按下面的写法来，和上面的通用要求冲突时以这里为准：
            1. 全章不要出现「上一章」「前一章」「下一章」「第 X 章」这类指代，回扣前文时直接复述结论本身，也不要预告后文。第一句直接进入具体的人、场景或一个明确判断，不要用罗列统计数字起笔；本章只有统计数据时，也要先把数字放进具体的时间或动作里。
            2. 至少给一个反常识的观察，也就是数据里能看出来的矛盾。比如「短篇集能读完，长篇却总停在三分之一」。如果本章主要不涉及具体的书，就找数据之间的反差。不要把「反常识的是」「一个反常识的地方在于」这类提示语写出来，直接把矛盾摆出来。
            3. 段落长短要交错，允许一两句话的短段做停顿。不要每段都一样长、一样结构。
            4. 不要用「更能说明」「还有一条线索」「值得单独说」「值得单独看」「有意思的是」「值得一提的是」「换句话说」「总的来说」「前面说过」「前面提到」「如前所述」这类过渡句或提示语，段落之间直接靠内容衔接。
            5. 对比句式（「不是 A，是 B」「不是 A，而是 B」「真正……的不是 A，是 B」）整章最多出现两处，能不用就不用，且不要连续两段都用。成对排比一律不要写，包括「一个……一个……」「有的……有的……」「要么……要么……」「都……都……」「没有……也没有……」「一层……一层……」「一边……一边……」「写的是……写的是……」以及「X 是 A，Y 是 B」这种把两件事并排成一句的写法。需要并列时拆成两句独立的话，或只保留其中一件。比如把「收书是脉冲式的，读完是零星落点」写成「收书集中在几个月里。读完则散落在各月，每次只有一两本」。
            6. 数据点有限时，宁可少写几段，也不要把同一组数字拆成多段反复说。
            7. 用「你」称呼读者，像面对面说话。
            8. 本章只能使用本章事实包里的数字。其他章节的数字一律不写，包括书架总数、读过数、读完数、未打开数、累计时长、日均时长、笔记书签数、某月加入或读完的本数、某本书的阅读进度百分比。需要铺垫时用文字概括，不要带任何数字。
            9. 数字统一用阿拉伯数字，例如 3 本、12.5 小时、4.8 万字、30%，不要写成三本、十二点五小时这类中文数字。
            10. 回扣前文结论时只复述结论本身，不要沿用前文出现过的数字；本章出现的每一个数字都必须能在本章事实包里找到出处。
            11. 书的阅读状态必须和事实包一致：事实包写「打开过，进度停在 0%」的书不能说成读完，写「从未打开」的书不能说成读过，写「读到 X%」的书不能说成读完。
            12. 书名只能出现在本章事实包里。事实包没有的书不要提，包括前文已经重点写过的书。
            13. 不要写「最大」「最小」「最多」「最少」「唯一」「全都」这类排名或绝对判断，除非事实包明确给出了排名或极值。不确定时就只陈述这一项自己的数据，不要拿它和别的书比大小。
            14. 不要写「样本不足」「不足以支撑」这类自我否定的收尾，把观察到的差异直接说出来即可。
            15. 全篇主线只作为选材依据：本章挑的书和数字要能支撑主线，但不要在每段开头复述主线原句，全章最多在开头或结尾回扣一次。
            16. 严禁把数字排成清单。同一句最多两个带单位的数字（本、章、万字、小时、分钟、天、%），同一段最多两个；不要写「77 本、33 本、19 本」「29%、8%、57%」这种把同类数字并排的句子。分桶数据（按篇幅、按天数、按月份分档）不要逐档报数，只报一个档位或一个概括值，其余写成「其余几乎没有」「中间地带为零」「各档差别不大」。一句里出现三个以上带单位的数字，就把它拆成两三句，每句只带一个数字。需要表达多少时，用「多数」「过半」「接近一半」「少数」「个别」「几乎全部」代替精确数字，只在 factRef 对应的关键处保留一个数字，并说明它意味着什么。宁可少写一个数字，也不要让句子变成数据报表。
            17. 不用统计术语。正文里不能出现「中位」「中位数」「分位数」「间隔」「占比」「分布」「分桶」「样本」「均值」「方差」「相关性」「相似度」「余弦」「覆盖率」「阈值」「权重」「因子」「加权」「完成率」「同比」「环比」这些词，要翻成日常说法：中位间隔 6 天→大约每隔六天；中位 352 天→大多放了快一年；完成率 57%→读掉了一半多；占比 57.2%→占了大半；日均 42 分钟→平均一天读四十来分钟；余弦相似度 0.72→两年的口味很接近；覆盖率 60%→这类书在读过的书里很常见。数字可以保留，术语必须换掉。
            18. 每章都要从「看到什么」往下推到「为什么」和「意味着什么」。先写现象，再给一个能解释它的判断：你为什么这样选，这段时间你其实在找什么，最后落到一个具体的取舍或意味。解释要从事实包里的书、人物、场景或你自己的行为里长出来，不要空泛地说「这说明你热爱阅读」「可见你品味独特」，也不要用「这说明」「由此可见」这类提示语点破。每章至少有一处这样的推进。
            19. 一章里写到两三本书时，不要一本一本分开介绍，要把它们摆在一起看：哪两本在同一个母题上走了相反的方向，哪一本是前一段口味的延续、哪一本是拐点。让书和书之间形成对照或递进，而不是并列陈列。
            20. 事实包给了每本书的划线摘录时，只在它能支撑某个判断的地方引用一句（可略作省略），不要逐本罗列或整段照搬；没有划线就用简介和内容特征去对照。未读完的书停在哪个进度的分档，只挑最有意味的一档说，其余用「多数」「个别」概括。
            21. 事实包把「标记读完」和「真实阅读」分开时，必须照着这个区分写：读完却没有阅读记录的书，只能写成「当时标成读完」「从旧书里搬进来」「以前看过」，不能写成最近读完、重读、又读了一遍，也不能拿它们证明你现在在读什么；只有带阅读时长的书才能当作真实阅读的证据。看到「当天加入当天读完」时，先看这本书有没有阅读时长，没有时长的不要解释成重读或收藏版本。
            22. 同名多版本要分清「二刷」和「换版本」：只有两个版本都留下阅读时长、时间也错开，才可以写重读或二刷；只有一版有时长时，另一版只能写「另收了一个版本」「会员受限时导入的另一本」，不能写成读过两遍；两版都没有阅读时长时，连「读过」都不能写。只有笔记、没有时长的版本，不能说成读过。事实包标了「导入版」的，提到时就说导入本，不要和书店版混成同一本。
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
                                 String thesis, List<OutlineChapter> outline, List<ChapterResult> chapters) {
    }

    public record OutlineView(long reportId, List<OutlineChapter> chapters) {
    }

    public record OutlineUpdate(String key, String title, List<String> points, String continuity) {
    }

    public record ReportView(long reportId, String dataHash, boolean degraded, int totalWords,
                             String thesis, List<OutlineChapter> outline, List<ChapterResult> chapters) {
    }

    public GenerateResult generate(long userId, String apiKey) {
        return generate(userId, apiKey, false);
    }

    public GenerateResult generate(long userId, String apiKey, boolean force) {
        long start = System.currentTimeMillis();
        List<String> packKeys = new ArrayList<>(CHAPTER_KEYS);
        packKeys.add("outline");
        FactPackService.PackSet packs = factPackService.buildPackSet(userId, MAX_BOOKS, packKeys);
        String dataHash = sha256(PROMPT_VERSION + "\n" + packs.full().text());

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
                        modelElapsed, thesisOf(reportId), outline, chapters);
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
            Map<String, List<String>> booksByChapter = new HashMap<>();
            Set<String> readTitles = new HashSet<>();
            for (FactRefService.BookFact book : index.books()) {
                // statusText 对未打开的书返回「从未打开」，不能用「收藏未读」前缀判断，
                // 否则未读书会被当成已读，推荐章一点名就触发已读上限
                if (!book.status().startsWith("从未打开")) {
                    String key = FactPackService.normalizeTitle(book.title());
                    if (!key.isEmpty()) {
                        readTitles.add(key);
                    }
                }
            }
            for (int i = 0; i < draft.chapters().size(); i++) {
                String key = draft.chapters().get(i).key();
                // 书目避让：版本分析归时间线章；时间线/书架避开偏好章展开过的书；收尾避开前三章点过的书
                List<String> avoidBooks = switch (key) {
                    case "preference" -> {
                        // 偏好章事实包只保留取样后的代表书，其余读完的书连引用一起剔除，
                        // 否则模型仍能在引用清单里看到它们并逐个点名
                        List<String> avoid = new ArrayList<>(index.versions());
                        Set<String> focus = FactPackService.focusKeys(index.books().stream()
                                .filter(b -> b.status().startsWith("已读完"))
                                .map(b -> new FactPackService.FocusBook(b.title(), b.category(), b.readSeconds()))
                                .toList(), FactPackService.PREFERENCE_FOCUS_BOOKS);
                        for (FactRefService.BookFact book : index.books()) {
                            if (book.status().startsWith("已读完")
                                    && !focus.contains(FactPackService.normalizeTitle(book.title()))) {
                                avoid.add(book.title());
                            }
                        }
                        yield avoid;
                    }
                    case "timeline" -> booksByChapter.getOrDefault("preference", List.of());
                    case "shelf" -> mergeAvoid(
                            booksByChapter.getOrDefault("preference", List.of()),
                            booksByChapter.getOrDefault("timeline", List.of()));
                    case "recommend" -> booksByChapter.getOrDefault("shelf", List.of());
                    case "closing" -> mergeAvoid(
                            booksByChapter.getOrDefault("preference", List.of()),
                            booksByChapter.getOrDefault("recommend", List.of()),
                            booksByChapter.getOrDefault("timeline", List.of()),
                            booksByChapter.getOrDefault("shelf", List.of()));
                    default -> List.of();
                };
                ChapterResult result = generateChapter(userId, reportId, packs, index,
                        draft.chapters(), i, draft.thesis(), priorConclusions, avoidBooks, readTitles, apiKey);
                chapters.add(result);
                priorConclusions.add(result.summary());
                booksByChapter.put(result.key(), extractBooks(result.content()));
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

            String json = assembleJson(userId, dataHash, draft.thesis(), draft.chapters(), chapters,
                    totalWords, degraded);
            report.setContentJson(json);
            reportMapper.updateById(report);
            reportCacheService.remember(userId, dataHash, json, reportId, REPORT_TYPE);

            return new GenerateResult(reportId, dataHash, draft.fromModel(), false, degraded, totalWords,
                    System.currentTimeMillis() - start, totalPromptTokens, totalCompletionTokens, modelElapsed,
                    draft.thesis(), draft.chapters(), chapters);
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
                thesisOf(report), loadOutline(reportId), chapters);
    }

    /** 主线只存在报告 JSON 里，缓存命中和回看时都从 JSON 取回 */
    private String thesisOf(long reportId) {
        return thesisOf(reportMapper.selectById(reportId));
    }

    private String thesisOf(Report report) {
        if (report == null || report.getContentJson() == null || report.getContentJson().isBlank()) {
            return "";
        }
        try {
            return objectMapper.readTree(report.getContentJson()).path("thesis").asText("");
        } catch (JsonProcessingException e) {
            return "";
        }
    }

    public List<AiCallLog> getCalls(long userId, long reportId) {
        requireOwned(userId, reportId);
        return aiCallLogMapper.selectList(new LambdaQueryWrapper<AiCallLog>()
                .eq(AiCallLog::getReportId, reportId)
                .orderByAsc(AiCallLog::getId));
    }

    private record OutlineDraft(String thesis, List<OutlineChapter> chapters, boolean fromModel,
                                int promptTokens, int completionTokens, long elapsedMs) {
    }

    /** 大纲解析结果：主线与七章大纲一起返回，主线用于逐章提示词的全篇约束 */
    private record ParsedOutline(String thesis, List<OutlineChapter> chapters) {
    }

    /** 大纲只需要全局统计、书籍索引和时间线，不必把全部书籍细节塞进提示词 */
    private static FactPackService.FactPack outlinePack(FactPackService.PackSet packs) {
        return packs.byChapter().getOrDefault("outline", packs.full());
    }

    private OutlineDraft generateOutline(long userId, long reportId, String factPack, String apiKey) {
        try {
            DeepSeekClient.Completion completion = deepSeekClient.chatJson(
                    OUTLINE_SYSTEM_PROMPT, OUTLINE_USER_PROMPT.formatted(factPack), apiKey,
                    deepSeekProperties.getTemperature(), reportProperties.getOutlineTimeoutSeconds());
            recordCall(userId, reportId, "outline", null, completion.promptTokens(),
                    completion.completionTokens(), completion.elapsedMs(), true, null);
            ParsedOutline parsed = parseOutline(completion.content());
            if (parsed != null && parsed.chapters().size() == CHAPTER_KEYS.size()) {
                return new OutlineDraft(safeThesis(parsed.thesis()), parsed.chapters(), true,
                        completion.promptTokens(), completion.completionTokens(), completion.elapsedMs());
            }
            log.warn("大纲解析不完整，回落到默认大纲");
            return new OutlineDraft(DEFAULT_THESIS, defaultOutline(), false, completion.promptTokens(),
                    completion.completionTokens(), completion.elapsedMs());
        } catch (RuntimeException e) {
            log.warn("大纲生成失败，回落到默认大纲：{}", e.getMessage());
            recordCall(userId, reportId, "outline", null, 0, 0, 0, false, e.getMessage());
            return new OutlineDraft(DEFAULT_THESIS, defaultOutline(), false, 0, 0, 0);
        }
    }

    /** 主线要贯穿七章提示词，带数字或过长都会诱导复述，直接回落到中性兜底 */
    private static String safeThesis(String thesis) {
        if (thesis == null || thesis.isBlank()) {
            return DEFAULT_THESIS;
        }
        String trimmed = thesis.trim().replaceAll("\\s+", " ").replace("这位读者", "你").replace("用户", "你");
        if (trimmed.matches(".*\\d.*") || trimmed.length() > 60) {
            return DEFAULT_THESIS;
        }
        return trimmed;
    }

    private ParsedOutline parseOutline(String raw) {
        String json = stripCodeFence(raw);
        try {
            JsonNode root = objectMapper.readTree(json);
            JsonNode array = root.path("chapters");
            if (!array.isArray()) {
                return null;
            }
            String thesis = textOrNull(root.path("thesis"));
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
            return new ParsedOutline(thesis, chapters);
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
                                          String thesis, List<String> priorConclusions,
                                          List<String> avoidBooks, Set<String> readTitles, String apiKey) {
        OutlineChapter current = outline.get(chapterIndex);
        FactPackService.FactPack pack = packs.byChapter().getOrDefault(current.key(), packs.full());
        // 避让书直接从事实包和引用清单里剔除，模型看不到就不会换个角度再讲一遍
        String packText = FactPackService.excludeBooks(pack.text(), avoidBooks);
        Set<String> avoidKeys = new HashSet<>(avoidBooks == null ? List.of() : avoidBooks);
        String basePrompt = buildChapterPrompt(packText,
                factRefService.catalogFor(index, current.key(), avoidKeys), outline, chapterIndex,
                thesis, priorConclusions, avoidBooks);
        Set<String> allowedTitles = factRefService.allowedTitleKeys(index, current.key());
        int titleLimit = maxTitles(current.key());

        int promptTokens = 0;
        int completionTokens = 0;
        long modelElapsed = 0;
        int attempts = 0;
        String content = null;
        String status = null;
        int droppedCount = 0;
        List<String> dropReasons = List.of();
        String feedback = null;
        boolean repairMode = false;
        List<FactRefService.Observation> repairDraft = null;
        String repairIssues = null;

        for (int attempt = 1; attempt <= 6; attempt++) {
            attempts = attempt;
            String prompt = repairMode && repairDraft != null
                    ? buildRepairPrompt(repairDraft, repairIssues)
                    : (feedback == null ? basePrompt : basePrompt + "\n" + feedback);
            DeepSeekClient.Completion completion;
            try {
                completion = deepSeekClient.chatJson(ReportDraftService.SYSTEM_PROMPT, prompt, apiKey,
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
                // 未按 JSON 输出就不进入引用校验链路，原文只留作待复核，同时要求重写
                content = completion.content().trim();
                status = "needs_review";
                feedback = "上一版没有按 JSON 输出。必须只输出 {\"paragraphs\":[{\"text\":\"...\",\"factRef\":\"...\"}]}，"
                        + "并且每段都挂清单里真实存在的 factRef。\n";
                continue;
            }

            FactRefService.FilterResult filtered = factRefService.filter(index, current.key(), paragraphs, avoidKeys);
            droppedCount = filtered.dropped().size();
            dropReasons = filtered.dropped().stream().limit(6)
                    .map(d -> shorten(d.text(), 24) + "：" + d.reason())
                    .toList();

            int minKept = "closing".equals(current.key()) ? 3 : 4;
            boolean enough = filtered.kept().size() >= minKept
                    && filtered.kept().size() * 2 >= paragraphs.size();
            int contrasts = contrastCount(filtered.content());
            int parallels = parallelCount(filtered.content());
            int numberLists = numberListCount(filtered.content());
            List<String> avoidHits = HARD_AVOID_CHAPTERS.contains(current.key())
                    ? avoidBookHits(filtered.content(), avoidBooks)
                    : List.of();
            int readMentions = "recommend".equals(current.key())
                    ? countReadMentions(filtered.content(), readTitles)
                    : 0;
            List<String> titleHits = titleViolations(filtered.content(), allowedTitles);
            int titleCount = distinctTitleCount(filtered.content());
            List<String> bannedHits = bannedPhraseHits(filtered.content());
            List<String> techHits = technicalTermHits(filtered.content());
            boolean styleOk = contrasts <= MAX_CONTRAST && parallels <= MAX_PARALLEL
                    && numberLists <= MAX_NUMBER_LIST
                    && !hasChapterReference(filtered.content())
                    && avoidHits.isEmpty() && readMentions <= MAX_READ_MENTIONS
                    && titleHits.isEmpty() && titleCount <= titleLimit && bannedHits.isEmpty()
                    && techHits.isEmpty();
            ReportValidator.ValidationResult check =
                    reportValidator.validate(userId, filtered.content());
            log.info("章节校验 reportId={} chapter={} attempt={} kept={}/{} enough={} fact={} style={} "
                            + "contrast={}/{} parallel={}/{} numList={}/{} titles={}/{} avoid={} read={} badTitles={} "
                            + "chapterRef={} banned={} tech={} drop={}",
                    reportId, current.key(), attempt, filtered.kept().size(), paragraphs.size(), enough,
                    check.passed(), styleOk, contrasts, MAX_CONTRAST, parallels, MAX_PARALLEL,
                    numberLists, MAX_NUMBER_LIST,
                    titleCount, titleLimit, avoidHits.size(), readMentions, titleHits.size(),
                    hasChapterReference(filtered.content()), bannedHits.size(), techHits.size(), dropReasons);
            if (enough && check.passed() && styleOk) {
                content = filtered.content();
                status = "done";
                break;
            }
            if (!filtered.content().isBlank()) {
                content = filtered.content();
                status = "needs_review";
            }

            StringBuilder fb = new StringBuilder("本章需要修正以下问题：\n");
            if (!enough) {
                fb.append("- 有效段落不足：").append(filtered.dropped().size())
                        .append(" 段因 factRef 校验未通过被丢弃。每段都必须挂引用清单里真实存在、且正文数值与之一致的 factRef。\n");
            }
            if (contrasts > MAX_CONTRAST) {
                fb.append("- 对比句式（不是/而是/并非）出现 ").append(contrasts)
                        .append(" 次，最多允许 ").append(MAX_CONTRAST)
                        .append(" 次。请把多余的改成直接陈述，不要用「不是 A，而是 B」。\n");
                for (String sample : contrastSamples(filtered.content(), 3)) {
                    fb.append("  需要改写的句子：").append(sample).append('\n');
                }
            }
            if (parallels > MAX_PARALLEL) {
                fb.append("- 成对排比句（一个……一个……、要么……要么……、都……都……）出现 ").append(parallels)
                        .append(" 处，最多允许 ").append(MAX_PARALLEL)
                        .append(" 处。请拆成独立句子，不要用成对的排比。\n");
                for (String sample : parallelSamples(filtered.content(), 2)) {
                    fb.append("  需要改写的句子：").append(sample).append('\n');
                }
            }
            if (numberLists > MAX_NUMBER_LIST) {
                fb.append("- 数据清单句出现 ").append(numberLists)
                        .append(" 处，最多允许 ").append(MAX_NUMBER_LIST)
                        .append(" 处。一句话里超过两个带单位的数字，就把它拆成两三句，每句只带一个数字；")
                        .append("分桶数据（按篇幅、按天数、按月份的分档）不要逐档报数，只报一个档位或中位数，")
                        .append("其余写成「其余几乎没有」「中间地带为零」「各档差别不大」这类定性说法。\n");
                for (String sample : numberListSamples(filtered.content(), 2)) {
                    fb.append("  需要改写的句子：").append(sample).append('\n');
                }
            }
            if (hasChapterReference(filtered.content())) {
                fb.append("- 正文里出现了「上一章」「下一章」「第 X 章」这类指代，请改成直接复述结论，不要提章节编号，也不要预告后文。\n");
            }
            if (!avoidHits.isEmpty()) {
                fb.append("- 本章不能出现这些前文已经重点写过的书：");
                appendBookList(fb, avoidHits);
                fb.append("。请换成事实包里的其他书，不要换个角度再讲一遍。\n");
            }
            if (readMentions > MAX_READ_MENTIONS) {
                fb.append("- 本章点名了 ").append(readMentions)
                        .append(" 本已读过的书，最多允许 ").append(MAX_READ_MENTIONS)
                        .append(" 本作为口味参照。推荐对象只能从事实包里「收藏未读（从未打开）」的书中选。\n");
            }
            if (!titleHits.isEmpty()) {
                fb.append("- 本章不能出现这些书：");
                appendBookList(fb, titleHits);
                fb.append("。本章只允许点名事实包里状态符合要求的书，请删掉它们或换成事实包里的其他书。\n");
            }
            if (titleCount > titleLimit) {
                fb.append("- 本章点名了 ").append(titleCount).append(" 本不同的书，最多允许 ")
                        .append(titleLimit).append(" 本。请合并同类项，只留 3 到 4 本写透，其余用概括代替。\n");
            }
            if (!bannedHits.isEmpty()) {
                fb.append("- 正文里出现了这些模板化提示语：").append(String.join("、", bannedHits))
                        .append("。请删掉提示语，直接陈述内容。\n");
            }
            if (!techHits.isEmpty()) {
                fb.append("- 正文里出现了统计术语：").append(String.join("、", techHits))
                        .append("。请换成日常说法：中位间隔→大约每隔几天，中位 352 天→大多放了快一年，")
                        .append("完成率→读掉了几成，占比→占了大半，日均→平均一天读多久。数字可以保留，这些词不能留。\n");
            }
            filtered.dropped().stream().limit(5)
                    .forEach(d -> fb.append("- ").append(d.reason()).append("：")
                            .append(shorten(d.text(), 30)).append('\n'));
            check.issues().forEach(issue -> fb.append("- ").append(issue).append('\n'));
            feedback = fb.toString();

            // 事实已对齐、只剩文风不达标时，从第 3 次起改成在原稿上做风格修订，比整章重写更容易收敛
            if (attempt >= 2 && enough && check.passed() && !styleOk && !filtered.kept().isEmpty()) {
                repairMode = true;
                repairDraft = filtered.kept();
                repairIssues = fb.toString();
            }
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
                                      int chapterIndex, String thesis, List<String> priorConclusions,
                                      List<String> avoidBooks) {
        OutlineChapter current = outline.get(chapterIndex);
        // 只带上一章结论，避免前面几章的数字一路传下去被反复复述
        String priorText = priorConclusions.isEmpty()
                ? "这是第一章，没有前文结论。"
                : priorConclusions.get(priorConclusions.size() - 1);
        // 推荐与收尾章的书目要严格避让，上一章结论里的书名先抹掉，避免被顺手复述
        if ("recommend".equals(current.key()) || "closing".equals(current.key())) {
            priorText = priorText.replaceAll("《[^》]{1,40}》", "上一章提到的那类书");
        }
        String recall = "";
        if ("shelf".equals(current.key()) && priorConclusions.size() > 1) {
            recall = "这一章不要重复偏好章已经讲过的书名、主题判断和结论。"
                    + "只从书架停留时长、加入时间、是否打开这些角度，用本章事实包里的未打开书给出新的证据。\n";
        }
        recall += avoidBooksBlock(current.key(), avoidBooks);
        String prompt = CHAPTER_PROMPT.formatted(factPack, catalog, plainOutlineText(buildOutlineText(outline)),
                thesis == null ? "" : thesis, priorText,
                chapterIndex + 1, current.title(), plainOutlineText(String.join("\n", current.points())),
                plainOutlineText(safeContinuity(current.continuity())),
                recall, paragraphGuide(current.key()));
        return prompt + CHAPTER_STYLE_PROMPT + chapterExtra(current.key());
    }

    /** 大纲里的统计口径先翻成日常说法，避免逐章写作时被原样带进正文 */
    private static String plainOutlineText(String text) {
        if (text == null || text.isBlank()) {
            return text == null ? "" : text;
        }
        return text.replace("中位数", "多数")
                .replace("中位", "多数")
                .replace("分布", "构成")
                .replace("间隔", "相隔")
                .replace("占比", "比重")
                .replace("完成率", "读完比例");
    }

    /** 第 4 次生成只在原稿上修文风：保留每段事实与 factRef，不重新取材 */
    private String buildRepairPrompt(List<FactRefService.Observation> draft, String issues) {
        List<Map<String, String>> paragraphs = new ArrayList<>();
        for (FactRefService.Observation observation : draft) {
            paragraphs.add(Map.of("text", observation.text(), "factRef", observation.factRef()));
        }
        String json;
        try {
            json = objectMapper.writeValueAsString(Map.of("paragraphs", paragraphs));
        } catch (JsonProcessingException e) {
            json = "[]";
        }
        return """
                下面是一章已经写好的正文，每段都带原始 factRef。现在只做文风修订，不要重写事实。
                必须遵守：
                1. 保留每段的 factRef 和它对应的那个数字，其余并排的数字可以删掉或改成「多数」「过半」「少数」这类定性说法；一句话里有三个以上带单位的数字，就拆成两三句，每句只带一个数字；分桶数据（按篇幅、按天数、按月份分档）只留一个档位或一个概括值，其余写成「其余几乎没有」「各档差别不大」。不要新增事实包里没有的书，也不要把书名换成别的书。
                2. 逐条修正下面列出的问题：改完后全章不能出现成对排比，对比句式最多两处，书名数量压到上限以内，不要出现章节指代。
                   删掉「有意思的是」「值得单独说」「更能说明」「反常识的地方在于」这类提示语，直接把内容说出来。
                   成对排比的判定：同一句里两个分句用同一套结构并排，例如「有的……有的……」「要么……要么……」「都……都……」「X 是 A，Y 是 B」。遇到就拆成两句独立的话。
                   对比句式超过两处时，把多余的「不是 A，是 B」「不是 A，而是 B」直接改成一句正面陈述，只保留结论，不再带「不是」。
                   统计术语一律换成日常说法：中位、中位数、间隔、占比、分布、分桶、样本、均值、完成率都不能留，改成「大多」「大约每隔几天」「占了大半」「读掉了几成」。
                3. 书名超上限时，删掉那些只是罗列、没有展开的书：某段只讲一本要删的书，就删掉整段；一段里有多本书，删掉多余书名，factRef 保留该段主书。同一本书不要在两段里重复展开。
                4. 只输出 JSON，不要 markdown 代码块：{"paragraphs":[{"text":"...","factRef":"..."}]}。
                   可以合并或精简段落；保留下来的段落，factRef 必须沿用原稿对应段落的值。
                需要修正的问题：
                %s
                原稿：
                %s
                """.formatted(issues, json);
    }

    /** 承接关系里一旦带数字，会诱导模型复述别章统计，这类承接直接省略 */
    private static String safeContinuity(String continuity) {
        if (continuity == null || continuity.isBlank() || continuity.matches(".*\\d.*")) {
            return "无特殊承接要求。";
        }
        return continuity;
    }

    /** 相邻两章的书目避让：时间线章别重复偏好章展开过的书，收尾章别重复推荐章点名的书 */
    private static String avoidBooksBlock(String chapterKey, List<String> avoidBooks) {
        if (avoidBooks == null || avoidBooks.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        if ("preference".equals(chapterKey)) {
            sb.append("这些书在书架上有多个版本：");
            appendBookList(sb, avoidBooks);
            sb.append("。版本切换与换版黏性属于时间线章，本章不要展开它们，也不要提它们的版本数量。\n");
        } else if ("closing".equals(chapterKey)) {
            sb.append("前文已经重点写过这些书：");
            appendBookList(sb, avoidBooks);
            sb.append("。收尾章不要再展开或重复它们，从书架上另选其他还没读完的书给出具体动作。\n");
        } else if ("shelf".equals(chapterKey)) {
            sb.append("前文已经重点写过这些书：");
            appendBookList(sb, avoidBooks);
            sb.append("。本章不要再展开它们的主题、内容或人物，例子优先换成本章事实包里未打开、前文没有提到的书。\n");
        } else if ("recommend".equals(chapterKey)) {
            sb.append("书架章已经重点分析过这些未打开的书：");
            appendBookList(sb, avoidBooks);
            sb.append("。本章不要推荐它们，从事实包里其余「收藏未读（从未打开）」的书里另选。\n");
        } else {
            sb.append("偏好章已经重点分析过这些书：");
            appendBookList(sb, avoidBooks);
            sb.append("。本章从时间角度提到它们时一句话带过，不要再复述内容、人物或场景；")
                    .append("本章的主要例子优先换用偏好章没有展开过的书。\n");
        }
        return sb.toString();
    }

    private static void appendBookList(StringBuilder sb, List<String> books) {
        for (int i = 0; i < books.size(); i++) {
            if (i > 0) {
                sb.append('、');
            }
            sb.append('《').append(books.get(i)).append('》');
        }
    }

    /** 抽取本章正文里出现的书名，供下一章做避让参考 */
    private static List<String> extractBooks(String content) {
        List<String> books = new ArrayList<>();
        if (content == null || content.isBlank()) {
            return books;
        }
        Matcher matcher = BOOK_TITLE_PATTERN.matcher(content);
        while (matcher.find() && books.size() < MAX_USED_BOOKS) {
            String title = matcher.group(1).trim();
            if (!title.isEmpty() && !books.contains(title)) {
                books.add(title);
            }
        }
        return books;
    }

    /** 命中避让书单的书名：按去掉括号与标点后的键比较，避免版本后缀造成漏判 */
    private static List<String> avoidBookHits(String content, List<String> avoidBooks) {
        if (content == null || content.isBlank() || avoidBooks == null || avoidBooks.isEmpty()) {
            return List.of();
        }
        Set<String> avoidKeys = new HashSet<>();
        for (String book : avoidBooks) {
            String key = FactPackService.normalizeTitle(book);
            if (!key.isEmpty()) {
                avoidKeys.add(key);
            }
        }
        List<String> hits = new ArrayList<>();
        Matcher matcher = BOOK_TITLE_PATTERN.matcher(content);
        while (matcher.find()) {
            String raw = matcher.group(1).trim();
            if (avoidKeys.contains(FactPackService.normalizeTitle(raw)) && !hits.contains(raw)) {
                hits.add(raw);
            }
        }
        return hits;
    }

    /** 统计正文里点到的已读书籍数量，用来判断推荐章是不是在推荐已经读过的书 */
    private static int countReadMentions(String content, Set<String> readTitles) {
        if (content == null || content.isBlank() || readTitles == null || readTitles.isEmpty()) {
            return 0;
        }
        Set<String> seen = new HashSet<>();
        Matcher matcher = BOOK_TITLE_PATTERN.matcher(content);
        while (matcher.find()) {
            String key = FactPackService.normalizeTitle(matcher.group(1));
            if (readTitles.contains(key)) {
                seen.add(key);
            }
        }
        return seen.size();
    }

    /** 合并多章的书目避让清单，去重后最多带 24 本，避免提示词里堆一长串书名 */
    @SafeVarargs
    private static List<String> mergeAvoid(List<String>... groups) {
        Set<String> seen = new HashSet<>();
        List<String> merged = new ArrayList<>();
        for (List<String> group : groups) {
            for (String title : group) {
                String key = FactPackService.normalizeTitle(title);
                if (!key.isEmpty() && seen.add(key) && merged.size() < MAX_USED_BOOKS) {
                    merged.add(title);
                }
            }
        }
        return merged;
    }

    /** 正文里出现了本章不该点名的书：偏好章夹带未读完的书、推荐章夹带已读的书，都在这里拦下 */
    private static List<String> titleViolations(String content, Set<String> allowedTitles) {
        List<String> hits = new ArrayList<>();
        if (content == null || content.isBlank()) {
            return hits;
        }
        Set<String> allowed = allowedTitles == null ? Set.of() : allowedTitles;
        Matcher matcher = BOOK_TITLE_PATTERN.matcher(content);
        while (matcher.find()) {
            String raw = matcher.group(1).trim();
            String key = FactPackService.normalizeTitle(raw);
            if (key.isEmpty()) {
                continue;
            }
            boolean matched = !allowed.isEmpty() && allowed.stream()
                    .anyMatch(a -> a.equals(key) || key.contains(a) || a.contains(key));
            if (!matched && !hits.contains(raw)) {
                hits.add(raw);
            }
        }
        return hits;
    }

    private static int distinctTitleCount(String content) {
        if (content == null || content.isBlank()) {
            return 0;
        }
        Set<String> keys = new HashSet<>();
        Matcher matcher = BOOK_TITLE_PATTERN.matcher(content);
        while (matcher.find()) {
            String key = FactPackService.normalizeTitle(matcher.group(1));
            if (!key.isEmpty()) {
                keys.add(key);
            }
        }
        return keys.size();
    }

    private static String paragraphGuide(String chapterKey) {
        return switch (chapterKey) {
            case "closing" -> "3 到 6 段";
            case "overview" -> "4 段，每段都要有一个数字";
            default -> "4 到 9 段";
        };
    }

    private static String chapterExtra(String chapterKey) {
        return switch (chapterKey) {
            case "overview" -> "\n本章补充：总览章只写统计，不要点名任何书名，引用书名的段落会被整段丢弃；至少写出一个统计之间的反差。每一段都必须挂一个 A. 开头的 factRef 或书龄类 factRef，并在正文里写出对应数字，没有数字的纯判断段同样会被丢弃。事实包里的「书架积累的时间特征」是本章的时间输入：先判断这些书是长期慢慢攒起来的，还是最近一两年集中囤起来的，再拿这个判断解释「收藏多、读完少」到底是口味挑剔，还是收藏习惯跑在了阅读习惯前面。时间数字只在支撑判断时出现一次，不要单独罗列书龄、跨度或近 90 天新增。\n";
            case "preference" -> "\n本章补充：偏好章只能点名已读完的书，全章点名的书不超过 10 本，只挑 3 到 4 本写完、写透，其余最多一句带过；同名多版本的书留给时间线章，本章不要提；不要逐本罗列字数与章数，也不要按年份、批次或读完时间把书排开。类别构成以事实包里的「读完书籍的类别构成」全量计数为准，代表书清单只是抽样，不要因为清单里缺了某类就写「某类没有位置」这类全称否定。整章「不是……」这类否定对比最多用两处，其余一律改成正面陈述。事实包里的「读完行为的时间集中度」是本章的时间输入：先判断这个人的口味是长期稳定，还是被某一段时期集中塑造的，再用它解释为什么读完了这几类、没读完那几类。时间只作为判断依据，不要写成时间线，也不要罗列跨度、各段占多少或最近 180 天读完数。\n";
            case "timeline" -> "\n本章补充：时间线章只从加入批次、读完节奏、换版、重复作者数量这些时间角度写，全章点名的书不超过 10 本，只挑 3 到 4 本展开时间上的意义，其余用「几本」「一批」概括，不要逐本列书名；提重复作者时写「他的 4 本里」，不要把同一作者的多本书名逐一列出。可以引用加入→读完大多隔了多久、按书长的耗时、每万字阅读速度、每月加入的书读掉了多少和读完节奏这些派生特征，把时间戳讲成判断：这个人是一时兴起就当天读完，还是慢慢磨；是集中补课，还是长期匀速。每个时间特征都要落到一个判断上，不要只把隔了几天、读得多快、读掉几成报一遍。不要复述书的简介、字数、阅读进度或内容主题，这些属于偏好章。月份节奏不要用排比句罗列。\n";
            case "shelf" -> "\n本章补充：书架章只能点从未打开的书，全章点名的书不超过 10 本；同一本书只展开一次，不要在两段里重复。先用「停留超过 350 天」和「最近 70 天内加入」这两层把书分开，再挑 3 到 4 本解释它们为什么一直没被打开：看体量、章节结构、简介里透露的阅读门槛，而不是只报「多少万字、多少章」。不要比较不同书的体量大小，不要用「最小」「最大」「最轻」这类结论，只说这本书自己的字数与章节数。不要连续罗列体量数据，不要复述偏好章对主题与内容好恶的判断，也不要再分析前文已经展开过的书。事实包里的「打开过的时间新鲜度」是本章的时间输入：用它把「最近还在翻的入口」和「很久没碰的旧书」分开，再解释后者为什么一直没被打开，不要复述读完时间。\n";
            case "recommend" -> "\n本章补充：推荐对象只能从本章事实包里标注「收藏未读（从未打开）」的书里选，全章点名不超过 8 本，挑 3 到 4 本写清为什么是它们；正文里不要出现任何已读完的书名，需要说明口味时用主题、篇幅、写法概括；书架章已经点过的书不要再推荐。不要写「一个反常识的地方在这里」这类提示语，直接把矛盾摆出来。事实包里的「阅读节奏与可行性」是本章的时间输入：先算清按他现在的速度读完一本要多久，再判断推荐的书篇幅现不现实，宁可推能读完的，也不要推看起来对口却读不完的；不要复述累计时长或阅读天数。\n";
            case "closing" -> "\n本章补充：收尾章只能点还没读完的书，全章点名不超过 7 本，从这些书里挑 3 到 4 本给出具体怎么开始的动作；先用事实包里「未读完的书停了多久」的停滞天数，说明哪些书已经放了很久、哪些刚停下，再据此判断续读还是放下，不要只给泛泛的建议。不要出现已读完的书名，不要复述书架规模、累计时长、打开过的比例这类全局统计，也不要重复推荐章的理由。回扣前文时不要推翻前文的观察，尤其不要把书架章判定为「一直没打开」的那类书说成你更容易读进去的类型。\n";
            case "clock" -> "\n本章补充：阅读时间点章只写时段与时长，不要点名任何书名。不要逐个小时报数字，挑 2 到 3 个窗口写透，其余用「靠前」「靠后」「几乎没有」概括；每个数字后面要跟一句这说明什么，不要排成一张时段表。把时段当作阅读场景的证据：几点读得多，说明阅读发生在什么样的生活缝隙里，这个场景又解释了什么，比如只有睡前能读，所以长篇容易停。不要写「值得单独看一眼」「值得单独说」这类提示语。\n";
            default -> "";
        };
    }

    /** 单章允许出现的不同书名数量上限，超过说明在铺书单而不是讲透几本 */
    private static int maxTitles(String chapterKey) {
        return switch (chapterKey) {
            case "overview", "clock" -> 0;
            case "recommend" -> 8;
            case "closing" -> 7;
            case "preference", "timeline", "shelf" -> 10;
            default -> 8;
        };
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

    /** 章节提示词只带全篇目录，不带其他章节的要点，避免别章的数字被顺手复述 */
    private String buildOutlineText(List<OutlineChapter> outline) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < outline.size(); i++) {
            sb.append(i + 1).append(". 《").append(outline.get(i).title()).append("》\n");
        }
        return sb.toString();
    }

    private String assembleJson(long userId, String dataHash, String thesis, List<OutlineChapter> outline,
                                List<ChapterResult> chapters, int totalWords, boolean degraded) {
        ObjectNode root = objectMapper.createObjectNode();
        root.put("reportType", REPORT_TYPE);
        root.put("userId", userId);
        root.put("dataHash", dataHash);
        root.put("generatedAt", LocalDateTime.now().toString());
        root.put("totalWords", totalWords);
        root.put("degraded", degraded);
        root.put("thesis", thesis == null ? "" : thesis);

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

    /** 统计对比句式命中次数：按句子计数，「不是 A 而是 B」只算一处 */
    private static int contrastCount(String content) {
        if (content == null || content.isBlank()) {
            return 0;
        }
        int count = 0;
        for (String sentence : content.split("[。！？\\n]")) {
            if (sentence.contains("不是") || sentence.contains("而是") || sentence.contains("并非")) {
                count++;
            }
        }
        return count;
    }

    /** 带单位数字：只认「数量型」单位，年月日不算，避免把时间线里的日期误判成罗列 */
    private static final Pattern MEASURE_NUMBER_PATTERN =
            Pattern.compile("\\d+(?:\\.\\d+)?\\s*(?:万字|本|册|章|小时|分钟|天|个|%)");

    /** 数据清单句：一句话里并排 3 个及以上带单位数字 */
    private static int numberListCount(String content) {
        if (content == null || content.isBlank()) {
            return 0;
        }
        int count = 0;
        for (String sentence : content.split("[。！？\\n]")) {
            if (measureNumberCount(sentence) >= 3) {
                count++;
            }
        }
        return count;
    }

    private static int measureNumberCount(String sentence) {
        var matcher = MEASURE_NUMBER_PATTERN.matcher(sentence);
        int count = 0;
        while (matcher.find()) {
            count++;
        }
        return count;
    }

    private static List<String> numberListSamples(String content, int limit) {
        List<String> samples = new ArrayList<>();
        if (content == null || content.isBlank()) {
            return samples;
        }
        for (String sentence : content.split("[。！？\\n]")) {
            String cleaned = sentence.trim();
            if (cleaned.isEmpty() || measureNumberCount(cleaned) < 3) {
                continue;
            }
            samples.add(cleaned.length() > 50 ? cleaned.substring(0, 50) + "…" : cleaned);
            if (samples.size() >= limit) {
                break;
            }
        }
        return samples;
    }

    private static final Pattern CHAPTER_REF_PATTERN =
            Pattern.compile("上一章|前一章|下一章|上一节|前一节|下一节|第\\s*[一二三四五六七八九十0-9]+\\s*章");

    private static final Pattern BOOK_TITLE_PATTERN = Pattern.compile("《([^》]{1,40})》");

    /** 模板化提示语：出现在正文里就会把叙述拉回报告腔，命中即判文风不达标 */
    private static final List<String> BANNED_PHRASES = List.of(
            "值得单独说", "值得单独看", "值得单独一提", "值得单独拎",
            "有意思的是", "值得一提的是", "值得注意的是", "需要注意的是",
            "反常识的地方", "反常识的是", "更能说明", "值得留意", "换句话说",
            "总而言之", "综上所述", "总的来说", "不难发现", "由此可见");

    /** 统计术语：正文里出现就会把叙述拉回分析报告腔，要求改写成日常说法 */
    private static final List<String> TECHNICAL_TERMS = List.of(
            "中位数", "中位", "分位数", "间隔", "占比", "分布", "分桶", "样本",
            "均值", "方差", "相关性", "完成率", "同比", "环比");

    private static List<String> technicalTermHits(String content) {
        List<String> hits = new ArrayList<>();
        if (content == null || content.isBlank()) {
            return hits;
        }
        for (String term : TECHNICAL_TERMS) {
            if (content.contains(term)) {
                hits.add(term);
            }
        }
        return hits;
    }

    private static List<String> bannedPhraseHits(String content) {
        List<String> hits = new ArrayList<>();
        if (content == null || content.isBlank()) {
            return hits;
        }
        for (String phrase : BANNED_PHRASES) {
            if (content.contains(phrase)) {
                hits.add(phrase);
            }
        }
        return hits;
    }

    private static boolean hasChapterReference(String content) {
        return content != null && CHAPTER_REF_PATTERN.matcher(content).find();
    }

    /** 成对排比：同一句里两个分句用同一套结构并排，例如「收书是……，读完是……」「要么……，要么……」 */
    private static int parallelCount(String content) {
        if (content == null || content.isBlank()) {
            return 0;
        }
        int count = 0;
        for (String sentence : content.split("[。！？\\n]")) {
            String cleaned = sentence.trim();
            if (!cleaned.isEmpty() && looksParallel(cleaned)) {
                count++;
            }
        }
        return count;
    }

    private static boolean looksParallel(String sentence) {
        String[] clauses = sentence.split("[，,、；;]");
        if (clauses.length < 2) {
            return false;
        }
        for (int i = 0; i < clauses.length; i++) {
            for (int j = i + 1; j < clauses.length; j++) {
                if (clausePairParallel(clauses[i].trim(), clauses[j].trim())) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean clausePairParallel(String a, String b) {
        if (a.isEmpty() || b.isEmpty()) {
            return false;
        }
        for (String prefix : List.of("要么", "一个", "一本", "一种", "一面", "有的", "一层", "一边")) {
            if (a.startsWith(prefix) && b.startsWith(prefix)) {
                return true;
            }
        }
        // 「都……都……」只有在两个分句都以「都」起头时才算排比；
        // 「两本都是短篇结构，都从未打开」属于自然续写，不应误判
        if (a.startsWith("都") && b.startsWith("都")) {
            return true;
        }
        if (a.contains("写的是") && b.contains("写的是")) {
            return true;
        }
        if ((a.startsWith("没有") && b.startsWith("也没有"))
                || (b.startsWith("没有") && a.startsWith("也没有"))) {
            return true;
        }
        // 「X 是 A，Y 是 B」：两个分句的系动词位置相同，且都在句首主语之后
        int ia = a.indexOf('是');
        int ib = b.indexOf('是');
        return ia >= 0 && ib >= 0 && ia == ib && ia <= 4;
    }

    private static List<String> parallelSamples(String content, int limit) {
        List<String> samples = new ArrayList<>();
        if (content == null || content.isBlank()) {
            return samples;
        }
        for (String sentence : content.split("[。！？\\n]")) {
            String cleaned = sentence.trim();
            if (cleaned.isEmpty() || !looksParallel(cleaned)) {
                continue;
            }
            samples.add(cleaned.length() > 50 ? cleaned.substring(0, 50) + "…" : cleaned);
            if (samples.size() >= limit) {
                break;
            }
        }
        return samples;
    }

    /** 抽出含对比句式的句子，重试时直接指给模型看 */
    private static List<String> contrastSamples(String content, int limit) {
        List<String> samples = new ArrayList<>();
        if (content == null || content.isBlank()) {
            return samples;
        }
        for (String sentence : content.split("[。！？\\n]")) {
            String cleaned = sentence.trim();
            if (cleaned.isEmpty()) {
                continue;
            }
            if (cleaned.contains("不是") || cleaned.contains("而是") || cleaned.contains("并非")) {
                samples.add(cleaned.length() > 50 ? cleaned.substring(0, 50) + "…" : cleaned);
                if (samples.size() >= limit) {
                    break;
                }
            }
        }
        return samples;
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
