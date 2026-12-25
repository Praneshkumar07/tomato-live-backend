package com.tomato.live.rider;

import org.springframework.data.geo.*;
import org.springframework.data.redis.connection.RedisGeoCommands;
import org.springframework.data.redis.core.RedisOperations;
import org.springframework.data.redis.core.SessionCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

@Service
public class RiderLocationService {

    public static final String RIDERS_GEO_KEY = "riders:geo";
    private static final String ALIVE_PREFIX = "rider:alive:";
    private static final Duration OFFLINE_TTL = Duration.ofSeconds(60);

    private final StringRedisTemplate redis;

    public RiderLocationService(StringRedisTemplate redis) {
        this.redis = redis;
    }

    /**
     * Stores rider coordinates in Redis GEO and refreshes their 60s online heartbeat.
     * Zero PostgreSQL writes -> scales easily to 5-second pings across hundreds of riders.
     */
//    public void updateLocation(UUID riderId, double lat, double lng) {
//        String id = riderId.toString();
//        // Note: Redis GEO / Spring Point takes (x = longitude, y = latitude)
//        redis.opsForGeo().add(RIDERS_GEO_KEY, new Point(lng, lat), id);
//        redis.opsForValue().set(ALIVE_PREFIX + id, "1", OFFLINE_TTL);
//    }
    public void updateLocation(UUID riderId, double lat, double lng) {
        String id = riderId.toString();
        redis.executePipelined(new SessionCallback<>() {
            @Override
            @SuppressWarnings("unchecked")
            public Object execute(RedisOperations operations) {
                operations.opsForGeo().add(RIDERS_GEO_KEY, new Point(lng, lat), id);
                operations.opsForValue().set(ALIVE_PREFIX + id, "1", OFFLINE_TTL);
                return null;
            }
        });
    }


    public Point getRiderLocation(UUID riderId) {
        List<Point> positions = redis.opsForGeo().position(RIDERS_GEO_KEY, riderId.toString());
        if (positions == null || positions.isEmpty()) {
            return null;
        }
        return positions.getFirst();
    }

    public boolean isOnline(UUID riderId) {
        return Boolean.TRUE.equals(redis.hasKey(ALIVE_PREFIX + riderId));
    }

    /**
     * Returns online rider IDs within radiusKm sorted by nearest distance first.
     */
    public List<UUID> findNearestOnlineRiders(double lat, double lng, double radiusKm, int limit) {
        Circle area = new Circle(new Point(lng, lat), new Distance(radiusKm, Metrics.KILOMETERS));
        RedisGeoCommands.GeoRadiusCommandArgs args = RedisGeoCommands.GeoRadiusCommandArgs
                .newGeoRadiusArgs()
                .sortAscending()
                .limit(limit);

        GeoResults<RedisGeoCommands.GeoLocation<String>> results =
                redis.opsForGeo().radius(RIDERS_GEO_KEY, area, args);

        if (results == null || results.getContent().isEmpty()) {
            return List.of();
        }

        List<String> candidateIds = results.getContent().stream()
                .map(r -> r.getContent().getName())
                .toList();

        // Batch-check which candidates are still online (1 Redis round-trip via MGET)
        List<String> aliveKeys = candidateIds.stream().map(id -> ALIVE_PREFIX + id).toList();
        List<String> aliveValues = redis.opsForValue().multiGet(aliveKeys);

        List<UUID> onlineRiders = new ArrayList<>();
        for (int i = 0; i < candidateIds.size(); i++) {
            if (aliveValues != null && i < aliveValues.size() && aliveValues.get(i) != null) {
                onlineRiders.add(UUID.fromString(candidateIds.get(i)));
            }
        }
        return onlineRiders;
    }
}
