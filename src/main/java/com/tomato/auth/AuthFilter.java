package com.tomato.auth;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.common.GlobalErrorHandler;
import io.jsonwebtoken.JwtException;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/** Everything under /api needs a valid token, except the public endpoints listed here. */
@Component
@Order(1)
public class AuthFilter extends OncePerRequestFilter {
    private final JwtService jwt;
    private final ObjectMapper json;

    public AuthFilter(JwtService jwt, ObjectMapper json) {
        this.jwt = jwt;
        this.json = json;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest req) {
        String path = req.getServletPath();
        return !path.startsWith("/api/")
                || path.startsWith("/api/auth/")
                || path.equals("/api/eval/actors")
                || path.equals("/api/demo/session") // creates the demo page's own test accounts
                || path.equals("/api/payments/webhook"); // authenticated by its HMAC signature instead
    }

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain)
            throws ServletException, IOException {
        String header = req.getHeader("Authorization");
        String token = header != null && header.startsWith("Bearer ") ? header.substring(7) : null;
        // Browsers' EventSource cannot set headers, so only the tracking stream accepts ?token=
        if (token == null && req.getServletPath().endsWith("/track")) token = req.getParameter("token");

        AuthUser user;
        try {
            user = jwt.verify(token);
        } catch (JwtException | IllegalArgumentException e) { // anything else is our fault, not a bad token
            res.setStatus(401);
            res.setContentType("application/json");
            json.writeValue(res.getWriter(), GlobalErrorHandler.body("UNAUTHENTICATED", "Missing or invalid token"));
            return;
        }
        req.setAttribute("user", user);
        chain.doFilter(req, res);
    }
}
