package com.tomato.riders.service;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.geo.Circle;
import org.springframework.data.geo.Distance;
import org.springframework.data.geo.GeoResult;
import org.springframework.data.geo.GeoResults;
import org.springframework.data.geo.Metrics;
import org.springframework.data.geo.Point;
import org.springframework.data.redis.connection.RedisGeoCommands;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import com.tomato.tracking.service.TrackingService;

@Service
public class RiderLocationService {
    public static final String GEO_KEY = "riders:geo";
    public static final String LAST_SEEN_KEY = "riders:last_seen";
    private static final long ONLINE_WINDOW_MILLIS = 60_000L;

    private final StringRedisTemplate redis;
    private final TrackingService tracking;
    private final double dispatchRadiusKilometers;

    public RiderLocationService(
        StringRedisTemplate redis,
        TrackingService tracking,
        @Value("${dispatch.radius-km:100}") double dispatchRadiusKilometers) {
        if (!Double.isFinite(dispatchRadiusKilometers) || dispatchRadiusKilometers <= 0) {
            throw new IllegalArgumentException("Dispatch radius must be a positive finite number");
        }
        this.redis = redis;
        this.tracking = tracking;
        this.dispatchRadiusKilometers = dispatchRadiusKilometers;
    }

    public void recordLocation(UUID riderId, double lat, double lng) {
        String member = riderId.toString();
        redis.opsForGeo().add(GEO_KEY, new Point(lng, lat), member);
        redis.opsForZSet().add(LAST_SEEN_KEY, member, System.currentTimeMillis());
        tracking.publishLocation(riderId, lat, lng);
    }

    public List<UUID> nearbyOnlineRiders(double lat, double lng) {
        long now = System.currentTimeMillis();
        double onlineSince = now - ONLINE_WINDOW_MILLIS + 1;
        Set<String> onlineMembers =
            redis.opsForZSet().rangeByScore(LAST_SEEN_KEY, onlineSince, Double.POSITIVE_INFINITY);
        if (onlineMembers == null || onlineMembers.isEmpty()) {
            return List.of();
        }

        GeoResults<RedisGeoCommands.GeoLocation<String>> locations = redis.opsForGeo().radius(
            GEO_KEY,
            new Circle(new Point(lng, lat),
                new Distance(dispatchRadiusKilometers, Metrics.KILOMETERS)),
            RedisGeoCommands.GeoRadiusCommandArgs.newGeoRadiusArgs().sortAscending());
        if (locations == null) {
            return List.of();
        }

        List<UUID> riders = new ArrayList<>();
        for (GeoResult<RedisGeoCommands.GeoLocation<String>> result : locations.getContent()) {
            String member = result.getContent().getName();
            if (onlineMembers.contains(member)) {
                riders.add(UUID.fromString(member));
            }
        }
        return riders;
    }

    public void removeStaleLocations() {
        long staleBefore = System.currentTimeMillis() - ONLINE_WINDOW_MILLIS;
        Set<String> staleMembers =
            redis.opsForZSet().rangeByScore(LAST_SEEN_KEY, 0, staleBefore);
        if (staleMembers == null || staleMembers.isEmpty()) {
            return;
        }

        String[] members = staleMembers.toArray(String[]::new);
        redis.opsForZSet().remove(LAST_SEEN_KEY, (Object[]) members);
        redis.opsForGeo().remove(GEO_KEY, members);
    }
}
