package com.tomato.config;

import java.util.Map;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class HomeController {
    private final JdbcClient db;

    public HomeController(JdbcClient db) {
        this.db = db;
    }

    @GetMapping("/")
    Map<String, String> home() {
        return Map.of("service", "tomato-live", "docs", "/docs", "health", "/health");
    }

    @GetMapping("/health")
    Map<String, String> health() {
        db.sql("SELECT 1").query(Integer.class).single();
        return Map.of("status", "UP");
    }
}
