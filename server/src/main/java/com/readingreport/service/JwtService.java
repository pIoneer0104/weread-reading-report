package com.readingreport.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.readingreport.config.AuthProperties;
import com.readingreport.exception.AuthException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;

/**
 * 极简 HS256 JWT：只签 userId 与 vid，不引入第三方依赖。
 * 未配置 auth.jwt-secret 时启动期随机生成，重启后旧 token 失效（本地开发可接受）。
 */
@Service
public class JwtService {

    private static final Logger log = LoggerFactory.getLogger(JwtService.class);
    private static final String HMAC_ALG = "HmacSHA256";

    private final byte[] key;
    private final long ttlSeconds;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public JwtService(AuthProperties properties) {
        String secret = properties.getJwtSecret();
        if (secret == null || secret.isBlank()) {
            byte[] random = new byte[32];
            new SecureRandom().nextBytes(random);
            this.key = random;
            log.warn("未配置 auth.jwt-secret，已随机生成；重启后已签发 token 将失效");
        } else {
            this.key = secret.getBytes(StandardCharsets.UTF_8);
        }
        this.ttlSeconds = Math.max(1, properties.getTokenTtlHours()) * 3600L;
    }

    public String issue(long userId, String vid) {
        long now = Instant.now().getEpochSecond();
        ObjectNode header = objectMapper.createObjectNode().put("alg", "HS256").put("typ", "JWT");
        ObjectNode payload = objectMapper.createObjectNode()
                .put("sub", userId)
                .put("vid", vid)
                .put("iat", now)
                .put("exp", now + ttlSeconds);
        String encodedHeader = base64Url(header.toString().getBytes(StandardCharsets.UTF_8));
        String encodedPayload = base64Url(payload.toString().getBytes(StandardCharsets.UTF_8));
        String signature = base64Url(hmac(encodedHeader + "." + encodedPayload));
        return encodedHeader + "." + encodedPayload + "." + signature;
    }

    public Claims verify(String token) {
        String[] parts = token.split("\\.");
        if (parts.length != 3) {
            throw new AuthException("token 格式不正确");
        }
        String expected = base64Url(hmac(parts[0] + "." + parts[1]));
        if (!MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8),
                parts[2].getBytes(StandardCharsets.UTF_8))) {
            throw new AuthException("token 签名无效");
        }
        JsonNode payload;
        try {
            payload = objectMapper.readTree(Base64.getUrlDecoder().decode(parts[1]));
        } catch (Exception e) {
            throw new AuthException("token 解析失败");
        }
        if (payload.path("exp").asLong(0) < Instant.now().getEpochSecond()) {
            throw new AuthException("登录已过期，请重新登录");
        }
        return new Claims(payload.path("sub").asLong(), payload.path("vid").asText(""));
    }

    public long getTtlSeconds() {
        return ttlSeconds;
    }

    public record Claims(long userId, String vid) {
    }

    private String base64Url(byte[] bytes) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private byte[] hmac(String data) {
        try {
            Mac mac = Mac.getInstance(HMAC_ALG);
            mac.init(new SecretKeySpec(key, HMAC_ALG));
            return mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new IllegalStateException("JWT 签名失败", e);
        }
    }
}
