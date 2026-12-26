package com.tomato.tracking;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.tomato.common.ApiException;
import com.tomato.order.OrderRepository;
import com.tomato.rider.LocationStore;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpStatus;

@SpringBootTest(properties = {"app.dispatch.enabled=false", "app.refunds.enabled=false"})
class TrackingHubTest {
    @Autowired OrderRepository orders;
    @Autowired LocationStore locations;
    @Autowired EtaService etas;

    /** Without a limit the server runs out of memory, and ordering stops with it. */
    @Test
    void oneViewerTooManyIsRefused() {
        TrackingHub hub = new TrackingHub(orders, locations, etas, 2);
        hub.subscribe(UUID.randomUUID());
        hub.subscribe(UUID.randomUUID());
        ApiException e = assertThrows(ApiException.class, () -> hub.subscribe(UUID.randomUUID()));
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, e.status);
    }

    /** The catch-up query reads the watched orders while customers come and go. */
    @Test
    void customersMayJoinWhileTheQueryIsBuilt() throws InterruptedException {
        Set<UUID> watched = ConcurrentHashMap.newKeySet();
        for (int i = 0; i < 500; i++) watched.add(UUID.randomUUID());
        AtomicBoolean done = new AtomicBoolean();
        Thread customers = Thread.startVirtualThread(() -> {
            while (!done.get()) {
                UUID order = UUID.randomUUID();
                watched.add(order);
                watched.remove(order);
            }
        });
        try {
            for (int i = 0; i < 200; i++) assertDoesNotThrow(() -> orders.all(watched));
        } finally {
            done.set(true);
            customers.join();
        }
    }
}
