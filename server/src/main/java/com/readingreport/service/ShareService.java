package com.readingreport.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.readingreport.entity.Report;
import com.readingreport.entity.ShareLink;
import com.readingreport.entity.User;
import com.readingreport.exception.NotFoundException;
import com.readingreport.mapper.ReportMapper;
import com.readingreport.mapper.ShareLinkMapper;
import com.readingreport.mapper.UserMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

import java.security.SecureRandom;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;

/**
 * 分享卡片与短链：短码用安全随机数生成，默认 30 天过期，支持撤销。
 * 短码只存映射，卡片数据在渲染时按报告 ID 读取，避免把整份报告复制一份到分享表。
 */
@Service
public class ShareService {

    private static final Logger log = LoggerFactory.getLogger(ShareService.class);
    private static final String REPORT_TYPE_LONGFORM = "longform";
    private static final String REPORT_TYPE_FULL = "full";
    private static final String ALPHABET = "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ";
    private static final int CODE_LENGTH = 8;
    private static final int MAX_CODE_RETRY = 5;
    private static final DateTimeFormatter DATE_FORMAT = DateTimeFormatter.ofPattern("yyyy.MM.dd");
    private static final SecureRandom RANDOM = new SecureRandom();

    private final ShareLinkMapper shareLinkMapper;
    private final ReportMapper reportMapper;
    private final UserMapper userMapper;
    private final ObjectMapper objectMapper;
    private final long expireDays;

    public ShareService(ShareLinkMapper shareLinkMapper, ReportMapper reportMapper,
                        UserMapper userMapper, ObjectMapper objectMapper,
                        @Value("${app.share.expire-days:30}") long expireDays) {
        this.shareLinkMapper = shareLinkMapper;
        this.reportMapper = reportMapper;
        this.userMapper = userMapper;
        this.objectMapper = objectMapper;
        this.expireDays = expireDays;
    }

    public record ShareBook(int rank, String title, String author, String score, String reason) {
    }

    public record ShareCard(String nickname, String motifSentence, String headline, String date,
                            int shelfTotal, int finishedBooks, String hours, int readDays, int noteCount,
                            int totalWords, int chapterCount, List<ShareBook> books,
                            String shortCode, long reportId, int viewCount, long ownerId) {
    }

    /** 为当前用户最近一次长文报告创建（或复用）短链，返回短码。 */
    public String createCode(long userId) {
        Report longform = latestReport(userId, REPORT_TYPE_LONGFORM);
        if (longform == null) {
            throw new NotFoundException("还没有生成报告，先回首页生成一次");
        }
        Report full = latestReport(userId, REPORT_TYPE_FULL);

        ShareLink existing = shareLinkMapper.selectOne(new LambdaQueryWrapper<ShareLink>()
                .eq(ShareLink::getUserId, userId)
                .eq(ShareLink::getLongformReportId, longform.getId())
                .eq(ShareLink::getRevoked, 0)
                .and(w -> w.isNull(ShareLink::getExpiresAt)
                        .or().gt(ShareLink::getExpiresAt, LocalDateTime.now()))
                .orderByDesc(ShareLink::getId)
                .last("LIMIT 1"));
        if (existing != null) {
            return existing.getCode();
        }

        for (int attempt = 0; attempt < MAX_CODE_RETRY; attempt++) {
            ShareLink link = new ShareLink();
            link.setCode(randomCode());
            link.setUserId(userId);
            link.setReportId(full == null ? 0L : full.getId());
            link.setLongformReportId(longform.getId());
            link.setViewCount(0);
            link.setExpiresAt(LocalDateTime.now().plusDays(expireDays));
            link.setRevoked(0);
            try {
                shareLinkMapper.insert(link);
                return link.getCode();
            } catch (DuplicateKeyException e) {
                log.warn("分享短码碰撞，重试第 {} 次", attempt + 1);
            }
        }
        throw new IllegalStateException("分享短码生成失败，请稍后重试");
    }

    /** 撤销分享：只能撤销自己的短链，不存在或非本人统一返回 404，避免泄露短码归属。 */
    public void revoke(long userId, String code) {
        ShareLink link = shareLinkMapper.selectOne(new LambdaQueryWrapper<ShareLink>()
                .eq(ShareLink::getCode, code)
                .last("LIMIT 1"));
        if (link == null || !link.getUserId().equals(userId)) {
            throw new NotFoundException("分享链接不存在");
        }
        shareLinkMapper.update(null, new LambdaUpdateWrapper<ShareLink>()
                .eq(ShareLink::getId, link.getId())
                .set(ShareLink::getRevoked, 1));
    }

    /** 公开访问：按短码取卡片，并累加浏览量。 */
    public ShareCard getCardByCode(String code) {
        ShareLink link = shareLinkMapper.selectOne(new LambdaQueryWrapper<ShareLink>()
                .eq(ShareLink::getCode, code)
                .last("LIMIT 1"));
        if (link == null || nz(link.getRevoked()) == 1
                || (link.getExpiresAt() != null && link.getExpiresAt().isBefore(LocalDateTime.now()))) {
            throw new NotFoundException("分享链接不存在或已失效");
        }
        shareLinkMapper.update(null, new LambdaUpdateWrapper<ShareLink>()
                .eq(ShareLink::getId, link.getId())
                .setSql("view_count = view_count + 1"));
        return buildCard(link, nz(link.getViewCount()) + 1);
    }

    private ShareCard buildCard(ShareLink link, int viewCount) {
        User user = userMapper.selectById(link.getUserId());
        Report full = link.getReportId() != null && link.getReportId() > 0
                ? reportMapper.selectById(link.getReportId()) : null;
        Report longform = reportMapper.selectById(link.getLongformReportId());

        JsonNode fullJson = full == null ? null : readJson(full.getContentJson());
        JsonNode longJson = longform == null ? null : readJson(longform.getContentJson());

        JsonNode overview = fullJson == null ? null : fullJson.path("overview");
        JsonNode preference = fullJson == null ? null : fullJson.path("preference");
        JsonNode closing = fullJson == null ? null : fullJson.path("closing");

        String nickname = user != null && user.getNickname() != null && !user.getNickname().isBlank()
                ? user.getNickname() : "你";
        String motif = text(preference, "motifSentence");
        if (motif == null || motif.isBlank()) {
            motif = "在书页之间，找到自己的节奏。";
        }
        String headline = text(closing, "headline");
        String date = longform != null && longform.getCreatedAt() != null
                ? longform.getCreatedAt().format(DATE_FORMAT) : "";

        long seconds = overview == null ? 0 : overview.path("totalReadSeconds").asLong(0);
        String hours = String.format("%.1f", seconds / 3600.0);
        int totalWords = longJson == null ? 0 : longJson.path("totalWords").asInt(0);
        int chapterCount = longJson != null && longJson.path("chapters").isArray()
                ? longJson.path("chapters").size() : 7;

        List<ShareBook> books = new ArrayList<>();
        JsonNode inShelf = fullJson == null ? null : fullJson.path("recommendations").path("inShelf");
        if (inShelf != null && inShelf.isArray()) {
            for (JsonNode item : inShelf) {
                if (books.size() >= 3) break;
                books.add(new ShareBook(books.size() + 1,
                        item.path("title").asText("未命名"),
                        item.path("author").asText(""),
                        String.format("%.1f", item.path("score").asDouble(0)),
                        pickReason(item.path("reasons"))));
            }
        }

        return new ShareCard(nickname, motif.trim(), headline, date,
                overview == null ? 0 : overview.path("shelfTotal").asInt(0),
                overview == null ? 0 : overview.path("finishedBooks").asInt(0),
                hours,
                overview == null ? 0 : overview.path("readDays").asInt(0),
                overview == null ? 0 : overview.path("noteCount").asInt(0),
                totalWords, chapterCount, books, link.getCode(),
                link.getLongformReportId() == null ? 0 : link.getLongformReportId(), viewCount,
                link.getUserId() == null ? 0 : link.getUserId());
    }

    private Report latestReport(long userId, String reportType) {
        return reportMapper.selectOne(new LambdaQueryWrapper<Report>()
                .eq(Report::getUserId, userId)
                .eq(Report::getReportType, reportType)
                .isNotNull(Report::getContentJson)
                .ne(Report::getContentJson, "")
                .orderByDesc(Report::getCreatedAt)
                .last("LIMIT 1"));
    }

    /** 分享卡对外展示，优先取母题 / 基调这类内容理由，避免暴露内部打分细节。 */
    private static String pickReason(JsonNode reasons) {
        if (reasons == null || !reasons.isArray() || reasons.isEmpty()) {
            return "母题与阅读偏好高度重合";
        }
        String fallback = null;
        for (JsonNode reason : reasons) {
            String text = reason.path("text").asText("");
            if (text.isBlank()) continue;
            if (text.contains("母题")) return text;
            if (fallback == null && text.contains("基调")) fallback = text;
        }
        if (fallback != null) return fallback;
        for (JsonNode reason : reasons) {
            String text = reason.path("text").asText("");
            if (!text.isBlank() && !text.contains("性别未采集")) return text;
        }
        return "母题与阅读偏好高度重合";
    }

    private JsonNode readJson(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            return objectMapper.readTree(json);
        } catch (Exception e) {
            log.warn("分享卡片解析报告 JSON 失败：{}", e.getMessage());
            return null;
        }
    }

    private static String text(JsonNode node, String field) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return null;
        }
        JsonNode value = node.get(field);
        return value == null || value.isNull() ? null : value.asText();
    }

    private static int nz(Integer value) {
        return value == null ? 0 : value;
    }

    private static String randomCode() {
        StringBuilder sb = new StringBuilder(CODE_LENGTH);
        for (int i = 0; i < CODE_LENGTH; i++) {
            sb.append(ALPHABET.charAt(RANDOM.nextInt(ALPHABET.length())));
        }
        return sb.toString();
    }
}
