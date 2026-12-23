package com.tomato.live.dispatch;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.UUID;

@Component
public class DispatchQueue {

    public static final String QUEUE_KEY = "dispatch:queue";
    private final StringRedisTemplate redis;

    public DispatchQueue(StringRedisTemplate redis) {
        this.redis = redis;
    }

    public void enqueue(UUID orderId) {
        redis.opsForList().rightPush(QUEUE_KEY, orderId.toString());
    }

    public UUID dequeueBlocking(Duration timeout) {
        String raw = redis.opsForList().leftPop(QUEUE_KEY, timeout);
        return raw != null ? UUID.fromString(raw) : null;
    }
}
