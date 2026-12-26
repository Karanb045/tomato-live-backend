package com.tomato;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import com.tomato.dispatch.infrastructure.DispatchStreamWorker;
import com.tomato.riders.service.RiderLocationService;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

@SpringBootTest(properties = {
    "jwt.secret=phase1-integration-test-secret-key-at-least-32-bytes",
    "admin.username=phase1-admin",
    "admin.password=phase1-admin-password",
    "payment.webhook.secret=phase1-integration-test-webhook-secret",
    "eval.hooks-enabled=true"
})
@AutoConfigureMockMvc
class EvalEnabledIntegrationTest extends Phase1IntegrationTestBase {
    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private StringRedisTemplate redis;
    @Autowired private DispatchStreamWorker streamWorker;

    @Test
    void enabledEvalCreatesPersistedActorsAndReturnsRoleTokens() throws Exception {
        MvcResult result = mockMvc.perform(post("/api/eval/actors")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"riders\":1,\"restaurants\":1,\"customers\":1," +
                    "\"near\":{\"lat\":12.97,\"lng\":77.59},\"rider_capacity\":2}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.riders.length()").value(1))
            .andExpect(jsonPath("$.restaurants.length()").value(1))
            .andExpect(jsonPath("$.customers.length()").value(1))
            .andExpect(jsonPath("$.riders[0].token").isNotEmpty())
            .andExpect(jsonPath("$.riders[0].capacity").value(2))
            .andReturn();

        String riderId = com.jayway.jsonpath.JsonPath.read(
            result.getResponse().getContentAsString(), "$.riders[0].id");
        String riderToken = com.jayway.jsonpath.JsonPath.read(
            result.getResponse().getContentAsString(), "$.riders[0].token");
        String restaurantId = com.jayway.jsonpath.JsonPath.read(
            result.getResponse().getContentAsString(), "$.restaurants[0].id");
        String customerId = com.jayway.jsonpath.JsonPath.read(
            result.getResponse().getContentAsString(), "$.customers[0].id");
        Integer riderCount = jdbc.queryForObject(
            "SELECT COUNT(*) FROM rider WHERE id = ?", Integer.class, riderId);
        Integer restaurantCount = jdbc.queryForObject(
            "SELECT COUNT(*) FROM restaurant WHERE id = ?", Integer.class, restaurantId);
        Integer customerCount = jdbc.queryForObject(
            "SELECT COUNT(*) FROM customer WHERE id = ?", Integer.class, customerId);
        Double restaurantLat = jdbc.queryForObject(
            "SELECT lat FROM restaurant WHERE id = ?", Double.class, restaurantId);

        assertEquals(1, riderCount);
        assertEquals(1, restaurantCount);
        assertEquals(1, customerCount);
        org.junit.jupiter.api.Assertions.assertEquals(12.97, restaurantLat, 0.01);
        mockMvc.perform(get("/api/admin/health").header("Authorization", "Bearer " + riderToken))
            .andExpect(status().isForbidden());
    }

    @Test
    void evalActorsCanCompleteOrderThroughOfferLookupWithoutLocationPing() throws Exception {
        redis.delete(java.util.List.of(
            RiderLocationService.GEO_KEY,
            RiderLocationService.LAST_SEEN_KEY,
            DispatchStreamWorker.STREAM_KEY));
        streamWorker.initializeConsumerGroup();

        MvcResult actorResult = mockMvc.perform(post("/api/eval/actors")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"riders\":1,\"restaurants\":1,\"customers\":1," +
                    "\"near\":{\"lat\":12.97,\"lng\":77.59},\"rider_capacity\":2}"))
            .andExpect(status().isOk())
            .andReturn();
        String riderId = JsonPath.read(actorResult.getResponse().getContentAsString(),
            "$.riders[0].id");
        String riderToken = JsonPath.read(actorResult.getResponse().getContentAsString(),
            "$.riders[0].token");
        String restaurantId = JsonPath.read(actorResult.getResponse().getContentAsString(),
            "$.restaurants[0].id");
        String restaurantToken = JsonPath.read(actorResult.getResponse().getContentAsString(),
            "$.restaurants[0].token");
        String customerId = JsonPath.read(actorResult.getResponse().getContentAsString(),
            "$.customers[0].id");
        String customerToken = JsonPath.read(actorResult.getResponse().getContentAsString(),
            "$.customers[0].token");

        assertNotNull(redis.opsForZSet().score(RiderLocationService.LAST_SEEN_KEY, riderId));
        var riderPosition = redis.opsForGeo().position(RiderLocationService.GEO_KEY, riderId).getFirst();
        assertEquals(12.97, riderPosition.getY(), 0.0001);
        assertEquals(77.59, riderPosition.getX(), 0.0001);
        assertEquals(12.97, jdbc.queryForObject(
            "SELECT lat FROM restaurant WHERE id = ?", Double.class, restaurantId), 0.0001);
        assertEquals(12.97, jdbc.queryForObject(
            "SELECT lat FROM customer WHERE id = ?", Double.class, customerId), 0.0001);

        MvcResult created = mockMvc.perform(post("/api/orders")
                .header("Authorization", "Bearer " + customerToken)
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"restaurantId\":\"" + restaurantId + "\"," +
                    "\"items\":[{\"name\":\"Meal\",\"quantity\":1,\"unit_price\":100}]," +
                    "\"extra\":\"ignored\"}"))
            .andExpect(status().isCreated())
            .andReturn();
        String orderId = JsonPath.read(created.getResponse().getContentAsString(), "$.id");
        String eventId = "eval-payment-" + UUID.randomUUID();
        String webhookBody = "{\"id\":\"" + eventId +
            "\",\"type\":\"payment.succeeded\",\"data\":{\"order_id\":\"" + orderId +
            "\",\"amount\":100}}";
        String timestamp = Long.toString(System.currentTimeMillis() / 1000);

        mockMvc.perform(post("/api/payments/webhook")
                .header("X-Signature", signature(
                    timestamp, webhookBody, "phase1-integration-test-webhook-secret"))
                .contentType(MediaType.APPLICATION_JSON)
                .content(webhookBody))
            .andExpect(status().isOk());

        mockMvc.perform(post("/api/orders/{orderId}/status", orderId)
                .header("Authorization", "Bearer " + restaurantToken)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"new_status\":\"ACCEPTED\",\"unknown\":true}"))
            .andExpect(status().isOk());
        mockMvc.perform(post("/api/orders/{orderId}/status", orderId)
                .header("Authorization", "Bearer " + restaurantToken)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"status\":\"READY\"}"))
            .andExpect(status().isOk());

        streamWorker.publishOutboxBatch();
        streamWorker.consumeStreamBatch();
        mockMvc.perform(get("/api/riders/{riderId}/offers", riderId)
                .header("Authorization", "Bearer " + riderToken))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.offers.length()").value(1))
            .andExpect(jsonPath("$.offers[0].order_id").value(orderId));
    }

    private String signature(String timestamp, String body, String secret) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        mac.update(timestamp.getBytes(StandardCharsets.US_ASCII));
        mac.update((byte) '.');
        String digest = HexFormat.of().formatHex(mac.doFinal(body.getBytes(StandardCharsets.UTF_8)));
        return "t=" + timestamp + ",v1=" + digest;
    }
}
