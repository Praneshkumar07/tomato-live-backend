package com.tomato.live.support;

import com.tomato.live.auth.UserPrincipal;
import com.tomato.live.dispatch.DispatchOfferEntity;
import com.tomato.live.dispatch.DispatchOfferRepository;
import com.tomato.live.dispatch.OfferStatus;
import com.tomato.live.order.OrderEntity;
import com.tomato.live.order.OrderService;
import com.tomato.live.rider.RiderLocationService;
import com.tomato.live.tracking.TrackingEvent;
import com.tomato.live.tracking.TrackingPublisher;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
public class SupportTools {

    private final OrderService orderService;
    private final TrackingPublisher trackingPublisher;
    private final RiderLocationService locationService;
    private final DispatchOfferRepository offerRepository;
    private final DelayClassifier delayClassifier;

    public SupportTools(
            OrderService orderService,
            TrackingPublisher trackingPublisher,
            RiderLocationService locationService,
            DispatchOfferRepository offerRepository,
            DelayClassifier delayClassifier) {
        this.orderService = orderService;
        this.trackingPublisher = trackingPublisher;
        this.locationService = locationService;
        this.offerRepository = offerRepository;
        this.delayClassifier = delayClassifier;
    }

    public OrderEntity authorizeAndLoadOrder(UserPrincipal actor, UUID orderId) {
        return orderService.getOrder(actor, orderId);
    }

    public Map<String, Object> getOrderDetails(OrderEntity order) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("order_id", order.getId().toString());
        data.put("status", order.getStatus().name());
        data.put("payment_status", order.getPaymentStatus().name());
        data.put("total", order.getTotal());
        data.put("assigned_rider_id", order.getAssignedRiderId() != null ? order.getAssignedRiderId().toString() : null);
        data.put("created_at", order.getCreatedAt().toString());
        data.put("accepted_at", order.getAcceptedAt() != null ? order.getAcceptedAt().toString() : null);
        data.put("ready_at", order.getReadyAt() != null ? order.getReadyAt().toString() : null);
        data.put("picked_up_at", order.getPickedUpAt() != null ? order.getPickedUpAt().toString() : null);
        data.put("delivered_at", order.getDeliveredAt() != null ? order.getDeliveredAt().toString() : null);
        return data;
    }

    public Map<String, Object> getLiveTracking(OrderEntity order) {
        TrackingEvent snapshot = trackingPublisher.buildSnapshot(order, null, null);
        boolean riderOnline = order.getAssignedRiderId() != null
                && locationService.isOnline(order.getAssignedRiderId());

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("status", snapshot.status().name());
        data.put("rider_assigned", order.getAssignedRiderId() != null);
        data.put("rider_online", riderOnline);
        data.put("rider_lat", snapshot.riderLat());
        data.put("rider_lng", snapshot.riderLng());
        data.put("distance_km", snapshot.distanceKm());
        data.put("eta_minutes", snapshot.etaMinutes());
        return data;
    }

    public Map<String, Object> getDispatchHistory(UUID orderId) {
        List<DispatchOfferEntity> offers = offerRepository.findByOrderIdOrderByCreatedAtAsc(orderId);
        long pending = offers.stream().filter(o -> o.getStatus() == OfferStatus.PENDING).count();
        long expired = offers.stream().filter(o -> o.getStatus() == OfferStatus.EXPIRED).count();
        long accepted = offers.stream().filter(o -> o.getStatus() == OfferStatus.ACCEPTED).count();

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("total_offers_sent", offers.size());
        data.put("pending_offers", pending);
        data.put("expired_offers", expired);
        data.put("accepted_offers", accepted);
        return data;
    }

    public SupportDtos.DelayClassification classifyDelay(OrderEntity order) {
        List<DispatchOfferEntity> offers = offerRepository.findByOrderIdOrderByCreatedAtAsc(order.getId());
        boolean riderOnline = order.getAssignedRiderId() != null
                && locationService.isOnline(order.getAssignedRiderId());
        return delayClassifier.classify(order, offers, riderOnline);
    }
}
