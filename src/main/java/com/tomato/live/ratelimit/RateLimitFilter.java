package com.tomato.live.ratelimit;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.live.auth.UserPrincipal;
import com.tomato.live.common.ApiError;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.Map;

@Component
public class RateLimitFilter extends OncePerRequestFilter {

    private final RedisRateLimiter rateLimiter;
    private final ObjectMapper objectMapper;
    private final boolean enabled;
    private final int defaultLimit;
    private final int supportLimit;
    private final int windowSeconds;

    public RateLimitFilter(
            RedisRateLimiter rateLimiter,
            ObjectMapper objectMapper,
            @Value("${tomato.rate-limit.enabled:true}") boolean enabled,
            @Value("${tomato.rate-limit.default-limit:120}") int defaultLimit,
            @Value("${tomato.rate-limit.support-limit:20}") int supportLimit,
            @Value("${tomato.rate-limit.window-seconds:60}") int windowSeconds) {
        this.rateLimiter = rateLimiter;
        this.objectMapper = objectMapper;
        this.enabled = enabled;
        this.defaultLimit = defaultLimit;
        this.supportLimit = supportLimit;
        this.windowSeconds = windowSeconds;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        if (!enabled) return true;
        String path = request.getRequestURI();
        return path.startsWith("/docs")
                ||path.equals("/health")
                || path.startsWith("/swagger-ui")
                || path.startsWith("/v3/api-docs")
                || path.startsWith("/api/eval")
                || path.startsWith("/api/payments/webhook");
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain) throws ServletException, IOException {

        String path = request.getRequestURI();
        boolean isSupportEndpoint = path.startsWith("/api/support/");
        int limit = isSupportEndpoint ? supportLimit : defaultLimit;
        String bucket = isSupportEndpoint ? "support" : "api";

        String identity = resolveIdentity(request);
        String redisKey = "ratelimit:" + bucket + ":" + identity;

        RedisRateLimiter.RateLimitResult result = rateLimiter.check(redisKey, limit, windowSeconds);

        response.setHeader("X-RateLimit-Limit", String.valueOf(result.limit()));
        response.setHeader("X-RateLimit-Remaining", String.valueOf(result.remaining()));

        if (!result.allowed()) {
            response.setStatus(429);
            response.setHeader("Retry-After", String.valueOf(result.retryAfterSeconds()));
            response.setContentType(MediaType.APPLICATION_JSON_VALUE);
            objectMapper.writeValue(
                    response.getOutputStream(),
                    ApiError.of(
                            "RATE_LIMIT_EXCEEDED",
                            "Too many requests. Retry after " + result.retryAfterSeconds() + " seconds.",
                            429,
                            Map.of("retry_after_seconds", String.valueOf(result.retryAfterSeconds()))
                    )
            );
            return;
        }

        filterChain.doFilter(request, response);
    }

    private String resolveIdentity(HttpServletRequest request) {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.getPrincipal() instanceof UserPrincipal principal) {
            return "user:" + principal.userId();
        }
        String forwarded = request.getHeader("X-Forwarded-For");
        String ip = (forwarded != null && !forwarded.isBlank())
                ? forwarded.split(",")[0].trim()
                : request.getRemoteAddr();
        return "ip:" + ip;
    }
}
