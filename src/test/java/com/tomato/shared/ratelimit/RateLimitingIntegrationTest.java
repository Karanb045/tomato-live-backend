package com.tomato.shared.ratelimit;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.tomato.Phase1IntegrationTestBase;
import com.tomato.auth.service.JwtService;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest(properties = {
    "jwt.secret=rate-limit-integration-test-secret-key-at-least-32-bytes",
    "admin.username=rate-limit-admin",
    "admin.password=rate-limit-admin-password",
    "payment.webhook.secret=rate-limit-webhook-secret",
    "eval.hooks-enabled=false",
    "rate-limit.enabled=true",
    "rate-limit.window-seconds=1",
    "rate-limit.default-requests=2",
    "rate-limit.login-requests=2",
    "rate-limit.support-requests=2",
    "rate-limit.eval-requests=2"
})
@AutoConfigureMockMvc
class RateLimitingIntegrationTest extends Phase1IntegrationTestBase {
    @Autowired private MockMvc mockMvc;
    @Autowired private JwtService jwtService;

    @Test
    void defaultLimitReturnsStandard429AndResets() throws Exception {
        String token = jwtService.createToken(UUID.randomUUID(), "ADMIN");
        String requestId = "rate-limit-request";

        mockMvc.perform(get("/api/admin/health").header("Authorization", "Bearer " + token))
            .andExpect(status().isOk());
        mockMvc.perform(get("/api/admin/health").header("Authorization", "Bearer " + token))
            .andExpect(status().isOk());
        mockMvc.perform(get("/api/admin/health")
                .header("Authorization", "Bearer " + token).header("X-Request-ID", requestId))
            .andExpect(status().isTooManyRequests())
            .andExpect(header().exists("Retry-After"))
            .andExpect(jsonPath("$.error.code").value("RATE_LIMITED"))
            .andExpect(jsonPath("$.error.message").value("Rate limit exceeded"))
            .andExpect(jsonPath("$.error.details.retry_after_seconds").isNumber())
            .andExpect(jsonPath("$.error.request_id").value(requestId));

        Thread.sleep(1_150);
        mockMvc.perform(get("/api/admin/health").header("Authorization", "Bearer " + token))
            .andExpect(status().isOk());
    }

    @Test
    void exemptEndpointsDoNotConsumeOrHitTheLimit() throws Exception {
        for (int i = 0; i < 4; i++) {
            mockMvc.perform(get("/health")).andExpect(status().isOk());
            mockMvc.perform(get("/docs")).andExpect(status().is3xxRedirection());
        }
    }
}
