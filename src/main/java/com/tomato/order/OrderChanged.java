package com.tomato.order;

import java.util.UUID;

/**
 * Published inside a transaction; listeners run only after it commits. The rider is null while there is
 * none. It is named because one order of a rider also changes the ETA of the others they carry.
 */
public record OrderChanged(UUID orderId, UUID riderId) {}
