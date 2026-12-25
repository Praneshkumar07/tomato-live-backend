package com.tomato.live.dispatch;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.UUID;

@Component
public class DispatchQueue {

    public static final String QUEUE_KEY = "dispatch:queue";
    private static final String QUEUED_PREFIX = "dispatch:queued:";
    private final StringRedisTemplate redis;

    public DispatchQueue(StringRedisTemplate redis) {
        this.redis = redis;
    }

    public void enqueue(UUID orderId) {
        String id = orderId.toString();
        Boolean added = redis.opsForValue().setIfAbsent(QUEUED_PREFIX + id, "1", Duration.ofSeconds(30));
        if (Boolean.TRUE.equals(added)) {
            redis.opsForList().rightPush(QUEUE_KEY, id);
        }
    }

    public UUID dequeueBlocking(Duration timeout) {
        String raw = redis.opsForList().leftPop(QUEUE_KEY, timeout);
        if (raw == null) {
            return null;
        }
        redis.delete(QUEUED_PREFIX + raw);
        return UUID.fromString(raw);
    }
}
