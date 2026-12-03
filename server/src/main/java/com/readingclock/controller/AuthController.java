package com.readingclock.controller;

import com.readingclock.common.ApiResponse;
import com.readingclock.common.UserContext;
import com.readingclock.entity.User;
import com.readingclock.exception.AuthException;
import com.readingclock.mapper.UserMapper;
import com.readingclock.service.AuthService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/auth")
public class AuthController {

    private final AuthService authService;
    private final UserMapper userMapper;

    public AuthController(AuthService authService, UserMapper userMapper) {
        this.authService = authService;
        this.userMapper = userMapper;
    }

    @PostMapping("/login")
    public ApiResponse<AuthService.LoginResult> login(@RequestBody LoginRequest request) {
        return ApiResponse.ok(authService.login(request.apiKey()));
    }

    @GetMapping("/me")
    public ApiResponse<Me> me() {
        User user = userMapper.selectById(UserContext.require());
        if (user == null) {
            throw new AuthException("用户不存在");
        }
        return ApiResponse.ok(new Me(user.getId(), user.getVid(), user.getNickname()));
    }

    public record LoginRequest(String apiKey) {
    }

    public record Me(long userId, String vid, String nickname) {
    }
}
