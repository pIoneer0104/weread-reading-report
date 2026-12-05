package com.readingreport.controller;

import com.readingreport.exception.NotFoundException;
import com.readingreport.service.ShareService;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.servlet.support.ServletUriComponentsBuilder;

import java.net.URI;

/**
 * 分享相关页面：发号入口、公开只读卡片、短链 302。
 * 卡片页不校验登录，只暴露昵称、统计、母题与三本推荐，不包含笔记与完整正文。
 */
@Controller
public class SharePageController {

    private final ShareService shareService;

    public SharePageController(ShareService shareService) {
        this.shareService = shareService;
    }

    @GetMapping("/share")
    public String share() {
        return "share";
    }

    @GetMapping("/share/{code}")
    public String card(@PathVariable String code, Model model) {
        try {
            model.addAttribute("card", shareService.getCardByCode(code));
            model.addAttribute("code", code);
            model.addAttribute("shortUrl", ServletUriComponentsBuilder.fromCurrentContextPath()
                    .path("/s/").path(code).toUriString());
            return "share-card";
        } catch (NotFoundException e) {
            return "redirect:/";
        }
    }

    @GetMapping("/s/{code}")
    public ResponseEntity<Void> shortLink(@PathVariable String code) {
        return ResponseEntity.status(HttpStatus.FOUND)
                .location(URI.create("/share/" + code))
                .build();
    }
}
