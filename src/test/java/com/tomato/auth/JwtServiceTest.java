package com.tomato.auth;
import com.tomato.auth.service.JwtService;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.jsonwebtoken.Claims;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class JwtServiceTest {
    @Test
    void createsAndParsesRoleToken() {
        JwtService service = new JwtService("test-secret-at-least-32-bytes-long", 60);
        UUID id = UUID.randomUUID();

        String token = service.createToken(id, "CUSTOMER");
        Claims claims = service.parse(token);

        assertEquals(id.toString(), claims.getSubject());
        assertEquals("CUSTOMER", claims.get("role", String.class));
    }

    @Test
    void rejectsMissingJwtSecret() {
        assertThrows(IllegalStateException.class, () -> new JwtService("", 60));
    }
}
