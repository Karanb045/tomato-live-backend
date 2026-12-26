package com.tomato.payments.service;
import com.tomato.payments.dto.PaymentWebhookResponse;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.shared.api.ApiException;
import com.tomato.shared.api.ErrorCode;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.SQLException;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DeadlockLoserDataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class PaymentWebhookService {
    private static final long MAX_TIMESTAMP_DRIFT_SECONDS = 5 * 60;
    private static final int MAX_DEADLOCK_ATTEMPTS = 3;
    private static final Pattern SIGNATURE_PATTERN =
        Pattern.compile("^t=([0-9]{1,12}),v1=([0-9a-fA-F]{64})$");

    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;
    private final TransactionTemplate transactions;
    private final byte[] secret;

    public PaymentWebhookService(
        JdbcTemplate jdbc,
        ObjectMapper objectMapper,
        PlatformTransactionManager transactionManager,
        @Value("${payment.webhook.secret}") String secret) {
        if (secret == null || secret.isBlank()) {
            throw new IllegalStateException("PAYMENT_WEBHOOK_SECRET must be set and non-blank");
        }
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
        this.transactions = new TransactionTemplate(transactionManager);
        this.secret = secret.getBytes(StandardCharsets.UTF_8);
    }

    public PaymentWebhookResponse process(String signature, byte[] rawBody) {
        String timestamp = verifySignature(signature, rawBody);
        PaymentEvent event = parseEvent(rawBody);

        try {
            return executeWithDeadlockRetry(() ->
                transactions.execute(status -> applyEvent(event)));
        } catch (DuplicateKeyException ex) {
            throw new ApiException(HttpStatus.CONFLICT, ErrorCode.PAYMENT_EVENT_REPLAY,
                "Payment event has already been processed");
        }
    }

    private String verifySignature(String signature, byte[] rawBody) {
        if (signature == null) {
            throw invalidSignature();
        }

        Matcher matcher = SIGNATURE_PATTERN.matcher(signature);
        if (!matcher.matches()) {
            throw invalidSignature();
        }

        String timestamp = matcher.group(1);
        long timestampSeconds;
        try {
            timestampSeconds = Long.parseLong(timestamp);
        } catch (NumberFormatException ex) {
            throw invalidSignature();
        }
        long now = System.currentTimeMillis() / 1000;
        if (timestampSeconds < now - MAX_TIMESTAMP_DRIFT_SECONDS
            || timestampSeconds > now + MAX_TIMESTAMP_DRIFT_SECONDS) {
            throw invalidSignature();
        }

        byte[] expected = calculateSignature(timestamp, rawBody);
        byte[] provided = HexFormat.of().parseHex(matcher.group(2));
        if (!MessageDigest.isEqual(expected, provided)) {
            throw invalidSignature();
        }
        return timestamp;
    }

    private byte[] calculateSignature(String timestamp, byte[] rawBody) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret, "HmacSHA256"));
            mac.update(timestamp.getBytes(StandardCharsets.US_ASCII));
            mac.update((byte) '.');
            return mac.doFinal(rawBody);
        } catch (NoSuchAlgorithmException | InvalidKeyException ex) {
            throw new IllegalStateException("HMAC-SHA256 is unavailable", ex);
        }
    }

    private PaymentEvent parseEvent(byte[] rawBody) {
        JsonNode root;
        try {
            root = objectMapper.readTree(rawBody);
        } catch (IOException ex) {
            throw badRequest("Webhook body must be valid JSON");
        }

        JsonNode id = root == null ? null : root.get("id");
        JsonNode type = root == null ? null : root.get("type");
        JsonNode data = root == null ? null : root.get("data");
        JsonNode orderId = data == null ? null : data.get("order_id");
        JsonNode amount = data == null ? null : data.get("amount");
        if (id == null || !id.isTextual() || id.asText().isBlank() || id.asText().length() > 255
            || type == null || !type.isTextual() || !"payment.succeeded".equals(type.asText())
            || orderId == null || !orderId.isTextual()
            || amount == null || !amount.isIntegralNumber() || !amount.canConvertToInt()) {
            throw badRequest("Webhook body does not match the payment.succeeded event contract");
        }

        UUID parsedOrderId;
        try {
            parsedOrderId = UUID.fromString(orderId.asText());
        } catch (IllegalArgumentException ex) {
            throw badRequest("Webhook order_id must be a UUID");
        }
        if (!parsedOrderId.toString().equalsIgnoreCase(orderId.asText())) {
            throw badRequest("Webhook order_id must be a canonical UUID");
        }
        return new PaymentEvent(id.asText(), parsedOrderId, amount.intValue());
    }

    private PaymentWebhookResponse applyEvent(PaymentEvent event) {
        List<OrderRow> orders = jdbc.query(
            "SELECT status, total FROM orders WHERE id = ? FOR UPDATE",
            (rs, rowNum) -> new OrderRow(rs.getString("status"), rs.getInt("total")),
            event.orderId().toString());
        if (orders.isEmpty()) {
            throw new ApiException(HttpStatus.NOT_FOUND, ErrorCode.NOT_FOUND, "Order not found");
        }

        OrderRow order = orders.getFirst();
        if (event.amount() != order.total()) {
            throw new ApiException(HttpStatus.CONFLICT, ErrorCode.PAYMENT_AMOUNT_MISMATCH,
                "Payment amount does not match the order total",
                Map.of("expected_amount", order.total(), "received_amount", event.amount()));
        }

        boolean refundRequired = "CANCELLED".equals(order.status());
        jdbc.update(
            "INSERT INTO payment_event(id, event_id, order_id, amount, outcome) " +
                "VALUES (?, ?, ?, ?, ?)",
            UUID.randomUUID().toString(), event.id(), event.orderId().toString(), event.amount(),
            refundRequired ? "REFUND_REQUIRED" : "APPLIED");
        jdbc.update(
            "UPDATE orders SET payment_status = 'PAID', updated_at = CURRENT_TIMESTAMP(6) WHERE id = ?",
            event.orderId().toString());
        return new PaymentWebhookResponse(refundRequired ? "REFUND_REQUIRED" : "APPLIED");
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

    private void pauseBeforeRetry(int attempt) {
        try {
            Thread.sleep(attempt * 25L);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw databaseBusy();
        }
    }

    private ApiException invalidSignature() {
        return new ApiException(HttpStatus.UNAUTHORIZED, ErrorCode.WEBHOOK_INVALID_SIGNATURE,
            "Webhook signature is missing, invalid, or outside the allowed timestamp window");
    }

    private ApiException badRequest(String message) {
        return new ApiException(HttpStatus.BAD_REQUEST, ErrorCode.BAD_REQUEST, message);
    }

    private ApiException databaseBusy() {
        return new ApiException(HttpStatus.SERVICE_UNAVAILABLE, ErrorCode.DATABASE_BUSY,
            "Payment webhook transaction could not complete after limited deadlock retries",
            Map.of("attempts", MAX_DEADLOCK_ATTEMPTS));
    }

    private record PaymentEvent(String id, UUID orderId, int amount) {}
    private record OrderRow(String status, int total) {}
}
