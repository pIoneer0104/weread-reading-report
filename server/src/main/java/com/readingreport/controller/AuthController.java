package com.readingreport.controller;

import com.readingreport.common.ApiResponse;
import com.readingreport.common.UserContext;
import com.readingreport.entity.User;
import com.readingreport.exception.AuthException;
import com.readingreport.mapper.UserMapper;
import com.readingreport.service.AuthService;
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
