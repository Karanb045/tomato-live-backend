package com.tomato.shared.health;

import java.sql.SQLException;
import java.util.Map;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class HealthController {
    private static final Logger log = LoggerFactory.getLogger(HealthController.class);

    private final DataSource dataSource;
    private final RedisConnectionFactory redisConnectionFactory;

    public HealthController(DataSource dataSource, RedisConnectionFactory redisConnectionFactory) {
        this.dataSource = dataSource;
        this.redisConnectionFactory = redisConnectionFactory;
    }

    @GetMapping("/health")
    public ResponseEntity<Map<String, Object>> health() {
        String databaseStatus = databaseStatus();
        String redisStatus = redisStatus();
        String overallStatus = "UP".equals(databaseStatus) && "UP".equals(redisStatus) ? "UP" : "DOWN";
        Map<String, Object> response = Map.of(
            "status", overallStatus,
            "components", Map.of(
                "database", Map.of("status", databaseStatus),
                "redis", Map.of("status", redisStatus)));
        return ResponseEntity.status("UP".equals(overallStatus) ? HttpStatus.OK : HttpStatus.SERVICE_UNAVAILABLE)
            .body(response);
    }

    private String databaseStatus() {
        try (var connection = dataSource.getConnection()) {
            return connection.isValid(2) ? "UP" : "DOWN";
        } catch (SQLException ex) {
            log.warn("Database health check failed", ex);
            return "DOWN";
        }
    }

    private String redisStatus() {
        try (RedisConnection connection = redisConnectionFactory.getConnection()) {
            return "PONG".equalsIgnoreCase(connection.ping()) ? "UP" : "DOWN";
        } catch (DataAccessException ex) {
            log.warn("Redis health check failed", ex);
            return "DOWN";
        }
    }
}
