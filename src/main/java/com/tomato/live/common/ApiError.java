package com.tomato.live.common;

import java.time.Instant;
import java.util.Map;

public record ApiError(
        String code,
        String message,
        int status,
        Instant timestamp,
        Map<String, String> details
) {
    public static ApiError of(String code, String message, int status) {
        return new ApiError(code, message, status, Instant.now(), Map.of());
    }

    public static ApiError of(String code, String message, int status, Map<String, String> details) {
        return new ApiError(code, message, status, Instant.now(), details);
    }
}
