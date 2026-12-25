package com.tomato.support;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.tomato.auth.AuthUser;
import io.swagger.v3.oas.annotations.Parameter;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.util.UUID;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class SupportController {
    public record Ask(@JsonAlias({"message", "query"}) @NotBlank @Size(max = 500) String question,
                      @JsonAlias("orderId") UUID orderId) {}

    private final SupportService support;

    public SupportController(SupportService support) {
        this.support = support;
    }

    @PostMapping("/api/support/ask")
    SupportService.Answer ask(@Parameter(hidden = true) @RequestAttribute("user") AuthUser user,
                              @Valid @RequestBody Ask body) {
        return support.ask(user, body.question(), body.orderId());
    }
}
