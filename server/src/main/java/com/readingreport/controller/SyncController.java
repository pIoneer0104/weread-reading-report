package com.readingreport.controller;

import com.readingreport.common.ApiResponse;
import com.readingreport.common.UserContext;
import com.readingreport.entity.User;
import com.readingreport.exception.AuthException;
import com.readingreport.mapper.UserMapper;
import com.readingreport.service.ApiKeyCipher;
import com.readingreport.service.BehaviorSyncService;
import com.readingreport.service.BookContentSyncService;
import com.readingreport.service.ContentSyncResult;
import com.readingreport.service.SyncResult;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 正式同步接口：登录后用库里已加密保存的 Key 拉取数据，
 * 不依赖调试接口，生产环境（debug 关闭）也能用。
 */
@RestController
@RequestMapping("/api/sync")
public class SyncController {

    private final UserMapper userMapper;
    private final ApiKeyCipher apiKeyCipher;
    private final BehaviorSyncService behaviorSyncService;
    private final BookContentSyncService bookContentSyncService;

    public SyncController(UserMapper userMapper,
                          ApiKeyCipher apiKeyCipher,
                          BehaviorSyncService behaviorSyncService,
                          BookContentSyncService bookContentSyncService) {
        this.userMapper = userMapper;
        this.apiKeyCipher = apiKeyCipher;
        this.behaviorSyncService = behaviorSyncService;
        this.bookContentSyncService = bookContentSyncService;
    }

    @PostMapping("/behavior")
    public ApiResponse<SyncResult> behavior() {
        long userId = UserContext.require();
        return ApiResponse.ok(behaviorSyncService.sync(userId, currentKey(userId)));
    }

    /**
     * 书籍简介与章节结构同步。书多时会比较久，可用 limit 分批跑，onlyMissing=true 断点续跑。
     */
    @PostMapping("/content")
    public ApiResponse<ContentSyncResult> content(@RequestParam(defaultValue = "0") int limit,
                                                  @RequestParam(defaultValue = "true") boolean onlyMissing,
                                                  @RequestParam(defaultValue = "800") long intervalMs) {
        long userId = UserContext.require();
        return ApiResponse.ok(bookContentSyncService.sync(currentKey(userId), limit, onlyMissing, intervalMs));
    }

    private String currentKey(long userId) {
        User user = userMapper.selectById(userId);
        if (user == null) {
            throw new AuthException("用户不存在");
        }
        return apiKeyCipher.decrypt(user.getApiKeyCipher());
    }
}
