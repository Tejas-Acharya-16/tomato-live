package com.tomato.config;

import io.swagger.v3.oas.annotations.Hidden;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.net.URI;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.ModelAndView;

@RestController
@Tag(name = "Health")
public class HomeController {
    private final JdbcClient db;
    private final boolean demo;
    private final String server;

    public HomeController(JdbcClient db, @Value("${app.eval-enabled}") boolean demo, @Value("${app.server-name}") String server) {
        this.db = db;
        this.demo = demo;
        this.server = server;
    }

    /** A browser gets the demo page; a program gets a small index of where to look. */
    @Hidden
    @GetMapping("/")
    ResponseEntity<?> home(@RequestHeader(value = "Accept", defaultValue = "") String accept) {
        if (demo && accept.contains("text/html")) {
            return ResponseEntity.status(HttpStatus.FOUND).location(URI.create("/demo.html")).build();
        }
        return ResponseEntity.ok(Map.of("service", "tomato-live", "docs", "/docs", "health", "/health"));
    }

    /** The address many tools try first. */
    @Hidden
    @GetMapping("/openapi.json")
    ModelAndView openApi() {
        return new ModelAndView("forward:/v3/api-docs");
    }

    @Operation(summary = "Is the server up, database included?")
    @GetMapping("/health")
    Map<String, String> health() {
        db.sql("SELECT 1").query(Integer.class).single();
        return Map.of("status", "UP", "server", server);
    }

    /** For the load balancer. Without the database: if that is down, moving to another server does not help. */
    @Hidden
    @GetMapping("/alive")
    Map<String, String> alive() {
        return Map.of("server", server);
    }
}
