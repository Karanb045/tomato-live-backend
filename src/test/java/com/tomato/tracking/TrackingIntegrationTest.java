package com.tomato.tracking;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import com.tomato.Phase1IntegrationTestBase;
import com.tomato.auth.JwtService;
import com.tomato.riders.RiderLocationService;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@SpringBootTest(properties = {
    "jwt.secret=tracking-integration-test-secret-key-at-least-32-bytes",
    "admin.username=tracking-admin",
    "admin.password=tracking-admin-password",
    "payment.webhook.secret=tracking-integration-test-webhook-secret",
    "eval.hooks-enabled=false",
    "tracking.speed-kmh=20",
    "tracking.preparation-seconds=900"
})
@AutoConfigureMockMvc
class TrackingIntegrationTest extends Phase1IntegrationTestBase {
    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private JwtService jwt;
    @Autowired private TrackingService tracking;
    @Autowired private RiderLocationService locations;
    @Autowired private StringRedisTemplate redis;

    private UUID customerId;
    private UUID otherCustomerId;
    private UUID restaurantId;
    private UUID riderId;
    private UUID adminId;

    @BeforeEach
    void seed() {
        customerId = seedUser("CUSTOMER", null);
        otherCustomerId = seedUser("CUSTOMER", null);
        restaurantId = seedUser("RESTAURANT", null);
        jdbc.update("INSERT INTO restaurant(id, lat, lng) VALUES (?, 19.0760, 72.8777)",
            restaurantId.toString());
        riderId = seedUser("RIDER", null);
        jdbc.update("INSERT INTO rider(id, lat, lng, capacity, current_load, reserved_load) " +
                "VALUES (?, 19.0760, 72.8777, 2, 0, 0)",
            riderId.toString());
        adminId = UUID.fromString(jdbc.queryForObject(
            "SELECT id FROM app_user WHERE username = 'tracking-admin'", String.class));
        redis.delete("riders:geo");
        redis.delete("riders:last_seen");
    }

    @Test
    void snapshotAndEtaChangeWithRiderMovementAndStaleFallback() {
        UUID orderId = insertReadyOrder(riderId);

        locations.recordLocation(riderId, 19.0760, 72.8777);
        Map<String, Object> snapshot = tracking.snapshot(orderId);
        Map<?, ?> initialEta = (Map<?, ?>) snapshot.get("eta");
        assertEquals("READY", snapshot.get("status"));
        assertNotEquals(null, initialEta.get("eta_seconds"));

        locations.recordLocation(riderId, 19.5000, 73.5000);
        Map<String, Object> movedSnapshot = tracking.snapshot(orderId);
        Map<?, ?> movedEta = (Map<?, ?>) movedSnapshot.get("eta");
        assertNotEquals(initialEta.get("eta_seconds"), movedEta.get("eta_seconds"));

        redis.opsForZSet().remove("riders:last_seen", riderId.toString());
        Map<String, Object> staleSnapshot = tracking.snapshot(orderId);
        Map<?, ?> staleEta = (Map<?, ?>) staleSnapshot.get("eta");
        assertNull(staleEta.get("eta_seconds"));
        assertEquals("RIDER_LOCATION_STALE", staleEta.get("reason"));
    }

    @Test
    void unauthorizedCustomerIsRefusedAndQueryTokenCanAuthenticate() throws Exception {
        UUID orderId = insertReadyOrder(riderId);
        String customerToken = jwt.createToken(customerId, "CUSTOMER");
        String otherToken = jwt.createToken(otherCustomerId, "CUSTOMER");

        assertEquals(403, mockMvc.perform(get("/api/orders/{id}/track", orderId)
                .param("token", otherToken)).andReturn().getResponse().getStatus());

        assertEquals(200, mockMvc.perform(get("/api/orders/{id}/track", orderId)
                .header("Authorization", "Bearer " + customerToken)).andReturn().getResponse().getStatus());

        assertEquals(200, mockMvc.perform(get("/api/orders/{id}/track", orderId)
                .param("token", jwt.createToken(adminId, "ADMIN"))).andReturn().getResponse().getStatus());
    }

    @Test
    void subscriberIsRemovedWhenClientDisconnects() {
        UUID orderId = insertReadyOrder(riderId);
        SseEmitter emitter = tracking.subscribe(orderId);
        assertEquals(1, tracking.subscriberCount(orderId));
        emitter.complete();
        assertEquals(0, tracking.subscriberCount(orderId));
    }

    private UUID insertReadyOrder(UUID assignedRider) {
        UUID orderId = UUID.randomUUID();
        jdbc.update(
            "INSERT INTO orders(id, customer_id, restaurant_id, rider_id, status, payment_status, total, delivery_lat, delivery_lng) " +
                "VALUES (?, ?, ?, ?, 'READY', 'PAID', 100, 19.1200, 72.9000)",
            orderId.toString(), customerId.toString(), restaurantId.toString(),
            assignedRider.toString());
        jdbc.update(
            "INSERT INTO order_events(id, order_id, type, data) " +
                "VALUES (?, ?, 'STATUS_CHANGED', JSON_OBJECT('from', 'ACCEPTED', 'to', 'READY'))",
            UUID.randomUUID().toString(), orderId.toString());
        return orderId;
    }

    private UUID seedUser(String role, UUID ignored) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO app_user(id, username, password_hash, role, active) " +
                "VALUES (?, ?, NULL, ?, TRUE)",
            id.toString(), role.toLowerCase() + "-" + id, role);
        if ("CUSTOMER".equals(role)) {
            jdbc.update("INSERT INTO customer(id) VALUES (?)", id.toString());
        }
        return id;
    }
}
