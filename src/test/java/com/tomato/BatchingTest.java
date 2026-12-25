package com.tomato;

import static com.tomato.TestData.north;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.tomato.common.Point;
import com.tomato.dispatch.OfferService;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;

/** Two orders from one restaurant, and a second rider who is always closer than the first. */
@SpringBootTest(properties = {"app.dispatch.enabled=false", "app.refunds.enabled=false"})
class BatchingTest {
    @Autowired TestData data;
    @Autowired OfferService offers;
    @Autowired JdbcClient db;

    private final Point kitchen = new Point(-50.0 + Math.random(), 60.0 + Math.random());
    private final Point firstDrop = north(kitchen, 2000);

    @BeforeEach
    void emptyTheQueue() {
        data.emptyTheQueue();
    }

    @Test
    void aNearbyDropGoesToTheRiderAlreadyCollectingThere() {
        assertEquals("busy rider", whoGetsTheSecondOrder(north(firstDrop, 500)));
    }

    @Test
    void aFarDropGoesToTheNearestRider() {
        assertEquals("closer rider", whoGetsTheSecondOrder(north(kitchen, -4000)));
    }

    private String whoGetsTheSecondOrder(Point secondDrop) {
        UUID restaurant = data.restaurant(kitchen);
        UUID busy = data.rider(north(kitchen, 800), 2);
        data.readyOrder(restaurant, firstDrop);
        data.runQueue();
        offers.accept(busy, offers.pendingFor(busy).get(0).offerId());

        UUID closer = data.rider(north(kitchen, 100), 2);
        UUID second = data.readyOrder(restaurant, secondDrop);
        data.runQueue();
        UUID asked = db.sql("SELECT rider_id FROM offers WHERE order_id = ?").param(second).query(UUID.class).single();
        return asked.equals(busy) ? "busy rider" : asked.equals(closer) ? "closer rider" : "somebody else";
    }
}
