package com.readingreport.controller;

import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;

/**
 * 页面路由：首页、绑定 Key 页、报告页。
 * 页面本身不校验登录，token 存在浏览器本地，由前端决定跳转。
 */
@Controller
public class PageController {

    @GetMapping("/")
    public String index() {
        return "index";
    }

    @GetMapping("/bind")
    public String bind() {
        return "bind";
    }

    @GetMapping("/report")
    public String report() {
        return "report";
    }
}
