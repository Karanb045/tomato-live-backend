package com.tomato;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.auth.service.JwtService;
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
    "eval.hooks-enabled=false",
    "PORT=8123"
})
@AutoConfigureMockMvc
class Phase1SecurityIntegrationTest extends Phase1IntegrationTestBase {
    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private JwtService jwtService;
    @Autowired private org.springframework.core.env.Environment environment;
    @Autowired private ObjectMapper objectMapper;

    @Test
    void serverPortUsesPlatformPortWithLocalFallback() {
        org.junit.jupiter.api.Assertions.assertEquals("8123", environment.getProperty("server.port"));
    }

    @Test
    void flywayMigrationCreatesExpectedSchema() {
        Integer migrationCount = jdbc.queryForObject(
            "SELECT COUNT(*) FROM flyway_schema_history WHERE version = '1' AND success = TRUE",
            Integer.class);
        Integer outboxCount = jdbc.queryForObject(
            "SELECT COUNT(*) FROM information_schema.tables " +
                "WHERE table_schema = DATABASE() AND table_name = 'dispatch_outbox'",
            Integer.class);

        org.junit.jupiter.api.Assertions.assertEquals(1, migrationCount);
        org.junit.jupiter.api.Assertions.assertEquals(1, outboxCount);
    }

    @Test
    void mysqlUsesInnoDbReadCommittedAndUtc() {
        String engine = jdbc.queryForObject(
            "SELECT engine FROM information_schema.tables " +
                "WHERE table_schema = DATABASE() AND table_name = 'offer'",
            String.class);
        String isolation = jdbc.queryForObject("SELECT @@transaction_isolation", String.class);
        String timeZone = jdbc.queryForObject("SELECT @@session.time_zone", String.class);

        org.junit.jupiter.api.Assertions.assertEquals("InnoDB", engine);
        org.junit.jupiter.api.Assertions.assertEquals("READ-COMMITTED", isolation);
        org.junit.jupiter.api.Assertions.assertEquals("+00:00", timeZone);
    }

    @Test
    void adminCanLogInAndUseAdminEndpoint() throws Exception {
        String token = login("phase1-admin-password");

        mockMvc.perform(get("/api/admin/health").header("Authorization", "Bearer " + token))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.status").value("UP"));
    }

    @Test
    void wrongPasswordReturnsUnauthorized() throws Exception {
        mockMvc.perform(post("/api/auth/login")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"username\":\"phase1-admin\",\"password\":\"wrong-password\"}"))
            .andExpect(status().isUnauthorized())
            .andExpect(jsonPath("$.error.code").value("UNAUTHORIZED"));
    }

    @Test
    void missingAndInvalidTokensReturnStandardUnauthorizedErrors() throws Exception {
        mockMvc.perform(get("/api/admin/health").header("X-Request-ID", "missing-token-test"))
            .andExpect(status().isUnauthorized())
            .andExpect(jsonPath("$.error.code").value("UNAUTHORIZED"))
            .andExpect(jsonPath("$.error.message").value("Authentication required"))
            .andExpect(jsonPath("$.error.details").isMap())
            .andExpect(jsonPath("$.error.request_id").value("missing-token-test"));

        mockMvc.perform(get("/api/admin/health")
                .header("Authorization", "Bearer not-a-valid-token")
                .header("X-Request-ID", "invalid-token-test"))
            .andExpect(status().isUnauthorized())
            .andExpect(jsonPath("$.error.code").value("UNAUTHORIZED"))
            .andExpect(jsonPath("$.error.message").value("Authentication required"))
            .andExpect(jsonPath("$.error.details").isMap())
            .andExpect(jsonPath("$.error.request_id").value("invalid-token-test"));
    }

    @Test
    void authenticatedUserWithWrongRoleIsForbidden() throws Exception {
        String customerToken = jwtService.createToken(UUID.randomUUID(), "CUSTOMER");

        mockMvc.perform(get("/api/admin/health")
                .header("Authorization", "Bearer " + customerToken)
                .header("X-Request-ID", "wrong-role-test"))
            .andExpect(status().isForbidden())
            .andExpect(jsonPath("$.error.code").value("FORBIDDEN"))
            .andExpect(jsonPath("$.error.message").value("Forbidden"))
            .andExpect(jsonPath("$.error.details").isMap())
            .andExpect(jsonPath("$.error.request_id").value("wrong-role-test"));
    }

    @Test
    void disabledEvalHookReturnsStandardNotFoundError() throws Exception {
        mockMvc.perform(post("/api/eval/actors")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"riders\":1,\"restaurants\":1,\"customers\":1," +
                    "\"near\":{\"lat\":12.97,\"lng\":77.59},\"rider_capacity\":2}"))
            .andExpect(status().isNotFound())
            .andExpect(jsonPath("$.error.code").value("EVAL_DISABLED"))
            .andExpect(jsonPath("$.error.request_id").isNotEmpty());
    }

    @Test
    void healthEndpointReportsPostgresAndRedisConnectivity() throws Exception {
        mockMvc.perform(get("/health"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.status").value("UP"))
            .andExpect(jsonPath("$.components.database.status").value("UP"))
            .andExpect(jsonPath("$.components.redis.status").value("UP"));
    }

    @Test
    void openApiDeclaresIdempotencyAndWebhookSignatureHeadersRequired() throws Exception {
        MvcResult result = mockMvc.perform(get("/v3/api-docs"))
            .andExpect(status().isOk())
            .andReturn();
        JsonNode paths = objectMapper.readTree(result.getResponse().getContentAsString())
            .path("paths");

        assertRequiredHeader(paths.path("/api/orders").path("post"), "Idempotency-Key");
        assertRequiredHeader(paths.path("/api/payments/webhook").path("post"), "X-Signature");
    }

    private void assertRequiredHeader(JsonNode operation, String headerName) {
        for (JsonNode parameter : operation.path("parameters")) {
            if (headerName.equals(parameter.path("name").asText())) {
                assertTrue(parameter.path("required").asBoolean(), headerName);
                return;
            }
        }
        fail("OpenAPI does not declare " + headerName);
    }

    private String login(String password) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/auth/login")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"username\":\"phase1-admin\",\"password\":\"" + password + "\"}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.token").isNotEmpty())
            .andReturn();
        return com.jayway.jsonpath.JsonPath.read(result.getResponse().getContentAsString(), "$.token");
    }
}
