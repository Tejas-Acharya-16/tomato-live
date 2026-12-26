package com.tomato.auth;

import com.tomato.common.ApiException;
import com.tomato.common.Point;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Tag(name = "Accounts")
@RequestMapping("/api/auth")
public class AuthController {
    public record Register(@NotNull Role role, @Schema(minLength = 1) @NotBlank @Size(max = 100) String name,
                           @Schema(format = "email") @NotBlank @Email @Size(max = 254) String email,
                           @NotBlank @Size(min = 8, max = 72) String password, @Valid Point location) {}

    public record Login(@Schema(minLength = 1) @NotBlank String email, @Schema(minLength = 1) @NotBlank String password) {}

    public record Session(UUID id, Role role, String token) {}

    private final UserService users;
    private final JwtService jwt;

    public AuthController(UserService users, JwtService jwt) {
        this.users = users;
        this.jwt = jwt;
    }

    @Operation(summary = "Create a customer, restaurant or rider account", description = "Admins cannot register themselves (403).")
    @PostMapping("/register")
    @ResponseStatus(HttpStatus.CREATED)
    Session register(@Valid @RequestBody Register body) {
        if (body.role() == Role.ADMIN) throw ApiException.forbidden(); // admins are never self-service
        UUID id = users.create(body.role(), body.name(), body.email(), body.password(), body.location(), 2);
        return new Session(id, body.role(), jwt.issue(id, body.role()));
    }

    @Operation(summary = "Get a token", description = "Send it as `Authorization: Bearer <token>`.")
    @PostMapping("/login")
    Session login(@Valid @RequestBody Login body) {
        AuthUser user = users.login(body.email(), body.password());
        return new Session(user.id(), user.role(), jwt.issue(user.id(), user.role()));
    }
}
