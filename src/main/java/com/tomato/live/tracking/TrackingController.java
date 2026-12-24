package com.tomato.live.tracking;

import com.tomato.live.auth.UserPrincipal;
import com.tomato.live.order.OrderEntity;
import com.tomato.live.order.OrderService;
import org.springframework.http.MediaType;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.UUID;

@RestController
@RequestMapping("/api/orders")
public class TrackingController {

    private final OrderService orderService;
    private final TrackingPublisher trackingPublisher;
    private final TrackingRegistry trackingRegistry;

    public TrackingController(
            OrderService orderService,
            TrackingPublisher trackingPublisher,
            TrackingRegistry trackingRegistry) {
        this.orderService = orderService;
        this.trackingPublisher = trackingPublisher;
        this.trackingRegistry = trackingRegistry;
    }

    @GetMapping(value = "/{id}/track", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter trackOrder(
            @AuthenticationPrincipal UserPrincipal actor,
            @PathVariable UUID id) {
        OrderEntity order = orderService.getOrder(actor, id);
        TrackingEvent snapshot = trackingPublisher.buildSnapshot(order, null, null);
        return trackingRegistry.register(order.getId(), snapshot);
    }
}
