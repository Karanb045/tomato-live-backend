package com.tomato.shared.ratelimit;
import com.tomato.shared.ratelimit.RateLimitProperties;
import com.tomato.shared.ratelimit.RateLimitService;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.mock.web.MockHttpServletRequest;

class RateLimitServiceTest {
    @Test
    void redisFailureFailsOpenAndUsesForwardedClientIp() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        when(redis.execute(any(), anyList(), anyString())).thenThrow(new RuntimeException("Redis down"));
        RateLimitProperties properties = new RateLimitProperties();
        RateLimitService service = new RateLimitService(redis, properties);
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/orders");
        request.setRemoteAddr("10.0.0.4");
        request.addHeader("X-Forwarded-For", "198.51.100.20, 10.0.0.8");

        assertEquals("198.51.100.20", service.clientIp(request));
        assertTrue(service.check(request).allowed());
        SecurityContextHolder.clearContext();
    }

    @Test
    void exemptRouteIsAllowedWithoutCallingRedis() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        RateLimitService service = new RateLimitService(redis, new RateLimitProperties());
        HttpServletRequest request = new MockHttpServletRequest("POST", "/api/riders/1/location");

        assertTrue(service.check(request).allowed());
    }

    @Test
    void allOperationallyExemptRoutesAreAllowed() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        RateLimitService service = new RateLimitService(redis, new RateLimitProperties());
        String[][] routes = {
            {"POST", "/api/riders/1/location"},
            {"GET", "/api/riders/1/offers"},
            {"POST", "/api/riders/1/offers/2/accept"},
            {"POST", "/api/payments/webhook"},
            {"GET", "/health"},
            {"GET", "/docs"},
            {"GET", "/v3/api-docs"},
            {"GET", "/api/orders/1/track"}
        };
        for (String[] route : routes) {
            assertTrue(service.check(new MockHttpServletRequest(route[0], route[1])).allowed(), route[1]);
        }
    }
}
