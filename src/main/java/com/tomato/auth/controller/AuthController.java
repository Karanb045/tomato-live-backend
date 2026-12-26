package com.tomato.auth.controller;
import com.tomato.auth.service.JwtService;

import com.tomato.shared.api.ApiException;
import com.tomato.shared.api.ErrorCode;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/auth")
public class AuthController {
    private final JdbcTemplate jdbc;
    private final PasswordEncoder passwordEncoder;
    private final JwtService jwtService;

    public AuthController(JdbcTemplate jdbc, PasswordEncoder passwordEncoder, JwtService jwtService) {
        this.jdbc = jdbc;
        this.passwordEncoder = passwordEncoder;
        this.jwtService = jwtService;
    }

    @PostMapping("/login")
    public Map<String, String> login(@Valid @RequestBody LoginRequest request) {
        var rows = jdbc.query(
            "SELECT id, password_hash, role FROM app_user WHERE username = ? AND active = TRUE",
            (rs, rowNum) -> new UserRow(
                UUID.fromString(rs.getString("id")),
                rs.getString("password_hash"),
                rs.getString("role")),
            request.username());
        if (rows.isEmpty()) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, ErrorCode.UNAUTHORIZED, "Invalid credentials");
        }
        UserRow user = rows.getFirst();
        if (user.passwordHash() == null || !passwordEncoder.matches(request.password(), user.passwordHash())) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, ErrorCode.UNAUTHORIZED, "Invalid credentials");
        }
        return Map.of("token", jwtService.createToken(user.id(), user.role()));
    }

    public record LoginRequest(@NotBlank String username, @NotBlank String password) {}
    private record UserRow(UUID id, String passwordHash, String role) {}
}
