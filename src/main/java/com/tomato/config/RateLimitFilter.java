package com.tomato.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.auth.AuthUser;
import com.tomato.common.GlobalErrorHandler;
import com.tomato.common.RateLimiter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.time.Duration;
import org.springframework.core.annotation.Order;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/** Requests per minute, only on the endpoints that are costly or guessable. */
@Component
@Order(2)
public class RateLimitFilter extends OncePerRequestFilter {
    private final RateLimiter limiter;
    private final ObjectMapper json;

    public RateLimitFilter(RateLimiter limiter, ObjectMapper json) {
        this.limiter = limiter;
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

        Duration wait = limit > 0 ? ask(req, path, limit) : Duration.ZERO;
        if (!wait.isZero()) {
            res.setStatus(429);
            res.setHeader("Retry-After", String.valueOf(wait.toSeconds() + 1));
            res.setContentType("application/json");
            json.writeValue(res.getWriter(), GlobalErrorHandler.body("RATE_LIMITED", "Too many requests"));
            return;
        }
        chain.doFilter(req, res);
    }

    private Duration ask(HttpServletRequest req, String path, int limit) {
        String who = req.getAttribute("user") instanceof AuthUser u ? u.id().toString() : req.getRemoteAddr();
        try {
            return limiter.ask(path + ":" + who, limit, Duration.ofMinutes(1));
        } catch (DataAccessException e) {
            return Duration.ZERO; // a limiter outage must not take the API down with it
        }
    }
}
