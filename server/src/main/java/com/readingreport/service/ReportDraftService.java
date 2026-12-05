package com.readingreport.service;

import com.readingreport.client.DeepSeekClient;
import com.readingreport.config.DeepSeekProperties;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 单章试跑：把事实包塞给模型，只生成一章，用来对比「给内容」和「只给统计」的差别。
 */
@Service
public class ReportDraftService {

    static final String SYSTEM_PROMPT = """
            你是一位资深阅读行为分析师，正在为一位微信读书用户写深度阅读画像报告。

            必须遵守的规则：
            1. 只能使用事实包里出现的信息。事实包里没有的书名、作者、数字，一个都不能编。
            2. 不要复述统计数字。每个数字都要服务于一个解释：它说明了这个人什么。
            3. 最重要的一条：把行为和书的内容绑定起来。不要只说「读完 19 本」，而要说清这 19 本是什么书、它们共同的内容特征是什么、所以说明了什么样的口味。
            4. 事实包里标了「疑似短篇集」的书，如果用户只读了部分篇章就离开，不要判定为不喜欢这本书，应理解为选集式阅读。
            5. 用连续段落写作。不要小标题，不要编号列表，不要「首先、其次、最后」。
            6. 语气要像一个人在说话。禁止使用「数据显示」「综上所述」「值得注意的是」「不难看出」这类模板腔。
            7. 全文用中文。
            8. 不得推断事实包没有提供的个人信息，包括性别、年龄、职业、学历、居住地、婚恋状态。一律用「这位读者」或「这个人」称呼，全文禁止出现「他」「她」。
            9. 只描述事实直接支持的东西。累计时长、进度、日期可以引用和横向对比，但不能由此推出阅读速度（快、慢）、阅读频率、跨年度的周期性习惯、情绪状态或生活处境。例如事实包里只有 2026 年 9 月的两条记录，就不能说「每年秋天都会想起这本书」；没有速度字段，就不能说「读得不慢」。
            10. 书没有简介时，不要描述它的内容，只能谈体量和阅读行为。
            11. 时间线（D 块）要用起来：哪几个月批量加入、哪几个月集中读完、同一本书换版本的时间差、同一作者的重复出现，都是偏好强度的证据，不要写成流水账。
            """;

    private static final Map<String, String> CHAPTERS = new LinkedHashMap<>();

    static {
        CHAPTERS.put("overview", "总览");
        CHAPTERS.put("preference", "阅读偏好画像");
        CHAPTERS.put("timeline", "偏好时间线");
        CHAPTERS.put("clock", "阅读时间点");
        CHAPTERS.put("shelf", "书架分层");
        CHAPTERS.put("recommend", "精细推荐");
    }

    private final FactPackService factPackService;
    private final DeepSeekClient deepSeekClient;
    private final DeepSeekProperties deepSeekProperties;
    private final ReportValidator reportValidator;

    public ReportDraftService(FactPackService factPackService,
                              DeepSeekClient deepSeekClient,
                              DeepSeekProperties deepSeekProperties,
                              ReportValidator reportValidator) {
        this.factPackService = factPackService;
        this.deepSeekClient = deepSeekClient;
        this.deepSeekProperties = deepSeekProperties;
        this.reportValidator = reportValidator;
    }

    public record DraftResult(String chapter, String content, int factPackChars, int factPackBooks,
                              int promptTokens, int completionTokens, long elapsedMs, String model) {
    }

    public record ValidatedDraft(String chapter, String content, boolean passed, int attempts,
                                 List<String> issues, int factPackChars, int factPackBooks,
                                 int promptTokens, int completionTokens, long elapsedMs) {
    }

    /**
     * 生成 → 校验 → 不通过就带着问题清单重写一次。
     * 重写后仍不通过时不再继续，把问题返回给调用方决定是否采用。
     */
    public ValidatedDraft draftWithValidation(long userId, String chapter, int maxBooks, boolean withContent,
                                              String extraInstruction, String apiKey) {
        FactPackService.FactPack pack = factPackService.build(userId, maxBooks, withContent);
        String chapterKey = CHAPTERS.containsKey(chapter) ? chapter : "preference";
        String chapterName = CHAPTERS.get(chapterKey);

        DeepSeekClient.Completion first = deepSeekClient.chat(
                SYSTEM_PROMPT, buildUserPrompt(pack.text(), chapterName, extraInstruction), apiKey);
        ReportValidator.ValidationResult firstCheck = reportValidator.validate(userId, first.content());
        if (firstCheck.passed()) {
            return new ValidatedDraft(chapterKey, first.content(), true, 1, List.of(),
                    pack.charCount(), pack.bookCount(),
                    first.promptTokens(), first.completionTokens(), first.elapsedMs());
        }

        String fixInstruction = "上一版内容存在以下与事实不符之处，必须逐条修正后重写整章：\n- "
                + String.join("\n- ", firstCheck.issues());
        String retryExtra = extraInstruction == null || extraInstruction.isBlank()
                ? fixInstruction : extraInstruction + "\n" + fixInstruction;

        DeepSeekClient.Completion second = deepSeekClient.chat(
                SYSTEM_PROMPT, buildUserPrompt(pack.text(), chapterName, retryExtra), apiKey);
        ReportValidator.ValidationResult secondCheck = reportValidator.validate(userId, second.content());

        return new ValidatedDraft(chapterKey, second.content(), secondCheck.passed(), 2,
                firstCheck.issues(), pack.charCount(), pack.bookCount(),
                second.promptTokens(), second.completionTokens(), second.elapsedMs());
    }

    public DraftResult draft(long userId, String chapter, int maxBooks, boolean withContent,
                             String extraInstruction, String apiKey) {
        FactPackService.FactPack pack = factPackService.build(userId, maxBooks, withContent);
        String chapterKey = CHAPTERS.containsKey(chapter) ? chapter : "preference";
        String chapterName = CHAPTERS.get(chapterKey);

        DeepSeekClient.Completion completion = deepSeekClient.chat(
                SYSTEM_PROMPT,
                buildUserPrompt(pack.text(), chapterName, extraInstruction),
                apiKey);

        return new DraftResult(chapterKey, completion.content(), pack.charCount(), pack.bookCount(),
                completion.promptTokens(), completion.completionTokens(), completion.elapsedMs(),
                deepSeekProperties.getModel());
    }

    private String buildUserPrompt(String factPack, String chapterName, String extraInstruction) {
        String base = """
                下面是这位微信读书用户的完整事实包。

                ===== 事实包开始 =====
                %s
                ===== 事实包结束 =====

                请写「%s」这一章，800 到 1200 字。
                必须做到：
                1. 至少具体引用 5 本书，说清它们的题材、写法、时代或叙事结构如何构成了证据。
                2. 每一个判断都能在事实包里找到对应数据，不要下没有依据的结论。
                3. 不要把事实包里的统计数字换个说法再念一遍，要让数字解释这个人。
                """.formatted(factPack, chapterName);

        if (extraInstruction != null && !extraInstruction.isBlank()) {
            return base + "\n补充要求：" + extraInstruction;
        }
        return base;
    }
}
