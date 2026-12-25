package com.tomato;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.tomato.common.ApiException;
import com.tomato.order.OrderStatus;
import com.tomato.payment.SignatureVerifier;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;

class RulesTest {
    private static final String SECRET = "test-secret";
    private static final byte[] BODY = "{\"id\":\"evt_1\"}".getBytes(StandardCharsets.UTF_8);

    @Test
    void stateMachineAllowsOnlyForwardSteps() {
        assertTrue(OrderStatus.PLACED.canMoveTo(OrderStatus.ACCEPTED));
        assertTrue(OrderStatus.READY.canMoveTo(OrderStatus.PICKED_UP));
        assertFalse(OrderStatus.PLACED.canMoveTo(OrderStatus.READY));
        assertFalse(OrderStatus.PICKED_UP.canMoveTo(OrderStatus.CANCELLED));
        assertFalse(OrderStatus.DELIVERED.canMoveTo(OrderStatus.CANCELLED));
    }

    @Test
    void signatureAcceptsGenuineAndRejectsForgedOrOld() throws Exception {
        long now = 1_800_000_000L;
        String good = "t=" + now + ",v1=" + sign(now, BODY);
        assertDoesNotThrow(() -> SignatureVerifier.verify(SECRET, good, BODY, now));
        assertThrows(ApiException.class, () -> SignatureVerifier.verify("other", good, BODY, now));
        assertThrows(ApiException.class, () -> SignatureVerifier.verify(SECRET, good, "{}".getBytes(), now));
        assertThrows(ApiException.class, () -> SignatureVerifier.verify(SECRET, good, BODY, now + 600));
        assertThrows(ApiException.class, () -> SignatureVerifier.verify(SECRET, null, BODY, now));
    }

    private static String sign(long t, byte[] body) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        mac.update((t + ".").getBytes(StandardCharsets.UTF_8));
        return HexFormat.of().formatHex(mac.doFinal(body));
    }
}
