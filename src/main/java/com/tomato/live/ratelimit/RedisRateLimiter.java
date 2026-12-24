package com.tomato.live.ratelimit;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.util.Collections;
import java.util.List;
import java.util.UUID;

@Component
public class RedisRateLimiter {

    // Atomic sliding-window log in Redis: removes stale timestamps, checks limit, records hit
    private static final String SLIDING_WINDOW_LUA = """
            local key = KEYS[1]
            local now = tonumber(ARGV[1])
            local windowMs = tonumber(ARGV[2])
            local limit = tonumber(ARGV[3])
            local member = ARGV[4]

            redis.call('ZREMRANGEBYSCORE', key, 0, now - windowMs)
            local current = redis.call('ZCARD', key)

            if current >= limit then
                local oldest = redis.call('ZRANGE', key, 0, 0, 'WITHSCORES')
                local retryMs = windowMs
                if oldest[2] then
                    retryMs = math.max(1000, windowMs - (now - tonumber(oldest[2])))
                end
                return {0, 0, math.ceil(retryMs / 1000)}
            end

            redis.call('ZADD', key, now, member)
            redis.call('PEXPIRE', key, windowMs)
            return {1, limit - current - 1, 0}
            """;

    private final StringRedisTemplate redis;
    private final DefaultRedisScript<List> script;

    public RedisRateLimiter(StringRedisTemplate redis) {
        this.redis = redis;
        this.script = new DefaultRedisScript<>();
        this.script.setScriptText(SLIDING_WINDOW_LUA);
        this.script.setResultType(List.class);
    }

    public record RateLimitResult(boolean allowed, long limit, long remaining, long retryAfterSeconds) {}

    public RateLimitResult check(String key, int limit, int windowSeconds) {
        long nowMs = System.currentTimeMillis();
        long windowMs = windowSeconds * 1000L;
        String uniqueMember = nowMs + "-" + UUID.randomUUID();

        List<?> raw = redis.execute(
                script,
                Collections.singletonList(key),
                String.valueOf(nowMs),
                String.valueOf(windowMs),
                String.valueOf(limit),
                uniqueMember
        );

        if (raw == null || raw.size() < 3) {
            return new RateLimitResult(true, limit, limit, 0);
        }

        boolean allowed = ((Number) raw.get(0)).longValue() == 1L;
        long remaining = ((Number) raw.get(1)).longValue();
        long retryAfter = ((Number) raw.get(2)).longValue();
        return new RateLimitResult(allowed, limit, remaining, retryAfter);
    }
}
