package com.tomato.payment;

import com.tomato.common.ApiException;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@RestController
@Tag(name = "Payments")
public class PaymentController {
    private final String secret;
    private final ObjectMapper json;
    private final PaymentService payments;

    public PaymentController(@Value("${app.webhook-secret}") String secret, ObjectMapper json,
                             PaymentService payments) {
        this.secret = secret;
        this.json = json;
        this.payments = payments;
    }

    @Operation(summary = "Signed payment event", description = """
            `X-Signature: t=<unix seconds>,v1=<hex HMAC-SHA256(secret, "<t>.<raw body>")>`. A wrong signature, or one
            older than 5 minutes, is 401. An event id that was already processed is accepted and changes nothing.""",
            requestBody = @io.swagger.v3.oas.annotations.parameters.RequestBody(content = @Content(
                    mediaType = "application/json", schema = @Schema(type = "object", example = """
                    {"id": "evt_1", "type": "payment.succeeded",
                     "data": {"order_id": "3fa85f64-5717-4562-b3fc-2c963f66afa6", "amount": 180}}"""))))
    // byte[] and not a parsed object: the signature covers the exact bytes that were sent.
    @PostMapping("/api/payments/webhook")
    public Map<String, Boolean> webhook(@RequestHeader(value = "X-Signature", required = false) String signature,
                                       @RequestBody byte[] rawBody) {
        if (secret.isBlank()) {
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "NOT_CONFIGURED", "Webhook secret is not set");
        }
        SignatureVerifier.verify(secret, signature, rawBody, Instant.now().getEpochSecond());

        String eventId;
        String type;
        JsonNode data;
        try {
            JsonNode body = json.readTree(rawBody);
            eventId = body.path("id").asString("");
            type = body.path("type").asString("");
            data = body.path("data");
        } catch (JacksonException e) {
            throw ApiException.badRequest("BAD_REQUEST", "Body is not valid JSON");
        }
        if (eventId.isBlank()) throw ApiException.badRequest("VALIDATION_FAILED", "id is required");
        if (!type.equals("payment.succeeded")) return Map.of("received", true, "ignored", true);

        UUID orderId;
        BigDecimal amount;
        try {
            orderId = UUID.fromString(data.path("order_id").asString(""));
            amount = new BigDecimal(data.path("amount").asString(""));
        } catch (IllegalArgumentException e) {
            throw ApiException.badRequest("VALIDATION_FAILED", "data.order_id and data.amount are required");
        }

        boolean first = payments.confirm(eventId, orderId, amount);
        return Map.of("received", true, "duplicate", !first);
    }
}
