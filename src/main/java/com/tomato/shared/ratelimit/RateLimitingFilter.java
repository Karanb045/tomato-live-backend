package com.tomato.shared.ratelimit;
import com.tomato.shared.api.ApiError;
import com.tomato.shared.api.ErrorCode;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

@Component
public class RateLimitingFilter extends OncePerRequestFilter {
    private final RateLimitService rateLimits;
    private final ObjectMapper objectMapper;

    public RateLimitingFilter(RateLimitService rateLimits, ObjectMapper objectMapper) {
        this.rateLimits = rateLimits;
        this.objectMapper = objectMapper;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        RateLimitService.Decision decision = rateLimits.check(request);
        if (decision.allowed()) {
            chain.doFilter(request, response);
            return;
        }
        String requestId = request.getHeader("X-Request-ID");
        if (requestId == null || requestId.isBlank()) requestId = UUID.randomUUID().toString();
        response.setStatus(429);
        response.setHeader("Retry-After", Long.toString(decision.retryAfterSeconds()));
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding("UTF-8");
        objectMapper.writeValue(response.getOutputStream(), Map.of("error", new ApiError(
            ErrorCode.RATE_LIMITED, "Rate limit exceeded",
            Map.of("retry_after_seconds", decision.retryAfterSeconds()), requestId)));
    }
}
