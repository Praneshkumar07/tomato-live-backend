package com.tomato.live.tracking;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.tomato.live.order.OrderStatus;

import java.time.Instant;
import java.util.UUID;

public record TrackingEvent(
        @JsonProperty("order_id") UUID orderId,
        OrderStatus status,
        @JsonProperty("rider_id") UUID riderId,
        @JsonProperty("rider_lat") Double riderLat,
        @JsonProperty("rider_lng") Double riderLng,
        @JsonProperty("distance_km") double distanceKm,
        @JsonProperty("eta_minutes") int etaMinutes,
        Instant timestamp
) {}
