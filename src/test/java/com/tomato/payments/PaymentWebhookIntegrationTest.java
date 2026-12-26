package com.tomato.payments;
import com.tomato.orders.domain.OrderStatus;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.tomato.Phase1IntegrationTestBase;
import com.tomato.auth.service.JwtService;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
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
    "jwt.secret=phase3-integration-test-secret-key-at-least-32-bytes",
    "admin.username=phase3-admin",
    "admin.password=phase3-admin-password",
    "payment.webhook.secret=phase3-test-webhook-secret",
    "eval.hooks-enabled=false"
})
@AutoConfigureMockMvc
class PaymentWebhookIntegrationTest extends Phase1IntegrationTestBase {
    private static final String WEBHOOK_SECRET = "phase3-test-webhook-secret";
    private static final int ORDER_TOTAL = 375;

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private JwtService jwtService;

    private String adminToken;

    @BeforeEach
    void loadAdminToken() {
        String adminId = jdbc.queryForObject(
            "SELECT id FROM app_user WHERE username = 'phase3-admin'", String.class);
        adminToken = jwtService.createToken(UUID.fromString(adminId), "ADMIN");
    }

    @Test
    void appliesValidSignatureOverExactRawBytesAndMigratesRefundOutcome() throws Exception {
        UUID orderId = insertOrder("PLACED");
        String body = " { \"id\":\"evt_raw_" + UUID.randomUUID()
            + "\", \"type\":\"payment.succeeded\", \"data\":{\"order_id\":\"" + orderId
            + "\",\"amount\":" + ORDER_TOTAL + "} } ";

        MvcResult result = send(body, sign(body, currentTimestamp()));

        assertEquals(200, result.getResponse().getStatus(), result.getResponse().getContentAsString());
        assertEquals("{\"outcome\":\"APPLIED\"}", result.getResponse().getContentAsString());
        assertEquals("PAID", paymentStatus(orderId));
        assertEquals(1, paymentEventCount(orderId));
        assertEquals(1, jdbc.queryForObject(
            "SELECT COUNT(*) FROM information_schema.columns WHERE table_schema = DATABASE() " +
                "AND table_name = 'payment_event' AND column_name = 'outcome'",
            Integer.class));
    }

    @Test
    void rejectsMissingMalformedWrongAndOutOfWindowSignatures() throws Exception {
        UUID orderId = insertOrder("PLACED");
        String body = eventBody("evt_invalid_" + UUID.randomUUID(), orderId, ORDER_TOTAL);

        assertError(send(body, null), 401, "WEBHOOK_INVALID_SIGNATURE");
        assertError(send(body, "broken"), 401, "WEBHOOK_INVALID_SIGNATURE");
        assertError(send(body, "t=not-a-time,v1=" + "0".repeat(64)),
            401, "WEBHOOK_INVALID_SIGNATURE");
        assertError(send(body, "t=" + currentTimestamp() + ",v1=" + "0".repeat(64)),
            401, "WEBHOOK_INVALID_SIGNATURE");
        assertError(send(body, sign(body, currentTimestamp() - 301)),
            401, "WEBHOOK_INVALID_SIGNATURE");
        assertError(send(body, sign(body, currentTimestamp() + 301)),
            401, "WEBHOOK_INVALID_SIGNATURE");

        assertEquals("PENDING", paymentStatus(orderId));
        assertEquals(0, paymentEventCount(orderId));
    }

    @Test
    void rejectsMalformedEventBodiesAndUnknownOrders() throws Exception {
        String malformed = "{\"id\":\"evt_bad\",\"type\":\"payment.succeeded\","
            + "\"data\":{\"order_id\":\"not-a-uuid\",\"amount\":375}}";
        assertError(send(malformed, sign(malformed, currentTimestamp())), 400, "BAD_REQUEST");

        String unknownOrder = eventBody("evt_unknown_" + UUID.randomUUID(), UUID.randomUUID(), ORDER_TOTAL);
        assertError(send(unknownOrder, sign(unknownOrder, currentTimestamp())), 404, "NOT_FOUND");
    }

    @Test
    void rejectsAnAmountThatDoesNotMatchTheOrderAndChangesNothing() throws Exception {
        UUID orderId = insertOrder("PLACED");
        String body = eventBody("evt_amount_" + UUID.randomUUID(), orderId, ORDER_TOTAL + 1);

        assertError(send(body, sign(body, currentTimestamp())), 409, "PAYMENT_AMOUNT_MISMATCH");

        assertEquals("PENDING", paymentStatus(orderId));
        assertEquals(0, paymentEventCount(orderId));
    }

    @Test
    void replayReturnsConflictWithoutChangingTheAppliedPayment() throws Exception {
        UUID orderId = insertOrder("PLACED");
        String body = eventBody("evt_replay_" + UUID.randomUUID(), orderId, ORDER_TOTAL);
        String signature = sign(body, currentTimestamp());

        assertEquals(200, send(body, signature).getResponse().getStatus());
        assertError(send(body, signature), 409, "PAYMENT_EVENT_REPLAY");

        assertEquals("PAID", paymentStatus(orderId));
        assertEquals(1, paymentEventCount(orderId));
        assertEquals("APPLIED", paymentOutcome(orderId));
    }

    @Test
    void paymentForCancelledOrderIsRecordedAsRefundRequiredWithoutReactivation() throws Exception {
        UUID orderId = insertOrder("CANCELLED");
        String body = eventBody("evt_cancelled_" + UUID.randomUUID(), orderId, ORDER_TOTAL);

        MvcResult result = send(body, sign(body, currentTimestamp()));

        assertEquals(200, result.getResponse().getStatus(), result.getResponse().getContentAsString());
        assertEquals("{\"outcome\":\"REFUND_REQUIRED\"}", result.getResponse().getContentAsString());
        assertEquals("CANCELLED", orderStatus(orderId));
        assertEquals("PAID", paymentStatus(orderId));
        assertEquals("REFUND_REQUIRED", paymentOutcome(orderId));
    }

    @Test
    void cancellationAfterPaymentMarksTheAppliedEventForRefund() throws Exception {
        UUID orderId = insertOrder("PLACED");
        String body = eventBody("evt_cancel_after_payment_" + UUID.randomUUID(), orderId, ORDER_TOTAL);

        assertEquals(200, send(body, sign(body, currentTimestamp())).getResponse().getStatus());
        MvcResult cancellation = mockMvc.perform(post("/api/orders/{orderId}/status", orderId)
                .header("Authorization", "Bearer " + adminToken)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"status\":\"CANCELLED\"}"))
            .andReturn();

        assertEquals(200, cancellation.getResponse().getStatus(), cancellation.getResponse().getContentAsString());
        assertEquals("CANCELLED", orderStatus(orderId));
        assertEquals("PAID", paymentStatus(orderId));
        assertEquals("REFUND_REQUIRED", paymentOutcome(orderId));
    }

    @Test
    void oneHundredParallelDeliveriesApplyOneEventAndNeverReturnServerErrors() throws Exception {
        UUID orderId = insertOrder("PLACED");
        String body = eventBody("evt_parallel_" + UUID.randomUUID(), orderId, ORDER_TOTAL);
        String signature = sign(body, currentTimestamp());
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
                        throw new IllegalStateException("Timed out waiting to start webhook deliveries");
                    }
                    return send(body, signature);
                }));
            }
            assertTrue(ready.await(30, TimeUnit.SECONDS));
            start.countDown();

            int applied = 0;
            int replays = 0;
            int serverErrors = 0;
            for (Future<MvcResult> future : futures) {
                MvcResult result = future.get(60, TimeUnit.SECONDS);
                int status = result.getResponse().getStatus();
                if (status == 200) {
                    applied++;
                } else if (status == 409) {
                    replays++;
                } else if (status >= 500) {
                    serverErrors++;
                }
                assertTrue(status == 200 || status == 409,
                    "Unexpected webhook status " + status + ": " + result.getResponse().getContentAsString());
            }

            assertEquals(1, applied);
            assertEquals(requestCount - 1, replays);
            assertEquals(0, serverErrors);
            assertEquals(1, paymentEventCount(orderId));
            assertEquals("PAID", paymentStatus(orderId));
        } finally {
            start.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void paymentRacingWithCancellationLeavesOrderCancelledAndRequiresRefund() throws Exception {
        UUID orderId = insertOrder("PLACED");
        String body = eventBody("evt_race_" + UUID.randomUUID(), orderId, ORDER_TOTAL);
        String signature = sign(body, currentTimestamp());
        ExecutorService executor = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            Future<MvcResult> payment = executor.submit(() -> {
                ready.countDown();
                if (!start.await(30, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("Timed out waiting to start payment");
                }
                return send(body, signature);
            });
            Future<MvcResult> cancellation = executor.submit(() -> {
                ready.countDown();
                if (!start.await(30, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("Timed out waiting to start cancellation");
                }
                return mockMvc.perform(post("/api/orders/{orderId}/status", orderId)
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"CANCELLED\"}"))
                    .andReturn();
            });

            assertTrue(ready.await(30, TimeUnit.SECONDS));
            start.countDown();
            assertEquals(200, payment.get(60, TimeUnit.SECONDS).getResponse().getStatus());
            assertEquals(200, cancellation.get(60, TimeUnit.SECONDS).getResponse().getStatus());
        } finally {
            start.countDown();
            executor.shutdownNow();
        }

        assertEquals("CANCELLED", orderStatus(orderId));
        assertEquals("REFUND_REQUIRED", paymentOutcome(orderId));
        assertEquals(1, paymentEventCount(orderId));
    }

    private MvcResult send(String body, String signature) throws Exception {
        var request = post("/api/payments/webhook")
            .contentType(MediaType.APPLICATION_JSON)
            .content(body.getBytes(StandardCharsets.UTF_8));
        if (signature != null) {
            request.header("X-Signature", signature);
        }
        return mockMvc.perform(request).andReturn();
    }

    private String sign(String body, long timestamp) throws Exception {
        String timestampText = Long.toString(timestamp);
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(WEBHOOK_SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        mac.update(timestampText.getBytes(StandardCharsets.US_ASCII));
        mac.update((byte) '.');
        byte[] digest = mac.doFinal(body.getBytes(StandardCharsets.UTF_8));
        return "t=" + timestampText + ",v1=" + java.util.HexFormat.of().formatHex(digest);
    }

    private String eventBody(String eventId, UUID orderId, int amount) {
        return "{\"id\":\"" + eventId + "\",\"type\":\"payment.succeeded\","
            + "\"data\":{\"order_id\":\"" + orderId + "\",\"amount\":" + amount + "}}";
    }

    private long currentTimestamp() {
        return System.currentTimeMillis() / 1000;
    }

    private UUID insertOrder(String status) {
        UUID customerId = UUID.randomUUID();
        UUID restaurantId = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();
        jdbc.update("INSERT INTO app_user(id, username, role) VALUES (?, ?, 'CUSTOMER')",
            customerId.toString(), "payment_customer_" + customerId);
        jdbc.update("INSERT INTO app_user(id, username, role) VALUES (?, ?, 'RESTAURANT')",
            restaurantId.toString(), "payment_restaurant_" + restaurantId);
        jdbc.update("INSERT INTO restaurant(id, lat, lng) VALUES (?, 12.97, 77.59)",
            restaurantId.toString());
        jdbc.update(
            "INSERT INTO orders(id, customer_id, restaurant_id, status, payment_status, total, " +
                "delivery_lat, delivery_lng) VALUES (?, ?, ?, ?, 'PENDING', ?, 12.97, 77.59)",
            orderId.toString(), customerId.toString(), restaurantId.toString(), status, ORDER_TOTAL);
        return orderId;
    }

    private String orderStatus(UUID orderId) {
        return jdbc.queryForObject("SELECT status FROM orders WHERE id = ?", String.class, orderId.toString());
    }

    private String paymentStatus(UUID orderId) {
        return jdbc.queryForObject(
            "SELECT payment_status FROM orders WHERE id = ?", String.class, orderId.toString());
    }

    private String paymentOutcome(UUID orderId) {
        return jdbc.queryForObject(
            "SELECT outcome FROM payment_event WHERE order_id = ?", String.class, orderId.toString());
    }

    private int paymentEventCount(UUID orderId) {
        return jdbc.queryForObject(
            "SELECT COUNT(*) FROM payment_event WHERE order_id = ?", Integer.class, orderId.toString());
    }

    private void assertError(MvcResult result, int status, String code) throws Exception {
        assertEquals(status, result.getResponse().getStatus(), result.getResponse().getContentAsString());
        assertEquals(code,
            com.jayway.jsonpath.JsonPath.read(result.getResponse().getContentAsString(), "$.error.code"));
        assertTrue(com.jayway.jsonpath.JsonPath.read(
            result.getResponse().getContentAsString(), "$.error.request_id") != null);
    }
}
