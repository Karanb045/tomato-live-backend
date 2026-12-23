package com.tomato.tracking;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.orders.OrderStatus;
import com.tomato.riders.RiderLocationService;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.HashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import jakarta.annotation.PostConstruct;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.geo.Point;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@Service
public class TrackingService {
    public static final String CHANNEL = "tracking:orders";
    private static final long STALE_MILLIS = 60_000L;
    private static final double EARTH_RADIUS_KM = 6371.0;

    private final JdbcTemplate jdbc;
    private final StringRedisTemplate redis;
    private final ObjectMapper objectMapper;
    private final RedisMessageListenerContainer listeners;
    private final double speedKmh;
    private final int preparationSeconds;
    private final ConcurrentHashMap<UUID, CopyOnWriteArrayList<SseEmitter>> subscribers =
        new ConcurrentHashMap<>();

    public TrackingService(JdbcTemplate jdbc,
                           StringRedisTemplate redis,
                           ObjectMapper objectMapper,
                           RedisMessageListenerContainer listeners,
                           @Value("${tracking.speed-kmh:20}") double speedKmh,
                           @Value("${tracking.preparation-seconds:900}") int preparationSeconds) {
        this.jdbc = jdbc;
        this.redis = redis;
        this.objectMapper = objectMapper;
        this.listeners = listeners;
        this.speedKmh = speedKmh > 0 ? speedKmh : 20.0;
        this.preparationSeconds = preparationSeconds > 0 ? preparationSeconds : 900;
    }

    @PostConstruct
    void subscribeToRedis() {
        listeners.addMessageListener((message, pattern) -> {
            try {
                Map<?, ?> envelope = objectMapper.readValue(message.getBody(), Map.class);
                UUID orderId = UUID.fromString(String.valueOf(envelope.get("order_id")));
                String event = String.valueOf(envelope.get("event"));
                Object payload = envelope.get("payload");
                CopyOnWriteArrayList<SseEmitter> emitterList = subscribers.get(orderId);
                if (emitterList == null) {
                    return;
                }
                for (SseEmitter emitter : emitterList) {
                    try {
                        emitter.send(SseEmitter.event().name(event).data(payload));
                    } catch (Exception ex) {
                        removeEmitter(orderId, emitter);
                    }
                }
            } catch (Exception ignored) {
                // Redis pub/sub is best-effort; malformed cross-instance data must not affect subscribers.
            }
        }, new ChannelTopic(CHANNEL));
    }

    public boolean isCustomerOwner(UUID orderId, UUID customerId) {
        Integer count = jdbc.queryForObject(
            "SELECT COUNT(*) FROM orders WHERE id = ? AND customer_id = ?",
            Integer.class, orderId.toString(), customerId.toString());
        return count != null && count == 1;
    }

    public int subscriberCount(UUID orderId) {
        CopyOnWriteArrayList<SseEmitter> emitterList = subscribers.get(orderId);
        return emitterList == null ? 0 : emitterList.size();
    }

    public SseEmitter subscribe(UUID orderId) {
        SseEmitter emitter = new TrackingEmitter(orderId, 0L);
        CopyOnWriteArrayList<SseEmitter> emitterList =
            subscribers.computeIfAbsent(orderId, key -> new CopyOnWriteArrayList<>());
        emitterList.add(emitter);
        emitter.onCompletion(() -> removeEmitter(orderId, emitter));
        emitter.onTimeout(() -> removeEmitter(orderId, emitter));
        emitter.onError(error -> removeEmitter(orderId, emitter));

        try {
            Map<String, Object> snapshot = snapshot(orderId);
            emitter.send(SseEmitter.event().name("snapshot").data(snapshot));
        } catch (Exception ex) {
            removeEmitter(orderId, emitter);
            emitter.completeWithError(ex);
        }
        return emitter;
    }

    public Map<String, Object> snapshot(UUID orderId) {
        List<OrderSnapshotRow> rows = jdbc.query(
            "SELECT o.status, o.rider_id, o.delivery_lat, o.delivery_lng, " +
                "r.lat AS restaurant_lat, r.lng AS restaurant_lng " +
                "FROM orders o JOIN restaurant r ON r.id = o.restaurant_id WHERE o.id = ?",
            (rs, rowNum) -> new OrderSnapshotRow(
                rs.getString("rider_id") == null ? null : UUID.fromString(rs.getString("rider_id")),
                OrderStatus.valueOf(rs.getString("status")),
                rs.getDouble("delivery_lat"), rs.getDouble("delivery_lng"),
                rs.getDouble("restaurant_lat"), rs.getDouble("restaurant_lng")),
            orderId.toString());
        if (rows.isEmpty()) {
            throw new com.tomato.common.ApiException(
                org.springframework.http.HttpStatus.NOT_FOUND,
                com.tomato.common.ErrorCode.NOT_FOUND,
                "Order not found",
                Map.of("order_id", orderId.toString()));
        }

        OrderSnapshotRow row = rows.getFirst();
        Map<String, Object> location = riderLocation(row.riderId());
        EtaResult eta = calculateEta(orderId, row);
        Map<String, Object> etaPayload = new HashMap<>();
        etaPayload.put("eta_seconds", eta.etaSeconds());
        etaPayload.put("reason", eta.reason());
        Map<String, Object> snapshot = new HashMap<>();
        snapshot.put("order_id", orderId.toString());
        snapshot.put("status", row.status().name());
        snapshot.put("location", location);
        snapshot.put("eta", etaPayload);
        return snapshot;
    }

    public void publishStatus(UUID orderId, OrderStatus status) {
        publish(orderId, "status", Map.of("order_id", orderId.toString(), "status", status.name()));
        publish(orderId, "eta", calculateEta(orderId, loadOrder(orderId)).asMap(orderId));
    }

    public void publishLocation(UUID riderId, double lat, double lng) {
        List<UUID> orderIds = jdbc.query(
            "SELECT id FROM orders WHERE rider_id = ? AND status IN ('READY', 'PICKED_UP')",
            (rs, rowNum) -> UUID.fromString(rs.getString("id")),
            riderId.toString());
        for (UUID orderId : orderIds) {
            publish(orderId, "location",
                Map.of("order_id", orderId.toString(), "lat", lat, "lng", lng,
                    "last_seen_at", Instant.now().toString()));
            publish(orderId, "eta", calculateEta(orderId, loadOrder(orderId)).asMap(orderId));
        }
    }

    /** Publish the rider and ETA state after dispatch assigns a rider. */
    public void publishOrderUpdate(UUID orderId) {
        OrderSnapshotRow row = loadOrder(orderId);
        if (row == null) {
            return;
        }
        Map<String, Object> location = riderLocation(row.riderId());
        if (Boolean.TRUE.equals(location.get("fresh"))) {
            publish(orderId, "location", Map.of(
                "order_id", orderId.toString(),
                "lat", location.get("lat"),
                "lng", location.get("lng"),
                "last_seen_at", location.get("last_seen_at")));
        }
        publish(orderId, "eta", calculateEta(orderId, row).asMap(orderId));
    }

    @Scheduled(fixedDelayString = "#{${tracking.heartbeat-seconds:15} * 1000}")
    public void heartbeat() {
        for (Map.Entry<UUID, CopyOnWriteArrayList<SseEmitter>> entry : subscribers.entrySet()) {
            for (SseEmitter emitter : entry.getValue()) {
                try {
                    emitter.send(SseEmitter.event().comment("heartbeat"));
                } catch (Exception ex) {
                    removeEmitter(entry.getKey(), emitter);
                }
            }
        }
    }

    private void removeEmitter(UUID orderId, SseEmitter emitter) {
        CopyOnWriteArrayList<SseEmitter> emitterList = subscribers.get(orderId);
        if (emitterList == null) {
            return;
        }
        emitterList.remove(emitter);
        if (emitterList.isEmpty()) {
            subscribers.remove(orderId, emitterList);
        }
    }

    private final class TrackingEmitter extends SseEmitter {
        private final UUID orderId;

        private TrackingEmitter(UUID orderId, long timeout) {
            super(timeout);
            this.orderId = orderId;
        }

        @Override
        public void complete() {
            try {
                super.complete();
            } finally {
                removeEmitter(orderId, this);
            }
        }

        @Override
        public void completeWithError(Throwable error) {
            try {
                super.completeWithError(error);
            } finally {
                removeEmitter(orderId, this);
            }
        }
    }

    private void publish(UUID orderId, String event, Map<String, Object> payload) {
        try {
            Map<String, Object> envelope = Map.of(
                "order_id", orderId.toString(), "event", event, "payload", payload);
            redis.convertAndSend(CHANNEL, objectMapper.writeValueAsString(envelope));
        } catch (JsonProcessingException ignored) {
            // This is an internal serialization path with validated values.
        }
    }

    private OrderSnapshotRow loadOrder(UUID orderId) {
        List<OrderSnapshotRow> rows = jdbc.query(
            "SELECT o.status, o.rider_id, o.delivery_lat, o.delivery_lng, " +
                "r.lat AS restaurant_lat, r.lng AS restaurant_lng " +
                "FROM orders o JOIN restaurant r ON r.id = o.restaurant_id WHERE o.id = ?",
            (rs, rowNum) -> new OrderSnapshotRow(
                rs.getString("rider_id") == null ? null : UUID.fromString(rs.getString("rider_id")),
                OrderStatus.valueOf(rs.getString("status")),
                rs.getDouble("delivery_lat"), rs.getDouble("delivery_lng"),
                rs.getDouble("restaurant_lat"), rs.getDouble("restaurant_lng")),
            orderId.toString());
        if (rows.isEmpty()) {
            return null;
        }
        return rows.getFirst();
    }

    private EtaResult calculateEta(UUID orderId, OrderSnapshotRow row) {
        if (row == null) {
            return new EtaResult(null, "NO_RIDER_ASSIGNED");
        }
        if (row.riderId() == null) {
            return new EtaResult(null, "NO_RIDER_ASSIGNED");
        }

        Map<String, Object> location = riderLocation(row.riderId());
        if (Boolean.FALSE.equals(location.get("fresh"))) {
            return new EtaResult(null, "RIDER_LOCATION_STALE");
        }
        double riderLat = (double) location.get("lat");
        double riderLng = (double) location.get("lng");

        double destinationLat;
        double destinationLng;
        int extraSeconds = 0;
        if (row.status() == OrderStatus.PICKED_UP
            || row.status() == OrderStatus.DELIVERED) {
            destinationLat = row.deliveryLat();
            destinationLng = row.deliveryLng();
        } else {
            double riderToRestaurantKm = haversine(riderLat, riderLng,
                row.restaurantLat(), row.restaurantLng()) * 1.3;
            double restaurantToCustomerKm = haversine(row.restaurantLat(), row.restaurantLng(),
                row.deliveryLat(), row.deliveryLng()) * 1.3;
            int riderToRestaurantSeconds = secondsForDistance(riderToRestaurantKm);
            int restaurantToCustomerSeconds = secondsForDistance(restaurantToCustomerKm);
            extraSeconds = restaurantToCustomerSeconds;

            List<Timestamp> prepTimes = jdbc.query(
                "SELECT created_at FROM order_events WHERE order_id = ? " +
                    "AND JSON_UNQUOTE(JSON_EXTRACT(data, '$.to')) = 'ACCEPTED' " +
                    "ORDER BY created_at ASC LIMIT 1",
                (rs, rowNum) -> rs.getTimestamp("created_at"),
                orderId.toString());
            int remainingPreparation = preparationSeconds;
            if (!prepTimes.isEmpty()) {
                long elapsed = (System.currentTimeMillis()
                    - prepTimes.getFirst().getTime()) / 1000L;
                remainingPreparation = (int) Math.max(0, preparationSeconds - elapsed);
            }
            int eta = Math.max(remainingPreparation, riderToRestaurantSeconds) + extraSeconds;
            return new EtaResult(eta, null);
        }

        double riderToCustomerKm = haversine(riderLat, riderLng,
            destinationLat, destinationLng) * 1.3;
        return new EtaResult(secondsForDistance(riderToCustomerKm), null);
    }

    private Map<String, Object> riderLocation(UUID riderId) {
        if (riderId == null) {
            return Map.of("fresh", false);
        }
        String member = riderId.toString();
        Double seen = redis.opsForZSet().score(RiderLocationService.LAST_SEEN_KEY, member);
        List<Point> positions = redis.opsForGeo().position(RiderLocationService.GEO_KEY, member);
        if (seen == null || positions == null || positions.isEmpty()
            || System.currentTimeMillis() - seen.longValue() > STALE_MILLIS) {
            return Map.of("fresh", false);
        }
        Point point = positions.getFirst();
        return Map.of("fresh", true, "lat", point.getY(), "lng", point.getX(),
            "last_seen_at", Instant.ofEpochMilli(seen.longValue()).toString());
    }

    private int secondsForDistance(double kilometers) {
        return (int) Math.ceil(kilometers / speedKmh * 3600.0);
    }

    private double haversine(double lat1, double lng1, double lat2, double lng2) {
        double dLat = Math.toRadians(lat2 - lat1);
        double dLng = Math.toRadians(lng2 - lng1);
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
            + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2))
            * Math.sin(dLng / 2) * Math.sin(dLng / 2);
        return 2 * EARTH_RADIUS_KM * Math.asin(Math.sqrt(a));
    }

    private record OrderSnapshotRow(UUID riderId,
                                    OrderStatus status,
                                    double deliveryLat,
                                    double deliveryLng,
                                    double restaurantLat,
                                    double restaurantLng) {
    }

    private record EtaResult(Integer etaSeconds, String reason) {
        private Map<String, Object> asMap(UUID orderId) {
            Map<String, Object> result = new HashMap<>();
            result.put("order_id", orderId.toString());
            result.put("eta_seconds", etaSeconds);
            result.put("reason", reason);
            return result;
        }
    }
}
