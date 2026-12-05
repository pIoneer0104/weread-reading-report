package com.readingreport.controller;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Map;

@RestController
public class HealthController {

    private final JdbcTemplate jdbcTemplate;

    public HealthController(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @GetMapping("/health")
    public Map<String, Object> health() {
        return Map.of(
                "status", "ok",
                "app", "reading-report-server",
                "time", LocalDateTime.now().toString()
        );
    }

    @GetMapping("/health/db")
    public Map<String, Object> healthDb() {
        Map<String, Object> result = new LinkedHashMap<>();
        try {
            Integer tableCount = jdbcTemplate.queryForObject(
                    "select count(*) from information_schema.tables where table_schema = 'reading_report'",
                    Integer.class);
            result.put("status", "ok");
            result.put("database", "reading_report");
            result.put("tables", tableCount);
        } catch (Exception e) {
            result.put("status", "error");
            result.put("message", e.getMessage());
        }
        return result;
    }

    @GetMapping(value = "/", produces = "text/plain;charset=UTF-8")
    public String index() {
        return "阅读画像报告 后端已启动";
    }
}
