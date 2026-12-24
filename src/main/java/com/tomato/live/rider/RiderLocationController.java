package com.tomato.live.rider;

import com.tomato.live.auth.Role;
import com.tomato.live.auth.UserPrincipal;
import com.tomato.live.common.ApiException;
import com.tomato.live.tracking.TrackingPublisher;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotNull;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/riders")
public class RiderLocationController {

    private final RiderLocationService locationService;
    private final TrackingPublisher trackingPublisher;

    public RiderLocationController(RiderLocationService locationService,TrackingPublisher trackingPublisher) {
        this.locationService = locationService;
        this.trackingPublisher=trackingPublisher;
    }

    public record LocationPingRequest(
            @NotNull @DecimalMin("-90.0") @DecimalMax("90.0") Double lat,
            @NotNull @DecimalMin("-180.0") @DecimalMax("180.0") Double lng
    ) {}

    @PostMapping("/{id}/location")
    public Map<String, Object> updateLocation(
            @AuthenticationPrincipal UserPrincipal actor,
            @PathVariable UUID id,
            @Valid @RequestBody LocationPingRequest req) {

        if (actor.role() != Role.ADMIN && !(actor.role() == Role.RIDER && actor.userId().equals(id))) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Riders can only update their own location");
        }

        locationService.updateLocation(id, req.lat(), req.lng());

        // TODO (Day 3): Publish live location + ETA to Redis Pub/Sub for this rider's active orders

        return Map.of("status", "ok", "rider_id", id);
    }
}
