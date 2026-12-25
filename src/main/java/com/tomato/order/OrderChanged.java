package com.tomato.order;

import java.util.UUID;

/** Published inside a transaction; listeners run only after it commits. */
public record OrderChanged(UUID orderId) {}
