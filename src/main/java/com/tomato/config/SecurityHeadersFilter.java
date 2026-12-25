package com.tomato.config;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/** Tells browsers what the pages of this server may do, and which server answered. First in line, so that error replies carry them too. */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class SecurityHeadersFilter extends OncePerRequestFilter {
    // Scripts only from here and, for the map, from unpkg (pinned by hash in demo.html). No page may frame this one.
    private static final String CONTENT_POLICY = "default-src 'self'; script-src 'self' https://unpkg.com; "
            + "style-src 'self' 'unsafe-inline' https://unpkg.com; font-src 'self'; "
            + "img-src 'self' data: https://unpkg.com https://tile.openstreetmap.org; "
            + "frame-ancestors 'none'; base-uri 'none'; form-action 'self'";

    private final String server;

    public SecurityHeadersFilter(@Value("${app.server-name}") String server) {
        this.server = server;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain)
            throws ServletException, IOException {
        res.setHeader("Content-Security-Policy", CONTENT_POLICY);
        res.setHeader("X-Content-Type-Options", "nosniff");
        res.setHeader("X-Frame-Options", "DENY");
        res.setHeader("Referrer-Policy", "strict-origin-when-cross-origin"); // the map tiles need to see the site, not the path
        res.setHeader("X-Served-By", server);
        if (req.isSecure()) res.setHeader("Strict-Transport-Security", "max-age=31536000");
        chain.doFilter(req, res);
    }
}
