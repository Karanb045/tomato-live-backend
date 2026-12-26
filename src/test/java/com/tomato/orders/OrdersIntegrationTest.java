package com.tomato.orders;
import com.tomato.orders.domain.OrderStatus;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.jayway.jsonpath.JsonPath;
import com.tomato.Phase1IntegrationTestBase;
import com.tomato.auth.service.JwtService;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

@SpringBootTest(properties = {
    "jwt.secret=phase2-integration-test-secret-key-at-least-32-bytes",
    "admin.username=phase2-admin",
    "admin.password=phase2-admin-password",
    "payment.webhook.secret=phase2-integration-test-webhook-secret",
    "eval.hooks-enabled=false"
})
@AutoConfigureMockMvc
class OrdersIntegrationTest extends Phase1IntegrationTestBase {
    private static final Set<OrderStatus> STATUSES = EnumSet.allOf(OrderStatus.class);

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private JwtService jwtService;

    private Actor customer;
    private Actor otherCustomer;
    private Actor restaurant;
    private Actor otherRestaurant;
    private Actor rider;
    private Actor otherRider;
    private Actor admin;

    @BeforeEach
    void seedActors() {
        customer = seedActor("CUSTOMER");
        otherCustomer = seedActor("CUSTOMER");
        restaurant = seedActor("RESTAURANT");
        otherRestaurant = seedActor("RESTAURANT");
        rider = seedActor("RIDER");
        otherRider = seedActor("RIDER");
        String adminId = jdbc.queryForObject(
            "SELECT id FROM app_user WHERE username = 'phase2-admin'", String.class);
        admin = actor(UUID.fromString(adminId), "ADMIN");
    }

    @Test
    void migrationsRunAndCreateOrdersAndIdempotencyIndexes() {
        Integer migrationCount = jdbc.queryForObject(
            "SELECT COUNT(*) FROM flyway_schema_history " +
                "WHERE version IN ('1', '2', '3', '4', '5') AND success = TRUE",
            Integer.class);
        Integer customerIndexCount = jdbc.queryForObject(
            "SELECT COUNT(DISTINCT index_name) FROM information_schema.statistics " +
                "WHERE table_schema = DATABASE() AND table_name = 'orders' " +
                "AND index_name = 'idx_orders_customer_created'",
            Integer.class);
        Integer idempotencyCollationCount = jdbc.queryForObject(
            "SELECT COUNT(*) FROM information_schema.columns " +
                "WHERE table_schema = DATABASE() AND table_name = 'order_idempotency' " +
                "AND column_name = 'idempotency_key' AND collation_name = 'utf8mb4_bin'",
            Integer.class);

        assertEquals(5, migrationCount);
        assertEquals(1, customerIndexCount);
        assertEquals(1, idempotencyCollationCount);
    }

    @Test
    void createsPlacedPendingOrderAndAllowsOnlyAuthorizedOwnersToViewIt() throws Exception {
        MvcResult created = createRequest(customer, UUID.randomUUID().toString(), orderBody(restaurant.id(), 150));
        assertEquals(201, created.getResponse().getStatus());
        assertEquals("PLACED", json(created, "$.status"));
        assertEquals(375, (int) JsonPath.read(created.getResponse().getContentAsString(), "$.total"));
        String orderId = json(created, "$.id");

        assertEquals("PENDING", jdbc.queryForObject(
            "SELECT payment_status FROM orders WHERE id = ?", String.class, orderId));
        assertEquals(1, jdbc.queryForObject(
            "SELECT COUNT(*) FROM order_events WHERE order_id = ? AND type = 'ORDER_CREATED'",
            Integer.class, orderId));

        for (Actor owner : List.of(customer, restaurant, admin)) {
            assertEquals(200, getOrder(orderId, owner).getResponse().getStatus());
        }
        assertEquals(403, getOrder(orderId, otherCustomer).getResponse().getStatus());
        assertEquals(403, getOrder(orderId, otherRestaurant).getResponse().getStatus());
        assertEquals(403, getOrder(orderId, rider).getResponse().getStatus());
        UUID assignedOrderId = insertOrder(OrderStatus.PLACED, "PENDING", rider.id());
        assertEquals(200, getOrder(assignedOrderId.toString(), rider).getResponse().getStatus());
        assertEquals(403, getOrder(assignedOrderId.toString(), otherRider).getResponse().getStatus());
    }

    @Test
    void acceptsAlternativeFieldNamesIgnoresUnknownFieldsAndDefaultsMissingDeliveryLocation()
        throws Exception {
        String body = "{\"restaurantId\":\"" + restaurant.id() + "\"," +
            "\"items\":[{\"name\":\"Rice\",\"quantity\":2,\"unit_price\":100,\"ignored\":true}," +
            "{\"name\":\"Tea\",\"price\":50,\"ignored_item_field\":\"ignored\"}]," +
            "\"ignored_top_level\":\"ignored\"}";
        MvcResult created = createRequest(customer, UUID.randomUUID().toString(), body);

        assertEquals(201, created.getResponse().getStatus(), created.getResponse().getContentAsString());
        assertEquals(250, (int) JsonPath.read(created.getResponse().getContentAsString(), "$.total"));
        String orderId = json(created, "$.id");
        assertEquals(12.97, jdbc.queryForObject(
            "SELECT delivery_lat FROM orders WHERE id = ?", Double.class, orderId), 0.0001);
        assertEquals(77.59, jdbc.queryForObject(
            "SELECT delivery_lng FROM orders WHERE id = ?", Double.class, orderId), 0.0001);

        jdbc.update("UPDATE orders SET payment_status = 'PAID' WHERE id = ?", orderId);
        MvcResult accepted = mockMvc.perform(post("/api/orders/{orderId}/status", orderId)
                .header("Authorization", "Bearer " + restaurant.token())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"new_status\":\"ACCEPTED\",\"ignored_status_field\":true}"))
            .andReturn();
        assertEquals(200, accepted.getResponse().getStatus(), accepted.getResponse().getContentAsString());
    }

    @Test
    void missingIdempotencyKeyAndWrongCreateRoleReturnStandardErrors() throws Exception {
        MvcResult missingKey = createRequest(customer, null, orderBody(restaurant.id(), 150));
        assertError(missingKey, 400, "BAD_REQUEST");

        MvcResult wrongRole = createRequest(restaurant, UUID.randomUUID().toString(),
            orderBody(restaurant.id(), 150));
        assertError(wrongRole, 403, "FORBIDDEN");
    }

    @Test
    void sameKeyAndSameBodyReturnsOriginalResponseEvenAfterOrderChanges() throws Exception {
        String key = UUID.randomUUID().toString();
        String body = orderBody(restaurant.id(), 150);
        MvcResult first = createRequest(customer, key, body);
        String orderId = json(first, "$.id");
        jdbc.update("UPDATE orders SET status = 'ACCEPTED' WHERE id = ?", orderId);

        MvcResult replay = createRequest(customer, key, body);

        assertEquals(201, first.getResponse().getStatus());
        assertEquals(201, replay.getResponse().getStatus());
        assertEquals(first.getResponse().getContentAsString(), replay.getResponse().getContentAsString());
        assertEquals(1, orderCount(customer.id()));
    }

    @Test
    void sameKeyWithDifferentBodyReturnsConflictAndDoesNotCreateAnotherOrder() throws Exception {
        String key = UUID.randomUUID().toString();
        MvcResult first = createRequest(customer, key, orderBody(restaurant.id(), 150));
        MvcResult replay = createRequest(customer, key, orderBody(restaurant.id(), 151));

        assertEquals(201, first.getResponse().getStatus());
        assertError(replay, 409, "IDEMPOTENCY_CONFLICT");
        assertEquals(1, orderCount(customer.id()));
    }

    @Test
    void oneHundredParallelCreatesWithSameKeyMakeOneOrderAndNoServerErrors() throws Exception {
        String key = UUID.randomUUID().toString();
        String body = orderBody(restaurant.id(), 150);
        int requestCount = 100;
        ExecutorService executor = Executors.newFixedThreadPool(requestCount);
        CountDownLatch ready = new CountDownLatch(requestCount);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<MvcResult>> futures = new ArrayList<>();
        try {
            for (int i = 0; i < requestCount; i++) {
                futures.add(executor.submit(() -> {
                    ready.countDown();
                    if (!start.await(30, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("Timed out waiting to start concurrent requests");
                    }
                    return createRequest(customer, key, body);
                }));
            }
            assertTrue(ready.await(30, TimeUnit.SECONDS));
            start.countDown();

            Set<String> returnedOrderIds = new HashSet<>();
            int serverErrors = 0;
            for (Future<MvcResult> future : futures) {
                MvcResult result = future.get(60, TimeUnit.SECONDS);
                if (result.getResponse().getStatus() >= 500) {
                    serverErrors++;
                }
                assertEquals(201, result.getResponse().getStatus(),
                    "Concurrent request failed: " + result.getResponse().getContentAsString());
                returnedOrderIds.add(json(result, "$.id"));
            }

            assertEquals(0, serverErrors);
            assertEquals(1, returnedOrderIds.size());
            assertEquals(1, orderCount(customer.id()));
            assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM order_idempotency WHERE customer_id = ? AND idempotency_key = ?",
                Integer.class, customer.id().toString(), key));
        } finally {
            start.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void rejectsEveryIllegalTransition() throws Exception {
        for (OrderStatus from : STATUSES) {
            for (OrderStatus to : STATUSES) {
                if (isLegalEdge(from, to)) {
                    continue;
                }
                UUID orderId = insertOrder(from, "PAID", null);
                MvcResult result = transition(orderId, admin, to);
                assertError(result, 409, "ILLEGAL_TRANSITION");
                assertEquals(from.name(), jdbc.queryForObject(
                    "SELECT status FROM orders WHERE id = ?", String.class, orderId.toString()));
            }
        }
    }

    @Test
    void enforcesRestaurantRiderOwnershipAndRequiresPaymentBeforeAcceptance() throws Exception {
        UUID orderId = insertOrder(OrderStatus.PLACED, "PENDING", rider.id());

        assertError(transition(orderId, customer, OrderStatus.ACCEPTED), 403, "FORBIDDEN");
        assertError(transition(orderId, admin, OrderStatus.ACCEPTED), 403, "FORBIDDEN");
        assertError(transition(orderId, otherRestaurant, OrderStatus.ACCEPTED), 403, "FORBIDDEN");
        assertError(transition(orderId, restaurant, OrderStatus.ACCEPTED), 409, "PAYMENT_REQUIRED");

        jdbc.update("UPDATE orders SET payment_status = 'PAID' WHERE id = ?", orderId.toString());
        assertEquals(200, transition(orderId, restaurant, OrderStatus.ACCEPTED).getResponse().getStatus());
        assertEquals(200, transition(orderId, restaurant, OrderStatus.READY).getResponse().getStatus());
        assertError(transition(orderId, otherRider, OrderStatus.PICKED_UP), 403, "FORBIDDEN");
        assertError(transition(orderId, customer, OrderStatus.PICKED_UP), 403, "FORBIDDEN");
        assertEquals(200, transition(orderId, rider, OrderStatus.PICKED_UP).getResponse().getStatus());
        assertEquals(200, transition(orderId, rider, OrderStatus.DELIVERED).getResponse().getStatus());
        assertEquals(4, jdbc.queryForObject(
            "SELECT COUNT(*) FROM order_events WHERE order_id = ? AND type = 'STATUS_CHANGED'",
            Integer.class, orderId.toString()));
    }

    @Test
    void enforcesCustomerRestaurantAndAdminCancellationRules() throws Exception {
        UUID customerPlaced = insertOrder(OrderStatus.PLACED, "PENDING", null);
        assertEquals(200, transition(customerPlaced, customer, OrderStatus.CANCELLED)
            .getResponse().getStatus());

        UUID restaurantPlaced = insertOrder(OrderStatus.PLACED, "PENDING", null);
        assertEquals(200, transition(restaurantPlaced, restaurant, OrderStatus.CANCELLED)
            .getResponse().getStatus());

        UUID restaurantAccepted = insertOrder(OrderStatus.ACCEPTED, "PAID", null);
        assertError(transition(restaurantAccepted, customer, OrderStatus.CANCELLED), 403, "FORBIDDEN");
        assertEquals(200, transition(restaurantAccepted, restaurant, OrderStatus.CANCELLED)
            .getResponse().getStatus());

        for (OrderStatus source : List.of(OrderStatus.PLACED, OrderStatus.ACCEPTED, OrderStatus.READY)) {
            UUID adminOrder = insertOrder(source, "PAID", null);
            assertEquals(200, transition(adminOrder, admin, OrderStatus.CANCELLED).getResponse().getStatus());
        }

        UUID readyOrder = insertOrder(OrderStatus.READY, "PAID", null);
        assertError(transition(readyOrder, restaurant, OrderStatus.CANCELLED), 403, "FORBIDDEN");
        UUID pickedUpOrder = insertOrder(OrderStatus.PICKED_UP, "PAID", rider.id());
        assertError(transition(pickedUpOrder, admin, OrderStatus.CANCELLED), 409, "ILLEGAL_TRANSITION");
    }

    private Actor seedActor(String role) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO app_user(id, username, role) VALUES (?, ?, ?)",
            id.toString(), "phase2_" + role.toLowerCase() + "_" + id, role);
        if ("CUSTOMER".equals(role)) {
            jdbc.update("INSERT INTO customer(id) VALUES (?)", id.toString());
        } else if ("RESTAURANT".equals(role)) {
            jdbc.update("INSERT INTO restaurant(id, lat, lng) VALUES (?, 12.97, 77.59)", id.toString());
        } else if ("RIDER".equals(role)) {
            jdbc.update("INSERT INTO rider(id, capacity, current_load, reserved_load) VALUES (?, 2, 0, 0)",
                id.toString());
        }
        return actor(id, role);
    }

    private Actor actor(UUID id, String role) {
        return new Actor(id, jwtService.createToken(id, role));
    }

    private MvcResult createRequest(Actor actor, String key, String body) throws Exception {
        var request = post("/api/orders")
            .header("Authorization", "Bearer " + actor.token())
            .contentType(MediaType.APPLICATION_JSON)
            .content(body);
        if (key != null) {
            request.header("Idempotency-Key", key);
        }
        return mockMvc.perform(request).andReturn();
    }

    private MvcResult getOrder(String orderId, Actor actor) throws Exception {
        return mockMvc.perform(get("/api/orders/{orderId}", orderId)
                .header("Authorization", "Bearer " + actor.token()))
            .andReturn();
    }

    private MvcResult transition(UUID orderId, Actor actor, OrderStatus target) throws Exception {
        return mockMvc.perform(post("/api/orders/{orderId}/status", orderId)
                .header("Authorization", "Bearer " + actor.token())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"status\":\"" + target.name() + "\"}"))
            .andReturn();
    }

    private UUID insertOrder(OrderStatus status, String paymentStatus, UUID riderId) {
        UUID orderId = UUID.randomUUID();
        jdbc.update(
            "INSERT INTO orders(id, customer_id, restaurant_id, rider_id, status, payment_status, total, " +
                "delivery_lat, delivery_lng) VALUES (?, ?, ?, ?, ?, ?, 375, 12.97, 77.59)",
            orderId.toString(), customer.id().toString(), restaurant.id().toString(),
            riderId == null ? null : riderId.toString(), status.name(), paymentStatus);
        return orderId;
    }

    private int orderCount(UUID customerId) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM orders WHERE customer_id = ?",
            Integer.class, customerId.toString());
    }

    private String orderBody(UUID restaurantId, int price) {
        return "{\"restaurant_id\":\"" + restaurantId + "\",\"items\":[" +
            "{\"name\":\"Rice\",\"qty\":2,\"price\":" + price + "}," +
            "{\"name\":\"Tea\",\"qty\":1,\"price\":75}]," +
            "\"delivery_location\":{\"lat\":12.97,\"lng\":77.59}}";
    }

    private String json(MvcResult result, String path) throws Exception {
        return JsonPath.read(result.getResponse().getContentAsString(), path);
    }

    private void assertError(MvcResult result, int status, String code) throws Exception {
        assertEquals(status, result.getResponse().getStatus(), result.getResponse().getContentAsString());
        assertEquals(code, json(result, "$.error.code"));
        assertTrue(JsonPath.read(result.getResponse().getContentAsString(), "$.error.request_id") != null);
    }

    private boolean isLegalEdge(OrderStatus from, OrderStatus to) {
        return switch (from) {
            case PLACED -> to == OrderStatus.ACCEPTED || to == OrderStatus.CANCELLED;
            case ACCEPTED -> to == OrderStatus.READY || to == OrderStatus.CANCELLED;
            case READY -> to == OrderStatus.PICKED_UP || to == OrderStatus.CANCELLED;
            case PICKED_UP -> to == OrderStatus.DELIVERED;
            case DELIVERED, CANCELLED -> false;
        };
    }

    private record Actor(UUID id, String token) {}
}
