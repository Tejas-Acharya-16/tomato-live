package com.tomato.auth;

import com.tomato.common.ApiException;
import com.tomato.common.Point;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class UserService {
    private final JdbcClient db;
    private final BCryptPasswordEncoder encoder = new BCryptPasswordEncoder();

    public UserService(JdbcClient db) {
        this.db = db;
    }

    /** email and password may be null for generated test actors, which only use their token. */
    @Transactional
    public UUID create(Role role, String name, String email, String password, Point at, int capacity) {
        UUID id = UUID.randomUUID();
        try {
            db.sql("INSERT INTO users(id, role, email, password_hash, name, lat, lng) VALUES (?,?,?,?,?,?,?)")
                    .params(id, role.name(), email == null ? null : email.toLowerCase(),
                            password == null ? null : encoder.encode(password), name,
                            at == null ? null : at.lat(), at == null ? null : at.lng())
                    .update();
        } catch (DuplicateKeyException e) {
            throw ApiException.conflict("EMAIL_TAKEN", "An account with this email already exists");
        }
        if (role == Role.RIDER) {
            db.sql("INSERT INTO riders(user_id, capacity) VALUES (?,?)").params(id, capacity).update();
        }
        return id;
    }

    public AuthUser login(String email, String password) {
        var row = db.sql("SELECT id, role, password_hash FROM users WHERE email = ?")
                .param(email.toLowerCase())
                .query((rs, n) -> new Object[] {rs.getObject("id", UUID.class), rs.getString("role"), rs.getString("password_hash")})
                .optional();
        if (row.isEmpty() || row.get()[2] == null || !encoder.matches(password, (String) row.get()[2])) {
            throw new ApiException(org.springframework.http.HttpStatus.UNAUTHORIZED, "BAD_CREDENTIALS", "Wrong email or password");
        }
        return new AuthUser((UUID) row.get()[0], Role.valueOf((String) row.get()[1]));
    }

    public boolean exists(String email) {
        return db.sql("SELECT count(*) FROM users WHERE email = ?").param(email).query(Long.class).single() > 0;
    }
}
