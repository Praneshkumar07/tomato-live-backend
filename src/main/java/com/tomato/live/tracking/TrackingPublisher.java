package com.tomato.live.tracking;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.live.eval.UserEntity;
import com.tomato.live.eval.UserRepository;
import com.tomato.live.order.OrderEntity;
import com.tomato.live.order.OrderRepository;
import com.tomato.live.order.OrderStatus;
import com.tomato.live.rider.RiderLocationService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.geo.Point;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.*;
import java.util.UUID;

@Service
public class TrackingPublisher {

    public static final String CHANNEL_PREFIX = "order:track:";
    private static final Logger log = LoggerFactory.getLogger(TrackingPublisher.class);
    private static final List<OrderStatus> ACTIVE_TRACKING_STATUSES =
            List.of(OrderStatus.READY, OrderStatus.PICKED_UP);

    private final StringRedisTemplate redis;
    private final ObjectMapper objectMapper;
    private final OrderRepository orderRepository;
    private final UserRepository userRepository;
    private final RiderLocationService locationService;
    private final EtaCalculator etaCalculator;

    public TrackingPublisher(
            StringRedisTemplate redis,
            ObjectMapper objectMapper,
            OrderRepository orderRepository,
            UserRepository userRepository,
            RiderLocationService locationService,
            EtaCalculator etaCalculator) {
        this.redis = redis;
        this.objectMapper = objectMapper;
        this.orderRepository = orderRepository;
        this.userRepository = userRepository;
        this.locationService = locationService;
        this.etaCalculator = etaCalculator;
    }

    public TrackingEvent buildSnapshot(OrderEntity order, Double overrideLat, Double overrideLng) {
        UserEntity restaurant = userRepository.findById(order.getRestaurantId()).orElse(null);
        double restLat = (restaurant != null && restaurant.getLat() != null) ? restaurant.getLat() : order.getDeliveryLat();
        double restLng = (restaurant != null && restaurant.getLng() != null) ? restaurant.getLng() : order.getDeliveryLng();

        Double riderLat = overrideLat;
        Double riderLng = overrideLng;

        if (riderLat == null && order.getAssignedRiderId() != null) {
            Point p = locationService.getRiderLocation(order.getAssignedRiderId());
            if (p != null) {
                riderLng = p.getX(); // Point.x = longitude
                riderLat = p.getY(); // Point.y = latitude
            }
        }

        EtaCalculator.EtaResult eta = etaCalculator.calculate(
                order.getStatus(),
                riderLat, riderLng,
                restLat, restLng,
                order.getDeliveryLat(), order.getDeliveryLng()
        );

        return new TrackingEvent(
                order.getId(),
                order.getStatus(),
                order.getAssignedRiderId(),
                riderLat,
                riderLng,
                eta.distanceKm(),
                eta.etaMinutes(),
                Instant.now()
        );
    }

    public void publishOrderUpdate(OrderEntity order) {
        TrackingEvent event = buildSnapshot(order, null, null);
        publish(order.getId(), event);
    }

    /**
     * Called on every 5-second rider location ping.
     * Fans out updated coordinates + recalculated ETA only to the rider's active orders.
     */
//    public void publishRiderLocationUpdate(UUID riderId, double lat, double lng) {
//        List<OrderEntity> activeOrders = orderRepository.findByAssignedRiderIdAndStatusIn(
//                riderId, ACTIVE_TRACKING_STATUSES);
//
//        for (OrderEntity order : activeOrders) {
//            TrackingEvent event = buildSnapshot(order, lat, lng);
//            publish(order.getId(), event);
//        }
//    }
    private static final String RIDER_ACTIVE_ORDERS_PREFIX = "rider:active_orders:";

    public void registerActiveOrder(UUID riderId, UUID orderId) {
        redis.opsForSet().add(RIDER_ACTIVE_ORDERS_PREFIX + riderId, orderId.toString());
    }

    public void unregisterActiveOrder(UUID riderId, UUID orderId) {
        redis.opsForSet().remove(RIDER_ACTIVE_ORDERS_PREFIX + riderId, orderId.toString());
    }

    public void publishRiderLocationUpdate(UUID riderId, double lat, double lng) {
        Set<String> activeOrderIds = redis.opsForSet().members(RIDER_ACTIVE_ORDERS_PREFIX + riderId);
        if (activeOrderIds == null || activeOrderIds.isEmpty()) {
            return; // Zero PostgreSQL queries for idle riders
        }

        List<UUID> ids = activeOrderIds.stream().map(UUID::fromString).toList();
        List<OrderEntity> activeOrders = orderRepository.findAllById(ids);

        for (OrderEntity order : activeOrders) {
            if (ACTIVE_TRACKING_STATUSES.contains(order.getStatus())) {
                publish(order.getId(), buildSnapshot(order, lat, lng));
            } else {
                unregisterActiveOrder(riderId, order.getId());
            }
        }
    }


    private void publish(UUID orderId, TrackingEvent event) {
        try {
            String json = objectMapper.writeValueAsString(event);
            redis.convertAndSend(CHANNEL_PREFIX + orderId, json);
        } catch (Exception ex) {
            log.error("Failed to publish tracking event for order {}", orderId, ex);
        }
    }
}
