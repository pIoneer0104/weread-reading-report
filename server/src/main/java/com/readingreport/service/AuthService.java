package com.readingreport.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.readingreport.client.WeReadClient;
import com.readingreport.entity.User;
import com.readingreport.exception.AuthException;
import com.readingreport.mapper.UserMapper;
import org.springframework.stereotype.Service;

import java.util.Map;

/**
 * 登录：用 API Key 调 /user 换 userVid，查或建用户，签发 JWT。
 * Key 只以 AES-GCM 密文落库，明文不落盘、不进日志。
 */
@Service
public class AuthService {

    private final WeReadClient weReadClient;
    private final UserMapper userMapper;
    private final ApiKeyCipher apiKeyCipher;
    private final JwtService jwtService;

    public AuthService(WeReadClient weReadClient,
                       UserMapper userMapper,
                       ApiKeyCipher apiKeyCipher,
                       JwtService jwtService) {
        this.weReadClient = weReadClient;
        this.userMapper = userMapper;
        this.apiKeyCipher = apiKeyCipher;
        this.jwtService = jwtService;
    }

    public LoginResult login(String apiKey) {
        if (apiKey == null || apiKey.isBlank()) {
            throw new AuthException("API Key 不能为空");
        }
        JsonNode info = weReadClient.call("/user", Map.of(), apiKey);
        String vid = firstText(info, "userVid", "vid");
        if (vid.isBlank()) {
            vid = info.path("user").path("userVid").asText("");
        }
        if (vid.isBlank()) {
            throw new AuthException("未能从 /user 返回中解析到 userVid");
        }
        String nickname = firstText(info, "name", "nickname");
        String cipher = apiKeyCipher.encrypt(apiKey);

        User user = userMapper.selectOne(new LambdaQueryWrapper<User>().eq(User::getVid, vid));
        if (user == null) {
            user = new User();
            user.setVid(vid);
            user.setNickname(nickname.isBlank() ? "微信读书用户" : nickname);
            user.setApiKeyCipher(cipher);
            userMapper.insert(user);
        } else {
            if (!nickname.isBlank()) {
                user.setNickname(nickname);
            }
            user.setApiKeyCipher(cipher);
            userMapper.updateById(user);
        }
        String token = jwtService.issue(user.getId(), vid);
        return new LoginResult(token, jwtService.getTtlSeconds(), user.getId(), user.getNickname(), vid);
    }

    private String firstText(JsonNode node, String... fields) {
        for (String field : fields) {
            JsonNode value = node.get(field);
            if (value != null && !value.isNull() && !value.asText("").isBlank()) {
                return value.asText();
            }
        }
        return "";
    }

    public record LoginResult(String token, long expiresIn, long userId, String nickname, String vid) {
    }
}
