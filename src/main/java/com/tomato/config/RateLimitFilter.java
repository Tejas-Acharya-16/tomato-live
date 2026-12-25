package com.tomato.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.auth.AuthUser;
import com.tomato.common.GlobalErrorHandler;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.time.Duration;
import org.springframework.core.annotation.Order;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/** Fixed one-minute windows in Redis, only on the endpoints that are costly or guessable. */
@Component
@Order(2)
public class RateLimitFilter extends OncePerRequestFilter {
    private final StringRedisTemplate redis;
    private final ObjectMapper json;

    public RateLimitFilter(StringRedisTemplate redis, ObjectMapper json) {
        this.redis = redis;
        this.json = json;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain)
            throws ServletException, IOException {
        // getServletPath is the decoded path the router sees; the raw URI could be written as /%61pi/...
        String path = req.getServletPath();
        int limit = 0;
        if (path.startsWith("/api/auth/")) limit = 60;
        else if (path.equals("/api/eval/actors")) limit = 120;
        else if (path.equals("/api/demo/session")) limit = 20;
        else if (path.equals("/api/support/ask")) limit = 30;
        else if (path.equals("/api/orders") && req.getMethod().equals("POST")) limit = 600;

        if (limit > 0 && overLimit(req, path, limit)) {
            res.setStatus(429);
            res.setHeader("Retry-After", "60");
            res.setContentType("application/json");
            json.writeValue(res.getWriter(), GlobalErrorHandler.body("RATE_LIMITED", "Too many requests"));
            return;
        }
        chain.doFilter(req, res);
    }

    private boolean overLimit(HttpServletRequest req, String path, int limit) {
        String who = req.getAttribute("user") instanceof AuthUser u ? u.id().toString() : req.getRemoteAddr();
        String key = "rate:" + path + ":" + who + ":" + System.currentTimeMillis() / 60_000;
        try {
            Long count = redis.opsForValue().increment(key);
            if (count != null && count == 1) redis.expire(key, Duration.ofMinutes(2));
            return count != null && count > limit;
        } catch (DataAccessException e) {
            return false; // a limiter outage must not take the API down with it
        }
    }
}
