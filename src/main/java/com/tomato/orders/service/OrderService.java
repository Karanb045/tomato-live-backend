package com.tomato.orders.service;
import com.tomato.orders.domain.OrderStatus;
import com.tomato.orders.dto.CreateOrderRequest;
import com.tomato.orders.dto.OrderResponse;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.auth.security.AuthPrincipal;
import com.tomato.shared.api.ApiException;
import com.tomato.shared.api.ErrorCode;
import com.tomato.dispatch.service.DispatchService;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.SQLException;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DeadlockLoserDataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import com.tomato.tracking.service.TrackingService;

@Service
public class OrderService {
    private static final int MAX_DEADLOCK_ATTEMPTS = 3;

    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;
    private final TransactionTemplate transactions;
    private final DispatchService dispatchService;
    private final TrackingService trackingService;

    public OrderService(JdbcTemplate jdbc, ObjectMapper objectMapper,
                        PlatformTransactionManager transactionManager,
                        DispatchService dispatchService,
                        TrackingService trackingService) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
        this.transactions = new TransactionTemplate(transactionManager);
        this.dispatchService = dispatchService;
        this.trackingService = trackingService;
    }

    public OrderResponse create(AuthPrincipal principal, String idempotencyKey, CreateOrderRequest request) {
        requireRole(principal, "CUSTOMER");
        validateIdempotencyKey(idempotencyKey);
        int total = calculateTotal(request);
        String bodyHash = hashBody(request);

        try {
            return executeWithDeadlockRetry(() ->
                transactions.execute(status ->
                    createInTransaction(principal, idempotencyKey, bodyHash, request, total)));
        } catch (DuplicateKeyException ex) {
            OrderResponse previous = findIdempotentResponse(principal.id(), idempotencyKey, bodyHash);
            if (previous != null) {
                return previous;
            }
            throw ex;
        }
    }

    public OrderResponse get(UUID orderId, AuthPrincipal principal) {
        List<OrderRow> rows = jdbc.query(
            "SELECT id, customer_id, restaurant_id, rider_id, status, payment_status, total " +
                "FROM orders WHERE id = ?",
            (rs, rowNum) -> new OrderRow(
                UUID.fromString(rs.getString("id")),
                UUID.fromString(rs.getString("customer_id")),
                UUID.fromString(rs.getString("restaurant_id")),
                rs.getString("rider_id") == null ? null : UUID.fromString(rs.getString("rider_id")),
                OrderStatus.valueOf(rs.getString("status")),
                rs.getString("payment_status"),
                rs.getInt("total")),
            orderId.toString());
        if (rows.isEmpty()) {
            throw notFound(orderId);
        }

        OrderRow order = rows.getFirst();
        if (!canView(order, principal)) {
            throw forbidden("You do not have access to this order");
        }
        return new OrderResponse(order.id(), order.status(), order.total());
    }

    public OrderResponse transition(UUID orderId, AuthPrincipal principal, OrderStatus target) {
        OrderResponse response = executeWithDeadlockRetry(() -> transactions.execute(status -> {
            List<OrderRow> rows = jdbc.query(
                "SELECT id, customer_id, restaurant_id, rider_id, status, payment_status, total " +
                    "FROM orders WHERE id = ? FOR UPDATE",
                (rs, rowNum) -> new OrderRow(
                    UUID.fromString(rs.getString("id")),
                    UUID.fromString(rs.getString("customer_id")),
                    UUID.fromString(rs.getString("restaurant_id")),
                    rs.getString("rider_id") == null ? null : UUID.fromString(rs.getString("rider_id")),
                    OrderStatus.valueOf(rs.getString("status")),
                    rs.getString("payment_status"),
                    rs.getInt("total")),
                orderId.toString());
            if (rows.isEmpty()) {
                throw notFound(orderId);
            }

            OrderRow order = rows.getFirst();
            if (!isLegalTransition(order.status(), target)) {
                throw new ApiException(HttpStatus.CONFLICT, ErrorCode.ILLEGAL_TRANSITION,
                    "Illegal order status transition",
                    Map.of("from", order.status().name(), "to", target.name()));
            }
            authorizeTransition(order, principal, target);
            if (target == OrderStatus.ACCEPTED && !"PAID".equals(order.paymentStatus())) {
                throw new ApiException(HttpStatus.CONFLICT, ErrorCode.PAYMENT_REQUIRED,
                    "Order cannot be accepted until payment is PAID");
            }

            if (target == OrderStatus.CANCELLED || target == OrderStatus.DELIVERED) {
                dispatchService.releaseForTerminalOrder(orderId, order.riderId(), target);
            }
            jdbc.update(
                "UPDATE orders SET status = ?, updated_at = CURRENT_TIMESTAMP(6) WHERE id = ?",
                target.name(), orderId.toString());
            if (target == OrderStatus.READY) {
                jdbc.update(
                    "UPDATE orders SET dispatch_retry_at = SYSDATE(6), dispatch_round = 1, " +
                        "dispatch_failures = 0 WHERE id = ?",
                    orderId.toString());
                jdbc.update(
                    "INSERT INTO dispatch_outbox(id, order_id, payload) " +
                        "VALUES (?, ?, JSON_OBJECT('order_id', ?))",
                    UUID.randomUUID().toString(), orderId.toString(), orderId.toString());
            }
            if (target == OrderStatus.CANCELLED && "PAID".equals(order.paymentStatus())) {
                jdbc.update(
                    "UPDATE payment_event SET outcome = 'REFUND_REQUIRED' " +
                        "WHERE order_id = ? AND outcome = 'APPLIED'",
                    orderId.toString());
            }
            insertEvent(orderId, order.status(), target, principal);
            return new OrderResponse(order.id(), target, order.total());
        }));
        trackingService.publishStatus(orderId, target);
        return response;
    }

    private OrderResponse createInTransaction(AuthPrincipal principal, String idempotencyKey,
                                               String bodyHash, CreateOrderRequest request, int total) {
        OrderResponse previous = findIdempotentResponse(principal.id(), idempotencyKey, bodyHash);
        if (previous != null) {
            return previous;
        }

        Integer restaurantCount = jdbc.queryForObject(
            "SELECT COUNT(*) FROM app_user u JOIN restaurant r ON r.id = u.id " +
                "WHERE u.id = ? AND u.role = 'RESTAURANT' AND u.active = TRUE",
            Integer.class, request.restaurantId().toString());
        if (restaurantCount == null || restaurantCount == 0) {
            throw new ApiException(HttpStatus.NOT_FOUND, ErrorCode.NOT_FOUND, "Restaurant not found");
        }

        CreateOrderRequest.DeliveryLocation deliveryLocation = request.deliveryLocation();
        if (deliveryLocation == null) {
            List<DeliveryPoint> fallbackPoints = jdbc.query(
                "SELECT COALESCE(c.lat, r.lat) AS lat, COALESCE(c.lng, r.lng) AS lng " +
                    "FROM customer c JOIN restaurant r ON r.id = ? WHERE c.id = ?",
                (rs, rowNum) -> new DeliveryPoint(rs.getDouble("lat"), rs.getDouble("lng")),
                request.restaurantId().toString(), principal.id().toString());
            if (fallbackPoints.isEmpty()) {
                throw new ApiException(HttpStatus.BAD_REQUEST, ErrorCode.BAD_REQUEST,
                    "Could not determine a default delivery location");
            }
            DeliveryPoint point = fallbackPoints.getFirst();
            deliveryLocation = new CreateOrderRequest.DeliveryLocation(point.lat(), point.lng());
        }

        UUID orderId = UUID.randomUUID();
        jdbc.update(
            "INSERT INTO orders(id, customer_id, restaurant_id, status, payment_status, total, " +
                "delivery_lat, delivery_lng) VALUES (?, ?, ?, 'PLACED', 'PENDING', ?, ?, ?)",
            orderId.toString(), principal.id().toString(), request.restaurantId().toString(), total,
            deliveryLocation.lat(), deliveryLocation.lng());

        for (CreateOrderRequest.Item item : request.items()) {
            jdbc.update(
                "INSERT INTO order_items(id, order_id, name, qty, price) VALUES (?, ?, ?, ?, ?)",
                UUID.randomUUID().toString(), orderId.toString(), item.name(), item.qty(), item.price());
        }
        insertEvent(orderId, null, OrderStatus.PLACED, principal);
        jdbc.update(
            "INSERT INTO order_idempotency(customer_id, idempotency_key, body_hash, order_id, " +
                "response_status, response_total) VALUES (?, ?, ?, ?, 'PLACED', ?)",
            principal.id().toString(), idempotencyKey, bodyHash, orderId.toString(), total);
        return new OrderResponse(orderId, OrderStatus.PLACED, total);
    }

    private OrderResponse findIdempotentResponse(UUID customerId, String key, String bodyHash) {
        List<IdempotencyRow> rows = jdbc.query(
            "SELECT i.body_hash, i.order_id, i.response_status, i.response_total " +
                "FROM order_idempotency i " +
                "WHERE i.customer_id = ? AND i.idempotency_key = ?",
            (rs, rowNum) -> new IdempotencyRow(
                rs.getString("body_hash"),
                UUID.fromString(rs.getString("order_id")),
                OrderStatus.valueOf(rs.getString("response_status")),
                rs.getInt("response_total")),
            customerId.toString(), key);
        if (rows.isEmpty()) {
            return null;
        }

        IdempotencyRow row = rows.getFirst();
        if (!MessageDigest.isEqual(
            row.bodyHash().getBytes(java.nio.charset.StandardCharsets.US_ASCII),
            bodyHash.getBytes(java.nio.charset.StandardCharsets.US_ASCII))) {
            throw new ApiException(HttpStatus.CONFLICT, ErrorCode.IDEMPOTENCY_CONFLICT,
                "Idempotency-Key was already used with a different request body");
        }
        return new OrderResponse(row.id(), row.status(), row.total());
    }

    private void insertEvent(UUID orderId, OrderStatus from, OrderStatus to, AuthPrincipal principal) {
        jdbc.update(
            "INSERT INTO order_events(id, order_id, type, data) " +
                "VALUES (?, ?, ?, JSON_OBJECT('from', ?, 'to', ?, 'actor_id', ?, 'actor_role', ?))",
            UUID.randomUUID().toString(), orderId.toString(),
            from == null ? "ORDER_CREATED" : "STATUS_CHANGED",
            from == null ? null : from.name(), to.name(), principal.id().toString(), principal.role());
    }

    private boolean canView(OrderRow order, AuthPrincipal principal) {
        return switch (principal.role()) {
            case "ADMIN" -> true;
            case "CUSTOMER" -> order.customerId().equals(principal.id());
            case "RESTAURANT" -> order.restaurantId().equals(principal.id());
            case "RIDER" -> order.riderId() != null && order.riderId().equals(principal.id());
            default -> false;
        };
    }

    private void authorizeTransition(OrderRow order, AuthPrincipal principal, OrderStatus target) {
        boolean authorized = switch (target) {
            case ACCEPTED, READY -> "RESTAURANT".equals(principal.role())
                && order.restaurantId().equals(principal.id());
            case PICKED_UP, DELIVERED -> "RIDER".equals(principal.role())
                && order.riderId() != null && order.riderId().equals(principal.id());
            case CANCELLED -> canCancel(order, principal);
            default -> false;
        };
        if (!authorized) {
            throw forbidden("You are not allowed to make this order status change");
        }
    }

    private boolean canCancel(OrderRow order, AuthPrincipal principal) {
        return switch (principal.role()) {
            case "CUSTOMER" -> order.status() == OrderStatus.PLACED
                && order.customerId().equals(principal.id());
            case "RESTAURANT" -> (order.status() == OrderStatus.PLACED
                || order.status() == OrderStatus.ACCEPTED)
                && order.restaurantId().equals(principal.id());
            case "ADMIN" -> order.status() == OrderStatus.PLACED
                || order.status() == OrderStatus.ACCEPTED
                || order.status() == OrderStatus.READY;
            default -> false;
        };
    }

    private boolean isLegalTransition(OrderStatus from, OrderStatus to) {
        return switch (from) {
            case PLACED -> to == OrderStatus.ACCEPTED || to == OrderStatus.CANCELLED;
            case ACCEPTED -> to == OrderStatus.READY || to == OrderStatus.CANCELLED;
            case READY -> to == OrderStatus.PICKED_UP || to == OrderStatus.CANCELLED;
            case PICKED_UP -> to == OrderStatus.DELIVERED;
            case DELIVERED, CANCELLED -> false;
        };
    }

    private void requireRole(AuthPrincipal principal, String requiredRole) {
        if (!requiredRole.equals(principal.role())) {
            throw forbidden("This operation requires the " + requiredRole + " role");
        }
    }

    private void validateIdempotencyKey(String key) {
        if (key == null || key.isBlank()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, ErrorCode.BAD_REQUEST,
                "Idempotency-Key header is required");
        }
        if (key.length() > 255) {
            throw new ApiException(HttpStatus.BAD_REQUEST, ErrorCode.BAD_REQUEST,
                "Idempotency-Key must be at most 255 characters");
        }
    }

    private int calculateTotal(CreateOrderRequest request) {
        long total = 0;
        try {
            for (CreateOrderRequest.Item item : request.items()) {
                total = Math.addExact(total, Math.multiplyExact((long) item.qty(), item.price()));
            }
        } catch (ArithmeticException ex) {
            throw new ApiException(HttpStatus.BAD_REQUEST, ErrorCode.BAD_REQUEST,
                "Order total exceeds the supported range");
        }
        if (total > Integer.MAX_VALUE) {
            throw new ApiException(HttpStatus.BAD_REQUEST, ErrorCode.BAD_REQUEST,
                "Order total exceeds the supported range");
        }
        return (int) total;
    }

    private String hashBody(CreateOrderRequest request) {
        try {
            byte[] canonicalBody = objectMapper.writeValueAsBytes(request);
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(canonicalBody));
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Could not serialize the validated order request", ex);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 is unavailable", ex);
        }
    }

    private boolean isDeadlock(Throwable error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof DeadlockLoserDataAccessException) {
                return true;
            }
            if (cause instanceof SQLException sql
                && (sql.getErrorCode() == 1213 || "40001".equals(sql.getSQLState()))) {
                return true;
            }
        }
        return false;
    }

    private <T> T executeWithDeadlockRetry(Supplier<T> operation) {
        for (int attempt = 1; attempt <= MAX_DEADLOCK_ATTEMPTS; attempt++) {
            try {
                return operation.get();
            } catch (DataAccessException ex) {
                if (!isDeadlock(ex)) {
                    throw ex;
                }
                if (attempt == MAX_DEADLOCK_ATTEMPTS) {
                    throw databaseBusy();
                }
                pauseBeforeRetry(attempt);
            }
        }
        throw databaseBusy();
    }

    private void pauseBeforeRetry(int attempt) {
        try {
            Thread.sleep(attempt * 25L);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw databaseBusy();
        }
    }

    private ApiException databaseBusy() {
        return new ApiException(HttpStatus.SERVICE_UNAVAILABLE, ErrorCode.DATABASE_BUSY,
            "Database transaction could not complete after limited deadlock retries",
            Map.of("attempts", MAX_DEADLOCK_ATTEMPTS));
    }

    private ApiException notFound(UUID orderId) {
        return new ApiException(HttpStatus.NOT_FOUND, ErrorCode.NOT_FOUND,
            "Order not found", Map.of("order_id", orderId.toString()));
    }

    private ApiException forbidden(String message) {
        return new ApiException(HttpStatus.FORBIDDEN, ErrorCode.FORBIDDEN, message);
    }

    private record OrderRow(UUID id, UUID customerId, UUID restaurantId, UUID riderId,
                            OrderStatus status, String paymentStatus, int total) {}
    private record IdempotencyRow(String bodyHash, UUID id, OrderStatus status, int total) {}
    private record DeliveryPoint(double lat, double lng) {}
}
