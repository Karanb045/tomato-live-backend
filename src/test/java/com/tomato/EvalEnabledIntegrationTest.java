package com.tomato;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.http.MediaType;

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
        Integer riderCount = jdbc.queryForObject(
            "SELECT COUNT(*) FROM rider WHERE id = ?", Integer.class, riderId);
        Integer restaurantCount = jdbc.queryForObject(
            "SELECT COUNT(*) FROM restaurant WHERE id = ?", Integer.class, restaurantId);
        Integer customerCount = jdbc.queryForObject(
            "SELECT COUNT(*) FROM customer", Integer.class);
        Double restaurantLat = jdbc.queryForObject(
            "SELECT lat FROM restaurant WHERE id = ?", Double.class, restaurantId);

        assertEquals(1, riderCount);
        assertEquals(1, restaurantCount);
        assertEquals(1, customerCount);
        org.junit.jupiter.api.Assertions.assertEquals(12.97, restaurantLat, 0.01);
        mockMvc.perform(get("/api/admin/health").header("Authorization", "Bearer " + riderToken))
            .andExpect(status().isForbidden());
    }
}
