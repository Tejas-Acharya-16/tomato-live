package com.tomato.payment;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.common.ApiException;
import com.tomato.order.Order;
import com.tomato.order.OrderChanged;
import com.tomato.order.OrderRepository;
import com.tomato.order.OrderStatus;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.io.IOException;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Tag(name = "Payments")
public class PaymentController {
    private final String secret;
    private final ObjectMapper json;
    private final JdbcClient db;
    private final OrderRepository orders;
    private final TransactionTemplate tx;
    private final ApplicationEventPublisher events;
    private final RefundService refunds;

    public PaymentController(@Value("${app.webhook-secret}") String secret, ObjectMapper json, JdbcClient db,
                             OrderRepository orders, TransactionTemplate tx, ApplicationEventPublisher events,
                             RefundService refunds) {
        this.secret = secret;
        this.json = json;
        this.db = db;
        this.orders = orders;
        this.tx = tx;
        this.events = events;
        this.refunds = refunds;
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
    public Map<String, Object> webhook(@RequestHeader(value = "X-Signature", required = false) String signature,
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
            eventId = body.path("id").asText("");
            type = body.path("type").asText("");
            data = body.path("data");
        } catch (IOException e) {
            throw ApiException.badRequest("BAD_REQUEST", "Body is not valid JSON");
        }
        if (eventId.isBlank()) throw ApiException.badRequest("VALIDATION_FAILED", "id is required");
        if (!type.equals("payment.succeeded")) return Map.of("received", true, "ignored", true);

        UUID orderId;
        BigDecimal amount;
        try {
            orderId = UUID.fromString(data.path("order_id").asText());
            amount = new BigDecimal(data.path("amount").asText());
        } catch (IllegalArgumentException e) {
            throw ApiException.badRequest("VALIDATION_FAILED", "data.order_id and data.amount are required");
        }

        boolean duplicate = Boolean.TRUE.equals(tx.execute(status -> apply(eventId, orderId, amount)));
        return Map.of("received", true, "duplicate", duplicate);
    }

    /** Recording the event and marking the order paid commit together or not at all. */
    private boolean apply(String eventId, UUID orderId, BigDecimal amount) {
        int fresh = db.sql("INSERT INTO payment_events(id, order_id) VALUES (?,?) ON CONFLICT DO NOTHING")
                .params(eventId, orderId).update();
        if (fresh == 0) return true;

        Order order = orders.lock(orderId); // throwing here also rolls back the event row
        if (order.total().compareTo(amount) != 0) {
            throw ApiException.badRequest("AMOUNT_MISMATCH", "Amount does not equal the order total");
        }
        if (!order.paid()) {
            db.sql("UPDATE orders SET paid = TRUE, updated_at = now() WHERE id = ?").param(orderId).update();
            orders.addEvent(orderId, order.status().name(), "payment received");
            if (order.status() == OrderStatus.CANCELLED) refunds.owe(order); // cancelled while the customer was paying
            events.publishEvent(new OrderChanged(orderId, order.riderId()));
        }
        return false;
    }
}
