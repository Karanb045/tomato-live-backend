package com.tomato.shared.ratelimit;

import com.tomato.auth.security.AuthPrincipal;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.Locale;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;

@Service
public class RateLimitService {
    private static final Logger log = LoggerFactory.getLogger(RateLimitService.class);
    private static final DefaultRedisScript<List<Long>> INCREMENT = new DefaultRedisScript<>(
        "local count = redis.call('INCR', KEYS[1]) "
            + "if count == 1 then redis.call('PEXPIRE', KEYS[1], ARGV[1]) end "
            + "return {count, redis.call('PTTL', KEYS[1])}",
        (Class<List<Long>>) (Class<?>) List.class);

    private final StringRedisTemplate redis;
    private final RateLimitProperties properties;

    public RateLimitService(StringRedisTemplate redis, RateLimitProperties properties) {
        this.redis = redis;
        this.properties = properties;
    }

    public Decision check(HttpServletRequest request) {
        if (!properties.isEnabled() || isExempt(request)) return Decision.permitted();
        int limit = limitFor(request);
        String key = "tomato:rate-limit:" + bucket(request) + ":" + identity(request);
        try {
            List<Long> result = redis.execute(INCREMENT, List.of(key),
                Long.toString(properties.getWindowSeconds() * 1000));
            if (result == null || result.size() < 2 || result.get(0) == null || result.get(1) == null) {
                log.warn("Rate limiter returned an invalid Redis response; allowing request");
                return Decision.permitted();
            }
            long count = result.get(0);
            long retryAfter = Math.max(1, (result.get(1) + 999) / 1000);
            return count <= limit ? Decision.permitted() : Decision.rejected(retryAfter);
        } catch (RuntimeException ex) {
            log.warn("Rate limiter Redis failure; allowing request", ex);
            return Decision.permitted();
        }
    }

    private int limitFor(HttpServletRequest request) {
        String path = path(request);
        if ("/api/auth/login".equals(path)) return properties.getLoginRequests();
        if ("/api/support/ask".equals(path)) return properties.getSupportRequests();
        if ("/api/eval/actors".equals(path)) return properties.getEvalRequests();
        return properties.getDefaultRequests();
    }

    private String bucket(HttpServletRequest request) {
        String path = path(request);
        if ("/api/auth/login".equals(path)) return "login";
        if ("/api/support/ask".equals(path)) return "support";
        if ("/api/eval/actors".equals(path)) return "eval";
        return "default";
    }

    private boolean isExempt(HttpServletRequest request) {
        String path = path(request);
        if ("/health".equals(path) || "/actuator/health".equals(path)
            || "/docs".equals(path) || path.startsWith("/docs/")
            || "/swagger-ui".equals(path) || path.startsWith("/swagger-ui/")
            || "/v3/api-docs".equals(path) || path.startsWith("/v3/api-docs/")) return true;
        if ("/api/payments/webhook".equals(path)) return true;
        if ("GET".equalsIgnoreCase(request.getMethod()) && path.startsWith("/api/orders/")) return true;
        if ("POST".equalsIgnoreCase(request.getMethod()) && path.matches("/api/riders/[^/]+/location")) return true;
        if ("GET".equalsIgnoreCase(request.getMethod()) && path.matches("/api/riders/[^/]+/offers")) return true;
        if ("POST".equalsIgnoreCase(request.getMethod()) && path.matches("/api/riders/[^/]+/offers/[^/]+/accept")) return true;
        return "GET".equalsIgnoreCase(request.getMethod()) && path.matches("/api/orders/[^/]+/track");
    }

    private String identity(HttpServletRequest request) {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication != null && authentication.isAuthenticated()
            && authentication.getPrincipal() instanceof AuthPrincipal principal) {
            return "user:" + principal.id();
        }
        return "ip:" + clientIp(request);
    }

    String clientIp(HttpServletRequest request) {
        String forwarded = request.getHeader("X-Forwarded-For");
        if (forwarded == null || forwarded.isBlank()) return request.getRemoteAddr();
        String[] addresses = forwarded.split(",");
        int index = Math.max(0, addresses.length - Math.max(1, properties.getTrustedProxyHops()) - 1);
        return addresses[Math.min(index, addresses.length - 1)].trim();
    }

    private String path(HttpServletRequest request) {
        return request.getRequestURI() == null ? "" : request.getRequestURI().toLowerCase(Locale.ROOT);
    }

    public record Decision(boolean allowed, long retryAfterSeconds) {
        static Decision permitted() { return new Decision(true, 0); }
        static Decision rejected(long seconds) { return new Decision(false, seconds); }
    }
}
