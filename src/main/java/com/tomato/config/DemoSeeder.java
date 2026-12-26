package com.tomato.config;

import com.tomato.auth.Role;
import com.tomato.auth.UserService;
import com.tomato.common.ApiException;
import com.tomato.common.Point;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

/** Creates the test logins listed in the README, only when DEMO_PASSWORD is set. */
@Component
public class DemoSeeder implements ApplicationRunner {
    private final UserService users;
    private final String password;

    public DemoSeeder(UserService users, @Value("${app.demo-password}") String password) {
        this.users = users;
        this.password = password;
    }

    @Override
    public void run(ApplicationArguments args) {
        if (password.isBlank()) return;
        Point bangalore = new Point(12.9716, 77.5946);
        for (Role role : Role.values()) {
            String email = role.name().toLowerCase() + "@demo.tomato";
            if (users.exists(email)) continue;
            try {
                users.create(role, "Demo " + role, email, password, bangalore, 2);
            } catch (ApiException e) {
                // Two servers started at the same moment, and the other one was faster.
                if (!e.code.equals("EMAIL_TAKEN")) throw e;
            }
        }
    }
}
