package com.tomato.auth.service;

import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;

@Component
public class AdminSeeder implements ApplicationRunner {
    private final JdbcTemplate jdbc;
    private final PasswordEncoder passwordEncoder;
    private final String username;
    private final String password;

    public AdminSeeder(JdbcTemplate jdbc, PasswordEncoder passwordEncoder,
                       @Value("${admin.username}") String username,
                       @Value("${admin.password}") String password) {
        if (password == null || password.isBlank()) {
            throw new IllegalStateException("ADMIN_PASSWORD must be set and non-blank");
        }
        this.jdbc = jdbc;
        this.passwordEncoder = passwordEncoder;
        this.username = username;
        this.password = password;
    }

    @Override
    public void run(ApplicationArguments args) {
        Integer count = jdbc.queryForObject(
            "SELECT COUNT(*) FROM app_user WHERE username = ?", Integer.class, username);
        if (count != null && count > 0) return;
        jdbc.update(
            "INSERT INTO app_user(id, username, password_hash, role) VALUES (?, ?, ?, 'ADMIN')",
            UUID.randomUUID().toString(), username, passwordEncoder.encode(password));
    }
}
