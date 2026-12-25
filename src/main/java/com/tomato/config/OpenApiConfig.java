package com.tomato.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.swagger.v3.core.jackson.ModelResolver;
import io.swagger.v3.oas.models.Components;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.media.Content;
import io.swagger.v3.oas.models.media.MediaType;
import io.swagger.v3.oas.models.media.ObjectSchema;
import io.swagger.v3.oas.models.media.Schema;
import io.swagger.v3.oas.models.responses.ApiResponse;
import io.swagger.v3.oas.models.security.SecurityRequirement;
import io.swagger.v3.oas.models.security.SecurityScheme;
import io.swagger.v3.oas.models.tags.Tag;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springdoc.core.customizers.OpenApiCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class OpenApiConfig {
    /** The order of the groups on the page: the order somebody trying the API needs them in. */
    private static final List<String> GROUPS = List.of(
            "Accounts", "Orders", "Payments", "Riders", "Support", "Operations (admin)", "Test hooks", "Health");
    private static final Set<String> RATE_LIMITED = Set.of("/api/auth/register", "/api/auth/login", "/api/orders",
            "/api/support/ask", "/api/eval/actors");

    /** Makes the documented field names match the wire format (snake_case). */
    @Bean
    ModelResolver modelResolver(ObjectMapper mapper) {
        return new ModelResolver(mapper);
    }

    /** Every endpoint fails in the same format, so the errors are described once, here. */
    @Bean
    OpenApiCustomizer errors() {
        return api -> {
            api.setTags(GROUPS.stream().map(name -> new Tag().name(name)).toList());
            api.getComponents().addSchemas("Error", new ObjectSchema().example(Map.of("error",
                    Map.of("code", "INVALID_TRANSITION", "message", "Cannot move from PLACED to READY"))));
            api.getPaths().forEach((path, item) -> item.readOperations().forEach(operation -> {
                if (!path.startsWith("/api/")) return;
                boolean open = path.startsWith("/api/auth/") || path.startsWith("/api/eval/") || path.endsWith("/webhook");
                if (open) operation.setSecurity(List.of());
                var responses = operation.getResponses();
                responses.addApiResponse("400", error("The request is not valid"));
                responses.addApiResponse("401", error("Token, password or signature missing or wrong"));
                boolean post = operation == item.getPost();
                if (post && RATE_LIMITED.contains(path)) responses.addApiResponse("429", error("Too many requests this minute"));
                if (open) return;
                responses.addApiResponse("403", error("Not allowed for this role"));
                if (path.contains("{")) responses.addApiResponse("404", error("Does not exist, or belongs to somebody else"));
                if (post && path.equals("/api/orders")) {
                    responses.addApiResponse("201", new ApiResponse().description("A new order")
                            .content(responses.get("200").getContent()));
                    responses.get("200").description("The order this Idempotency-Key already created");
                    responses.addApiResponse("422", error("This Idempotency-Key was used with a different body"));
                }
                if (post && path.contains("{") && !path.endsWith("/location")) {
                    responses.addApiResponse("409", error("Not possible in the current state"));
                }
            }));
        };
    }

    private static ApiResponse error(String meaning) {
        return new ApiResponse().description(meaning).content(new Content().addMediaType("application/json",
                new MediaType().schema(new Schema<>().$ref("#/components/schemas/Error"))));
    }

    @Bean
    OpenAPI openApi() {
        return new OpenAPI()
                .info(new Info().title("Tomato Live").version("1.0")
                        .description("""
                                Order dispatch and live tracking for food delivery.

                                Get a token from `/api/auth/login`, press Authorize, and paste it. One order goes:
                                place it, pay it (webhook), ACCEPTED and READY by the restaurant, an offer appears for
                                the nearest rider, the rider accepts, PICKED_UP, DELIVERED.
                                Errors always look like `{"error":{"code":"...","message":"..."}}`."""))
                .components(new Components().addSecuritySchemes("bearer",
                        new SecurityScheme().type(SecurityScheme.Type.HTTP).scheme("bearer").bearerFormat("JWT")))
                .addSecurityItem(new SecurityRequirement().addList("bearer"));
    }
}
