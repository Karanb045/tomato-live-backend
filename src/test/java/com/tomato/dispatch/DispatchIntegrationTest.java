package com.tomato.dispatch;
import com.tomato.dispatch.service.DispatchService;
import com.tomato.dispatch.infrastructure.DispatchStreamWorker;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.jayway.jsonpath.JsonPath;
import com.tomato.Phase1IntegrationTestBase;
import com.tomato.auth.security.AuthPrincipal;
import com.tomato.auth.service.JwtService;
import com.tomato.orders.service.OrderService;
import com.tomato.orders.domain.OrderStatus;
import com.tomato.riders.service.RiderLocationService;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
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
import org.springframework.data.redis.connection.stream.Consumer;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.connection.stream.StreamReadOptions;
import org.springframework.data.redis.core.StreamOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.boot.test.mock.mockito.SpyBean;

import static org.mockito.Mockito.doThrow;

@SpringBootTest(properties = {
    "jwt.secret=phase4-integration-test-secret-key-at-least-32-bytes",
    "admin.username=phase4-admin",
    "admin.password=phase4-admin-password",
    "payment.webhook.secret=phase4-integration-test-webhook-secret",
    "eval.hooks-enabled=false",
    "dispatch.jobs.enabled=false"
})
@AutoConfigureMockMvc
class DispatchIntegrationTest extends Phase1IntegrationTestBase {
    private static final double RESTAURANT_LAT = 12.97;
    private static final double RESTAURANT_LNG = 77.59;

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private JwtService jwtService;
    @Autowired private StringRedisTemplate redis;
    @Autowired private RiderLocationService locations;
    @Autowired private DispatchService dispatch;
    @Autowired private DispatchStreamWorker streamWorker;
    @Autowired private OrderService orders;
    @SpyBean private DispatchService dispatchSpy;

    private Actor customer;
    private Actor restaurant;
    private Actor rider;
    private Actor admin;

    @BeforeEach
    void seedActorsAndResetRedis() {
        jdbc.update("UPDATE offer SET status = 'CANCELLED' WHERE status = 'PENDING'");
        jdbc.update("UPDATE orders SET status = 'CANCELLED' WHERE status = 'READY'");
        jdbc.update("UPDATE dispatch_outbox SET published_at = SYSDATE(6) WHERE published_at IS NULL");
        redis.delete(List.of(
            RiderLocationService.GEO_KEY,
            RiderLocationService.LAST_SEEN_KEY,
            DispatchStreamWorker.STREAM_KEY));
        streamWorker.initializeConsumerGroup();
        customer = seedActor("CUSTOMER", 0);
        restaurant = seedActor("RESTAURANT", 0);
        rider = seedActor("RIDER", 2);
        String adminId = jdbc.queryForObject(
            "SELECT id FROM app_user WHERE username = 'phase4-admin'", String.class);
        admin = actor(UUID.fromString(adminId), "ADMIN");
    }

    @Test
    void migrationLocationEndpointsAndRiderOwnershipAreVerified() throws Exception {
        assertEquals(5, jdbc.queryForObject(
            "SELECT COUNT(*) FROM flyway_schema_history " +
                "WHERE version IN ('1', '2', '3', '4', '5') AND success = TRUE",
            Integer.class));

        MvcResult updated = postLocation(rider, rider.id(), RESTAURANT_LAT, RESTAURANT_LNG);
        assertEquals(200, updated.getResponse().getStatus());
        assertEquals("UPDATED", JsonPath.read(updated.getResponse().getContentAsString(), "$.status"));
        assertNotNull(redis.opsForZSet().score(RiderLocationService.LAST_SEEN_KEY, rider.id().toString()));
        assertEquals(1, redis.opsForGeo()
            .position(RiderLocationService.GEO_KEY, rider.id().toString()).size());

        assertError(postLocation(restaurant, rider.id(), RESTAURANT_LAT, RESTAURANT_LNG),
            403, "FORBIDDEN");
        Actor otherRider = seedActor("RIDER", 2);
        assertError(postLocation(otherRider, rider.id(), RESTAURANT_LAT, RESTAURANT_LNG),
            403, "FORBIDDEN");
        assertError(getOffers(otherRider, rider.id()), 403, "FORBIDDEN");
        MvcResult offers = getOffers(rider, rider.id());
        assertEquals(200, offers.getResponse().getStatus());
        assertEquals(0, ((List<?>) JsonPath.read(offers.getResponse().getContentAsString(), "$.offers")).size());
    }

    @Test
    void scheduledConsumptionRecreatesMissingDispatchConsumerGroup() {
        redis.delete(DispatchStreamWorker.STREAM_KEY);

        assertDoesNotThrow(() -> streamWorker.consumeStreamBatch());
        assertTrue(Boolean.TRUE.equals(redis.hasKey(DispatchStreamWorker.STREAM_KEY)));
        assertDoesNotThrow(() -> streamWorker.reclaimPendingMessages(Duration.ZERO));
    }

    @Test
    void readyTransitionWritesOutboxAndStreamWorkerCreatesOffer() {
        locations.recordLocation(rider.id(), RESTAURANT_LAT, RESTAURANT_LNG);
        UUID orderId = insertOrder("ACCEPTED");

        orders.transition(orderId, principal(restaurant), OrderStatus.READY);

        assertEquals(1, jdbc.queryForObject(
            "SELECT COUNT(*) FROM dispatch_outbox WHERE order_id = ?", Integer.class, orderId.toString()));
        assertEquals(0, offerCount(orderId));
        streamWorker.publishOutboxBatch();
        streamWorker.consumeStreamBatch();

        assertEquals(1, offerCount(orderId));
        assertEquals(1, jdbc.queryForObject(
            "SELECT COUNT(*) FROM dispatch_outbox WHERE order_id = ? AND published_at IS NOT NULL",
            Integer.class, orderId.toString()));
        assertEquals(1, jdbc.queryForObject(
            "SELECT COUNT(*) FROM order_events WHERE order_id = ? AND type = 'RIDER_OFFERED'",
            Integer.class, orderId.toString()));
    }

    @Test
    void sweptRetryCanBeDispatchedFromItsOutboxMessage() {
        locations.recordLocation(rider.id(), RESTAURANT_LAT, RESTAURANT_LNG);
        UUID orderId = insertOrder("READY");

        dispatch.sweepReadyOrders();
        assertEquals(1, jdbc.queryForObject(
            "SELECT COUNT(*) FROM dispatch_outbox WHERE order_id = ?", Integer.class, orderId.toString()));
        dispatch.dispatchReadyOrder(orderId);

        assertEquals(1, offerCount(orderId));
        assertNull(jdbc.queryForObject(
            "SELECT dispatch_retry_at FROM orders WHERE id = ?", java.sql.Timestamp.class,
            orderId.toString()));
    }

    @Test
    void sweepingWithNoDueOrdersIsANoOp() {
        UUID orderId = insertOrder("READY");
        jdbc.update(
            "UPDATE orders SET dispatch_retry_at = DATE_ADD(SYSDATE(6), INTERVAL 60 SECOND) " +
                "WHERE id = ?",
            orderId.toString());

        assertDoesNotThrow(() -> dispatch.sweepReadyOrders());
        assertEquals(0, jdbc.queryForObject(
            "SELECT COUNT(*) FROM dispatch_outbox WHERE order_id = ?",
            Integer.class, orderId.toString()));
    }

    @Test
    void workerExceptionRecordsRetryStateAndLeavesMessagePending() {
        UUID orderId = insertOrder("READY");
        StreamOperations<String, String, String> streams =
            redis.<String, String>opsForStream();
        streams.add(DispatchStreamWorker.STREAM_KEY, Map.of("order_id", orderId.toString()));
        doThrow(new IllegalStateException("synthetic dispatch failure"))
            .when(dispatchSpy).dispatchReadyOrder(orderId);

        streamWorker.consumeStreamBatch();

        assertTrue(jdbc.queryForObject(
            "SELECT dispatch_retry_at IS NOT NULL FROM orders WHERE id = ?",
            Boolean.class, orderId.toString()));
        assertEquals(1, streams.pending(
            DispatchStreamWorker.STREAM_KEY, DispatchStreamWorker.CONSUMER_GROUP)
            .getTotalPendingMessages());
    }

    @Test
    void oneHundredParallelAcceptsAssignOneRiderAndReturnNoServerErrors() throws Exception {
        Actor otherRider = seedActor("RIDER", 2);
        locations.recordLocation(rider.id(), RESTAURANT_LAT, RESTAURANT_LNG);
        UUID orderId = insertOrder("READY");
        dispatch.dispatchReadyOrder(orderId);
        UUID offerId = offerId(orderId);
        assertError(acceptOffer(otherRider, otherRider.id(), offerId), 403, "FORBIDDEN");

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
                        throw new IllegalStateException("Timed out waiting to start concurrent accepts");
                    }
                    return acceptOffer(rider, rider.id(), offerId);
                }));
            }
            assertTrue(ready.await(30, TimeUnit.SECONDS));
            start.countDown();

            int accepted = 0;
            int conflicts = 0;
            int serverErrors = 0;
            for (Future<MvcResult> future : futures) {
                MvcResult result = future.get(60, TimeUnit.SECONDS);
                int status = result.getResponse().getStatus();
                if (status == 200) {
                    accepted++;
                } else if (status == 409) {
                    conflicts++;
                } else if (status >= 500) {
                    serverErrors++;
                }
                assertTrue(status == 200 || status == 409,
                    "Unexpected accept response: " + result.getResponse().getContentAsString());
            }

            assertEquals(1, accepted);
            assertEquals(requestCount - 1, conflicts);
            assertEquals(0, serverErrors);
            assertEquals(rider.id().toString(), jdbc.queryForObject(
                "SELECT rider_id FROM orders WHERE id = ?", String.class, orderId.toString()));
            assertEquals(1, riderLoad(rider.id(), "current_load"));
            assertEquals(0, riderLoad(rider.id(), "reserved_load"));
        } finally {
            start.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void threeHundredOrdersDispatchAcrossOneHundredRidersWithoutCapacityOrAssignmentViolations() {
        List<Actor> riders = new ArrayList<>();
        for (int i = 0; i < 100; i++) {
            Actor actor = seedActor("RIDER", 4);
            riders.add(actor);
            locations.recordLocation(actor.id(), RESTAURANT_LAT + i * 0.00001, RESTAURANT_LNG);
        }
        awaitRiderLocations(100);
        List<UUID> orderIds = new ArrayList<>();
        for (int i = 0; i < 300; i++) {
            orderIds.add(insertOrder("READY"));
        }

        long startNanos = System.nanoTime();
        for (int i = 0; i < orderIds.size(); i++) {
            if (i > 0 && i % 50 == 0) {
                for (int riderIndex = 0; riderIndex < riders.size(); riderIndex++) {
                    locations.recordLocation(
                        riders.get(riderIndex).id(),
                        RESTAURANT_LAT + riderIndex * 0.00001,
                        RESTAURANT_LNG);
                }
            }
            UUID orderId = orderIds.get(i);
            dispatch.dispatchReadyOrder(orderId);
            UUID offerId = offerId(orderId);
            dispatch.acceptOffer(UUID.fromString(riderForOffer(offerId)), offerId);
        }
        List<OfferAssignment> acceptedOffers = queryAssignments(orderIds, "ACCEPTED");
        assertEquals(300, acceptedOffers.size());
        long elapsedSeconds = TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - startNanos);

        String placeholders = placeholders(orderIds.size());
        Object[] orderArgs = orderIds.stream().map(UUID::toString).toArray();
        assertEquals(300, jdbc.queryForObject(
            "SELECT COUNT(*) FROM orders WHERE id IN (" + placeholders + ") AND rider_id IS NOT NULL",
            Integer.class, orderArgs));
        assertEquals(300, jdbc.queryForObject(
            "SELECT COUNT(*) FROM offer WHERE order_id IN (" + placeholders + ") AND status = 'ACCEPTED'",
            Integer.class, orderArgs));
        assertTrue(jdbc.queryForObject(
            "SELECT COUNT(DISTINCT rider_id) FROM offer WHERE order_id IN (" + placeholders + ")",
            Integer.class, orderArgs) > 0);
        assertEquals(0, jdbc.queryForObject(
            "SELECT COUNT(*) FROM (SELECT order_id FROM offer WHERE order_id IN (" + placeholders + ") " +
                "GROUP BY order_id HAVING COUNT(DISTINCT rider_id) > 1) duplicate_assignments",
            Integer.class, orderArgs));

        String riderPlaceholders = placeholders(riders.size());
        Object[] riderArgs = riders.stream().map(a -> a.id().toString()).toArray();
        Integer maximumLoad = jdbc.queryForObject(
            "SELECT MAX(current_load + reserved_load) FROM rider WHERE id IN (" + riderPlaceholders + ")",
            Integer.class, riderArgs);
        Integer remainingCapacity = jdbc.queryForObject(
            "SELECT SUM(capacity - current_load - reserved_load) FROM rider " +
                "WHERE id IN (" + riderPlaceholders + ")",
            Integer.class, riderArgs);
        assertTrue(maximumLoad <= 4);
        assertEquals(100, remainingCapacity);
        assertEquals(0, jdbc.queryForObject(
            "SELECT COUNT(*) FROM orders WHERE id IN (" + placeholders + ") " +
                "AND status = 'READY' AND rider_id IS NULL",
            Integer.class, orderArgs));
        assertTrue(elapsedSeconds < 120,
            "300 orders did not dispatch and accept within 120 seconds: " + elapsedSeconds);
    }

    @Test
    void lateAcceptReturnsConflictReleasesReservationAndReassignsInTheSameRound() throws Exception {
        Actor secondRider = seedActor("RIDER", 2);
        locations.recordLocation(rider.id(), RESTAURANT_LAT, RESTAURANT_LNG);
        locations.recordLocation(secondRider.id(), RESTAURANT_LAT + 0.01, RESTAURANT_LNG);
        UUID orderId = insertOrder("READY");
        dispatch.dispatchReadyOrder(orderId);
        UUID firstOffer = offerId(orderId);
        assertEquals(rider.id().toString(), riderForOffer(firstOffer));
        jdbc.update(
            "UPDATE offer SET expires_at = DATE_SUB(SYSDATE(6), INTERVAL 1 SECOND) WHERE id = ?",
            firstOffer.toString());

        assertError(acceptOffer(rider, rider.id(), firstOffer), 409, "OFFER_EXPIRED");

        assertEquals("EXPIRED", offerStatus(firstOffer));
        assertEquals(0, riderLoad(rider.id(), "reserved_load"));
        streamWorker.publishOutboxBatch();
        streamWorker.consumeStreamBatch();

        assertEquals(2, offerCount(orderId));
        assertEquals(secondRider.id().toString(), riderForOffer(offerIdForRider(orderId, secondRider.id())));
    }

    @Test
    void acceptRacingWithExpiryReleasesReservationAndQueuesExactlyOnce() throws Exception {
        locations.recordLocation(rider.id(), RESTAURANT_LAT, RESTAURANT_LNG);
        UUID orderId = insertOrder("READY");
        dispatch.dispatchReadyOrder(orderId);
        UUID offerId = offerId(orderId);
        jdbc.update(
            "UPDATE offer SET expires_at = DATE_SUB(SYSDATE(6), INTERVAL 1 SECOND) WHERE id = ?",
            offerId.toString());

        ExecutorService executor = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            Future<?> expiry = executor.submit(() -> {
                ready.countDown();
                awaitStart(start);
                dispatch.expireDueOffers();
            });
            Future<MvcResult> accept = executor.submit(() -> {
                ready.countDown();
                awaitStart(start);
                return acceptOffer(rider, rider.id(), offerId);
            });

            assertTrue(ready.await(30, TimeUnit.SECONDS));
            start.countDown();
            expiry.get(60, TimeUnit.SECONDS);
            assertError(accept.get(60, TimeUnit.SECONDS), 409, "OFFER_EXPIRED");
        } finally {
            start.countDown();
            executor.shutdownNow();
        }

        assertEquals("EXPIRED", offerStatus(offerId));
        assertEquals(0, riderLoad(rider.id(), "reserved_load"));
        assertEquals(1, jdbc.queryForObject(
            "SELECT COUNT(*) FROM dispatch_outbox WHERE order_id = ?", Integer.class, orderId.toString()));
        assertEquals(0, jdbc.queryForObject(
            "SELECT COUNT(*) FROM orders WHERE id = ? AND rider_id IS NOT NULL",
            Integer.class, orderId.toString()));
    }

    @Test
    void acceptRacingWithCancellationCannotLeakRiderLoad() throws Exception {
        locations.recordLocation(rider.id(), RESTAURANT_LAT, RESTAURANT_LNG);
        UUID orderId = insertOrder("READY");
        dispatch.dispatchReadyOrder(orderId);
        UUID offerId = offerId(orderId);

        ExecutorService executor = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            Future<MvcResult> accept = executor.submit(() -> {
                ready.countDown();
                awaitStart(start);
                return acceptOffer(rider, rider.id(), offerId);
            });
            Future<?> cancel = executor.submit(() -> {
                ready.countDown();
                awaitStart(start);
                orders.transition(orderId, principal(admin), OrderStatus.CANCELLED);
            });

            assertTrue(ready.await(30, TimeUnit.SECONDS));
            start.countDown();
            MvcResult result = accept.get(60, TimeUnit.SECONDS);
            cancel.get(60, TimeUnit.SECONDS);
            assertTrue(result.getResponse().getStatus() == 200 || result.getResponse().getStatus() == 409,
                "Unexpected accept response: " + result.getResponse().getContentAsString());
        } finally {
            start.countDown();
            executor.shutdownNow();
        }

        assertEquals("CANCELLED", orderStatus(orderId));
        assertEquals("CANCELLED", offerStatus(offerId));
        assertEquals(0, riderLoad(rider.id(), "current_load"));
        assertEquals(0, riderLoad(rider.id(), "reserved_load"));
    }

    @Test
    void staleLocationsAreExcludedAndRemovedFromBothRedisIndexes() {
        Actor staleRider = seedActor("RIDER", 2);
        locations.recordLocation(staleRider.id(), RESTAURANT_LAT, RESTAURANT_LNG);
        redis.opsForZSet().add(
            RiderLocationService.LAST_SEEN_KEY,
            staleRider.id().toString(),
            System.currentTimeMillis() - 61_000L);
        locations.recordLocation(rider.id(), RESTAURANT_LAT, RESTAURANT_LNG + 0.001);
        UUID orderId = insertOrder("READY");

        dispatch.dispatchReadyOrder(orderId);

        assertEquals(rider.id().toString(), riderForOffer(offerId(orderId)));
        locations.removeStaleLocations();
        assertTrue(redis.opsForZSet()
            .score(RiderLocationService.LAST_SEEN_KEY, staleRider.id().toString()) == null);
        assertNull(redis.opsForGeo()
            .position(RiderLocationService.GEO_KEY, staleRider.id().toString()).getFirst());
    }

    @Test
    void abandonedStreamMessageIsClaimedProcessedAndAcknowledged() {
        locations.recordLocation(rider.id(), RESTAURANT_LAT, RESTAURANT_LNG);
        UUID orderId = insertOrder("READY");
        StreamOperations<String, String, String> streams = redis.<String, String>opsForStream();
        streams.add(DispatchStreamWorker.STREAM_KEY, Map.of("order_id", orderId.toString()));
        List<MapRecord<String, String, String>> abandoned = streams.read(
            Consumer.from(DispatchStreamWorker.CONSUMER_GROUP, "abandoned-worker"),
            StreamReadOptions.empty().count(1),
            StreamOffset.create(DispatchStreamWorker.STREAM_KEY, ReadOffset.lastConsumed()));
        assertEquals(1, abandoned.size());

        assertEquals(1, streamWorker.reclaimPendingMessages(Duration.ZERO));

        assertEquals(1, offerCount(orderId));
        assertEquals(0, streams.pending(
            DispatchStreamWorker.STREAM_KEY, DispatchStreamWorker.CONSUMER_GROUP)
            .getTotalPendingMessages());
    }

    @Test
    void nearbySearchContinuesPastBusyRidersToFindFreeCapacity() {
        for (int i = 0; i < 20; i++) {
            Actor fullRider = seedActor("RIDER", 1);
            jdbc.update("UPDATE rider SET current_load = 1 WHERE id = ?", fullRider.id().toString());
            locations.recordLocation(fullRider.id(), RESTAURANT_LAT + i * 0.0001, RESTAURANT_LNG);
        }
        Actor fartherFreeRider = seedActor("RIDER", 1);
        locations.recordLocation(
            fartherFreeRider.id(), RESTAURANT_LAT + 0.01, RESTAURANT_LNG + 0.01);
        UUID orderId = insertOrder("READY");

        dispatch.dispatchReadyOrder(orderId);

        assertEquals(fartherFreeRider.id().toString(), riderForOffer(offerId(orderId)));
    }

    @Test
    void dispatchHonorsTheDefaultOneHundredKilometerRadiusBoundaryFromRestaurant() {
        locations.recordLocation(rider.id(), RESTAURANT_LAT + 0.92, RESTAURANT_LNG);
        UUID orderId = insertOrder("READY");

        dispatch.dispatchReadyOrder(orderId);

        assertEquals(0, offerCount(orderId));

        Actor insideRider = seedActor("RIDER", 2);
        locations.recordLocation(insideRider.id(), RESTAURANT_LAT + 0.89, RESTAURANT_LNG);
        UUID insideOrderId = insertOrder("READY");
        dispatch.dispatchReadyOrder(insideOrderId);

        assertEquals(insideRider.id().toString(), riderForOffer(offerId(insideOrderId)));
    }

    @Test
    void recordsCapacityBlockedAttemptsBeforeOfferCreation() {
        locations.recordLocation(rider.id(), RESTAURANT_LAT, RESTAURANT_LNG);
        jdbc.update("UPDATE rider SET current_load = capacity WHERE id = ?", rider.id().toString());
        UUID orderId = insertOrder("READY");

        dispatch.dispatchReadyOrder(orderId);

        assertEquals(1, jdbc.queryForObject(
            "SELECT COUNT(*) FROM order_events WHERE order_id = ? " +
                "AND type = 'DISPATCH_CAPACITY_BLOCKED'",
            Integer.class, orderId.toString()));
        assertEquals(0, offerCount(orderId));

        jdbc.update("UPDATE rider SET current_load = 0 WHERE id = ?", rider.id().toString());
        jdbc.update("UPDATE orders SET dispatch_retry_at = SYSDATE(6) WHERE id = ?", orderId.toString());
        dispatch.dispatchReadyOrder(orderId);

        assertEquals(1, offerCount(orderId));
        assertEquals(1, jdbc.queryForObject(
            "SELECT COUNT(*) FROM order_events WHERE order_id = ? AND type = 'RIDER_OFFERED'",
            Integer.class, orderId.toString()));
    }

    @Test
    void cancellationAndDeliveryReleaseReservedAndCurrentLoadExactlyOnce() {
        locations.recordLocation(rider.id(), RESTAURANT_LAT, RESTAURANT_LNG);

        UUID pendingOrder = insertOrder("READY");
        dispatch.dispatchReadyOrder(pendingOrder);
        UUID pendingOffer = offerId(pendingOrder);
        orders.transition(pendingOrder, principal(admin), OrderStatus.CANCELLED);
        assertEquals("CANCELLED", offerStatus(pendingOffer));
        assertEquals(0, riderLoad(rider.id(), "reserved_load"));

        UUID cancelledAssignedOrder = insertOrder("READY");
        dispatch.dispatchReadyOrder(cancelledAssignedOrder);
        UUID cancelledAssignedOffer = offerId(cancelledAssignedOrder);
        dispatch.acceptOffer(rider.id(), cancelledAssignedOffer);
        orders.transition(cancelledAssignedOrder, principal(admin), OrderStatus.CANCELLED);
        assertEquals("CANCELLED", offerStatus(cancelledAssignedOffer));
        assertEquals(0, riderLoad(rider.id(), "current_load"));

        UUID deliveredOrder = insertOrder("READY");
        dispatch.dispatchReadyOrder(deliveredOrder);
        UUID deliveredOffer = offerId(deliveredOrder);
        dispatch.acceptOffer(rider.id(), deliveredOffer);
        orders.transition(deliveredOrder, principal(rider), OrderStatus.PICKED_UP);
        orders.transition(deliveredOrder, principal(rider), OrderStatus.DELIVERED);
        assertEquals("ACCEPTED", offerStatus(deliveredOffer));
        assertEquals(0, riderLoad(rider.id(), "current_load"));
        assertEquals("DELIVERED", orderStatus(deliveredOrder));
    }

    private MvcResult postLocation(Actor actor, UUID riderId, double lat, double lng) throws Exception {
        return mockMvc.perform(post("/api/riders/{riderId}/location", riderId)
                .header("Authorization", "Bearer " + actor.token())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"lat\":" + lat + ",\"lng\":" + lng + "}"))
            .andReturn();
    }

    private MvcResult getOffers(Actor actor, UUID riderId) throws Exception {
        return mockMvc.perform(get("/api/riders/{riderId}/offers", riderId)
                .header("Authorization", "Bearer " + actor.token()))
            .andReturn();
    }

    private MvcResult acceptOffer(Actor actor, UUID riderId, UUID offerId) throws Exception {
        return mockMvc.perform(post("/api/riders/{riderId}/offers/{offerId}/accept", riderId, offerId)
                .header("Authorization", "Bearer " + actor.token()))
            .andReturn();
    }

    private Actor seedActor(String role, int capacity) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO app_user(id, username, role) VALUES (?, ?, ?)",
            id.toString(), "phase4_" + role.toLowerCase() + "_" + id, role);
        if ("CUSTOMER".equals(role)) {
            jdbc.update("INSERT INTO customer(id) VALUES (?)", id.toString());
        } else if ("RESTAURANT".equals(role)) {
            jdbc.update("INSERT INTO restaurant(id, lat, lng) VALUES (?, ?, ?)",
                id.toString(), RESTAURANT_LAT, RESTAURANT_LNG);
        } else if ("RIDER".equals(role)) {
            jdbc.update("INSERT INTO rider(id, capacity, current_load, reserved_load, online) " +
                    "VALUES (?, ?, 0, 0, TRUE)",
                id.toString(), capacity);
        }
        return actor(id, role);
    }

    private Actor actor(UUID id, String role) {
        return new Actor(id, jwtService.createToken(id, role), role);
    }

    private AuthPrincipal principal(Actor actor) {
        return new AuthPrincipal(actor.id(), actor.role());
    }

    private UUID insertOrder(String status) {
        UUID id = UUID.randomUUID();
        jdbc.update(
            "INSERT INTO orders(id, customer_id, restaurant_id, status, payment_status, total, " +
                "delivery_lat, delivery_lng) VALUES (?, ?, ?, ?, 'PAID', 100, ?, ?)",
            id.toString(), customer.id().toString(), restaurant.id().toString(), status,
            RESTAURANT_LAT, RESTAURANT_LNG);
        return id;
    }

    private UUID offerId(UUID orderId) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        List<String> offerIds = List.of();
        while (System.nanoTime() < deadline) {
            offerIds = jdbc.queryForList(
                "SELECT id FROM offer WHERE order_id = ? AND status IN ('PENDING', 'ACCEPTED') " +
                    "ORDER BY created_at DESC LIMIT 1",
                String.class, orderId.toString());
            if (!offerIds.isEmpty()) break;
            try {
                Thread.sleep(25);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new AssertionError("Interrupted while waiting for offer " + orderId, interrupted);
            }
        }
        assertTrue(!offerIds.isEmpty(), "Timed out waiting for dispatch offer " + orderId);
        return UUID.fromString(offerIds.get(0));
    }

    private void awaitRiderLocations(int expectedCount) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        int visibleCount = 0;
        while (System.nanoTime() < deadline) {
            visibleCount = locations.nearbyOnlineRiders(RESTAURANT_LAT, RESTAURANT_LNG).size();
            if (visibleCount >= expectedCount) return;
            try {
                Thread.sleep(25);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new AssertionError("Interrupted while waiting for rider locations", interrupted);
            }
        }
        assertTrue(visibleCount >= expectedCount,
            "Timed out waiting for " + expectedCount + " online rider locations; saw " + visibleCount);
    }

    private UUID offerIdForRider(UUID orderId, UUID riderId) {
        return UUID.fromString(jdbc.queryForObject(
            "SELECT id FROM offer WHERE order_id = ? AND rider_id = ? " +
                "ORDER BY created_at DESC LIMIT 1",
            String.class, orderId.toString(), riderId.toString()));
    }

    private String riderForOffer(UUID offerId) {
        return jdbc.queryForObject("SELECT rider_id FROM offer WHERE id = ?", String.class, offerId.toString());
    }

    private String offerStatus(UUID offerId) {
        return jdbc.queryForObject("SELECT status FROM offer WHERE id = ?", String.class, offerId.toString());
    }

    private String orderStatus(UUID orderId) {
        return jdbc.queryForObject("SELECT status FROM orders WHERE id = ?", String.class, orderId.toString());
    }

    private int offerCount(UUID orderId) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM offer WHERE order_id = ?",
            Integer.class, orderId.toString());
    }

    private int riderLoad(UUID riderId, String column) {
        if (!"current_load".equals(column) && !"reserved_load".equals(column)) {
            throw new IllegalArgumentException("Unsupported rider load column");
        }
        return jdbc.queryForObject(
            "SELECT " + column + " FROM rider WHERE id = ?", Integer.class, riderId.toString());
    }

    private List<OfferAssignment> queryAssignments(List<UUID> orderIds, String status) {
        String placeholders = placeholders(orderIds.size());
        Object[] args = new Object[orderIds.size() + 1];
        args[0] = status;
        for (int i = 0; i < orderIds.size(); i++) {
            args[i + 1] = orderIds.get(i).toString();
        }
        return jdbc.query(
            "SELECT id, rider_id FROM offer WHERE status = ? AND order_id IN (" + placeholders + ")",
            (rs, rowNum) -> new OfferAssignment(
                UUID.fromString(rs.getString("id")),
                UUID.fromString(rs.getString("rider_id"))),
            args);
    }

    private String placeholders(int count) {
        return String.join(",", Collections.nCopies(count, "?"));
    }

    private void awaitStart(CountDownLatch start) {
        try {
            if (!start.await(30, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Timed out waiting to start concurrent operation");
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted before concurrent operation started", ex);
        }
    }

    private void assertError(MvcResult result, int status, String code) throws Exception {
        assertEquals(status, result.getResponse().getStatus(), result.getResponse().getContentAsString());
        assertEquals(code, JsonPath.read(result.getResponse().getContentAsString(), "$.error.code"));
        assertNotNull(JsonPath.read(result.getResponse().getContentAsString(), "$.error.request_id"));
    }

    private record Actor(UUID id, String token, String role) {}

    private record OfferAssignment(UUID offerId, UUID riderId) {}
}
