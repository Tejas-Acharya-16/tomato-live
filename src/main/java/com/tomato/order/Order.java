package com.tomato.order;

import com.tomato.common.Point;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

public record Order(UUID id, UUID customerId, UUID restaurantId, UUID riderId, OrderStatus status, boolean paid,
                    BigDecimal total, String itemsJson, Point drop, Point pickup, String requestHash,
                    Instant createdAt, Instant changedAt) {}
