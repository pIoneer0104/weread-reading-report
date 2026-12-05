package com.readingreport.controller;

import com.readingreport.common.ApiResponse;
import com.readingreport.common.UserContext;
import com.readingreport.service.ShareService;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.support.ServletUriComponentsBuilder;

/**
 * 分享短链发号与撤销。短码为随机串，默认 30 天过期，重复调用复用同一条有效短链。
 */
@RestController
@RequestMapping("/api/share")
public class ShareController {

    private final ShareService shareService;

    public ShareController(ShareService shareService) {
        this.shareService = shareService;
    }

    public record LinkResult(String code, String url) {
    }

    @PostMapping("/link")
    public ApiResponse<LinkResult> link() {
        String code = shareService.createCode(UserContext.require());
        String url = ServletUriComponentsBuilder.fromCurrentContextPath()
                .path("/s/").path(code).toUriString();
        return ApiResponse.ok(new LinkResult(code, url));
    }

    @DeleteMapping("/link/{code}")
    public ApiResponse<Void> revoke(@PathVariable String code) {
        shareService.revoke(UserContext.require(), code);
        return ApiResponse.ok(null);
    }
}
