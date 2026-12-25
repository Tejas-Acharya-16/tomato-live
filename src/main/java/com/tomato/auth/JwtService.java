package com.tomato.auth;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.UUID;
import javax.crypto.SecretKey;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

@Service
public class JwtService {
    private final SecretKey key;

    public JwtService(@Value("${app.jwt-secret}") String secret) {
        byte[] bytes = secret.getBytes(StandardCharsets.UTF_8);
        if (secret.isBlank()) {
            // No secret configured: use a random one. Never fall back to a value that is in the repo.
            bytes = new byte[48];
            new SecureRandom().nextBytes(bytes);
            LoggerFactory.getLogger(JwtService.class).warn("JWT_SECRET not set; tokens will not survive a restart");
        }
        this.key = Keys.hmacShaKeyFor(bytes); // rejects keys shorter than 32 bytes
    }

    public String issue(UUID userId, Role role) {
        Instant now = Instant.now();
        return Jwts.builder()
                .subject(userId.toString())
                .claim("role", role.name())
                .issuedAt(Date.from(now))
                .expiration(Date.from(now.plus(Duration.ofHours(24))))
                .signWith(key)
                .compact();
    }

    /** Throws if the signature is wrong or the token has expired. */
    public AuthUser verify(String token) {
        Claims claims = Jwts.parser().verifyWith(key).build().parseSignedClaims(token).getPayload();
        return new AuthUser(UUID.fromString(claims.getSubject()), Role.valueOf(claims.get("role", String.class)));
    }
}
