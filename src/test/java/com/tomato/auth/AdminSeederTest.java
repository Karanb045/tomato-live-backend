package com.tomato.auth;
import com.tomato.auth.service.AdminSeeder;

import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;

class AdminSeederTest {
    @Test
    void rejectsMissingAdminPassword() {
        assertThrows(IllegalStateException.class, () ->
            new AdminSeeder(
                org.mockito.Mockito.mock(JdbcTemplate.class),
                org.mockito.Mockito.mock(PasswordEncoder.class),
                "admin",
                " "));
    }
}
