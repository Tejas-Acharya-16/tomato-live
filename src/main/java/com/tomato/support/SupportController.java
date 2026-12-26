package com.tomato.support;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.tomato.auth.AuthUser;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.util.UUID;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Tag(name = "Support")
public class SupportController {
    public record Ask(@Schema(example = "Why is it late?", minLength = 1) @JsonAlias({"message", "query", "text"})
                      @NotBlank @Size(max = 500) String question,
                      @Schema(description = "Default: the latest order") @JsonAlias("orderId") UUID orderId) {}

    private final SupportService support;

    public SupportController(SupportService support) {
        this.support = support;
    }

    @Operation(summary = "Ask about an order (customer)", description = "An AI model reads the order through tools and answers."
            + " `status` and `delay_reason` always come from the database. An answer that does not match the order is"
            + " replaced by a fixed one (`source: template`).")
    @PostMapping("/api/support/ask")
    SupportService.Answer ask(@Parameter(hidden = true) @RequestAttribute("user") AuthUser user,
                              @Valid @RequestBody Ask body) {
        return support.ask(user, body.question(), body.orderId());
    }
}
