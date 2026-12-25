package com.tomato.live.dispatch;

import com.tomato.live.auth.Role;
import com.tomato.live.auth.UserPrincipal;
import com.tomato.live.common.ApiException;
import com.tomato.live.eval.RiderEntity;
import com.tomato.live.eval.RiderRepository;
import com.tomato.live.eval.UserEntity;
import com.tomato.live.eval.UserRepository;
import com.tomato.live.order.OrderEntity;
import com.tomato.live.order.OrderRepository;
import com.tomato.live.order.OrderStatus;
import com.tomato.live.rider.RiderLocationService;
import com.tomato.live.tracking.TrackingPublisher;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

@Service
public class DispatchService {

    private static final Logger log = LoggerFactory.getLogger(DispatchService.class);
    private static final Duration OFFER_TTL = Duration.ofSeconds(30);
    private static final double[] SEARCH_RADII_KM = {5.0, 25.0};

    private final DispatchOfferRepository offerRepository;
    private final OrderRepository orderRepository;
    private final RiderRepository riderRepository;
    private final UserRepository userRepository;
    private final RiderLocationService locationService;
    private final DispatchQueue dispatchQueue;
    private final TrackingPublisher trackingPublisher;

    public DispatchService(
            DispatchOfferRepository offerRepository,
            OrderRepository orderRepository,
            RiderRepository riderRepository,
            UserRepository userRepository,
            RiderLocationService locationService,
            DispatchQueue dispatchQueue, TrackingPublisher trackingPublisher) {
        this.offerRepository = offerRepository;
        this.orderRepository = orderRepository;
        this.riderRepository = riderRepository;
        this.userRepository = userRepository;
        this.locationService = locationService;
        this.dispatchQueue = dispatchQueue;
        this.trackingPublisher=trackingPublisher;
    }

    /**
     * Runs ONLY inside the async DispatchWorker thread — never inside an HTTP request.
     */
    @Transactional
    public void dispatchOrder(UUID orderId) {
        // Lock the order row so parallel queue messages never create two active offers for the same order
        OrderEntity order = orderRepository.findByIdForUpdate(orderId).orElse(null);
        if (order == null || order.getStatus() != OrderStatus.READY || order.getAssignedRiderId() != null) {
            return;
        }

        Instant now = Instant.now();
        if (offerRepository.hasActivePendingOffer(orderId, OfferStatus.PENDING, now)) {
            return;
        }

        UserEntity restaurant = userRepository.findById(order.getRestaurantId()).orElse(null);
        double pickupLat = (restaurant != null && restaurant.getLat() != null) ? restaurant.getLat() : order.getDeliveryLat();
        double pickupLng = (restaurant != null && restaurant.getLng() != null) ? restaurant.getLng() : order.getDeliveryLng();

        Set<UUID> alreadyTriedRiders = offerRepository.findTriedRiderIdsByOrderId(orderId);

        for (double radiusKm : SEARCH_RADII_KM) {
            List<UUID> nearestRiders = locationService.findNearestOnlineRiders(pickupLat, pickupLng, radiusKm, 50);
            List<UUID> candidates = nearestRiders.stream()
                    .filter(id -> !alreadyTriedRiders.contains(id))
                    .toList();
            if (candidates.isEmpty()) {
                continue;
            }

            // Use RiderEntity::getUserId if your RiderEntity primary-key getter is named getUserId
            Map<UUID, RiderEntity> riderMap = riderRepository.findAllById(candidates).stream()
                    .collect(Collectors.toMap(RiderEntity::getUserId, r -> r));

            for (UUID riderId : candidates) {
                RiderEntity rider = riderMap.get(riderId);
                if (rider == null || rider.getActiveOrdersCount() >= rider.getCapacity()) {
                    continue;
                }

                long pendingOffers = offerRepository.countActivePendingOffersForRider(riderId, OfferStatus.PENDING, now);
                if (rider.getActiveOrdersCount() + pendingOffers >= rider.getCapacity()) {
                    continue;
                }

                try {
                    DispatchOfferEntity offer = new DispatchOfferEntity(
                            UUID.randomUUID(),
                            orderId,
                            riderId,
                            now.plus(OFFER_TTL)
                    );
                    offerRepository.saveAndFlush(offer);
                    log.info("Offered order {} to rider {} (expires in 30s)", orderId, riderId);
                    return;
                } catch (DataIntegrityViolationException ignored) {
                    // Rider was already offered this order concurrently; try next nearest rider
                }
            }
        }


        log.debug("No eligible online rider available right now for order {}; sweeper will retry", orderId);
    }

    @Transactional(readOnly = true)
    public List<DispatchOfferEntity> getPendingOffers(UserPrincipal actor, UUID riderId) {
        if (actor.role() != Role.ADMIN && !(actor.role() == Role.RIDER && actor.userId().equals(riderId))) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Riders can only view their own offers");
        }
        return offerRepository.findActiveOffersForRider(riderId, OfferStatus.PENDING, Instant.now());
    }

    /**
     * Concurrency-safe offer acceptance.
     * Strict lock order: dispatch_offers -> orders -> riders (prevents deadlocks).
     * noRollbackFor = ApiException ensures EXPIRED status updates persist when rejecting late accepts.
     */
    @Transactional(noRollbackFor = ApiException.class)
    public DispatchOfferEntity acceptOffer(UserPrincipal actor, UUID riderId, UUID offerId) {
        if (actor.role() != Role.ADMIN && !(actor.role() == Role.RIDER && actor.userId().equals(riderId))) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Riders can only accept their own offers");
        }

        // 1. Lock the OFFER row first
        DispatchOfferEntity offer = offerRepository.findByIdForUpdate(offerId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "OFFER_NOT_FOUND", "Offer not found"));

        if (!offer.getRiderId().equals(riderId)) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Offer does not belong to this rider");
        }

        if (offer.getStatus() != OfferStatus.PENDING) {
            throw new ApiException(HttpStatus.CONFLICT, "OFFER_NOT_PENDING", "Offer is already " + offer.getStatus());
        }

        // Late acceptance guard: reject even if the 1-second sweeper hasn't run yet
        if (!offer.getExpiresAt().isAfter(Instant.now())) {
            offer.setStatus(OfferStatus.EXPIRED);
            offerRepository.save(offer);
            dispatchQueue.enqueue(offer.getOrderId());
            throw new ApiException(HttpStatus.CONFLICT, "OFFER_EXPIRED", "Offer expired after 30 seconds");
        }

        // 2. Lock the ORDER row second
        OrderEntity order = orderRepository.findByIdForUpdate(offer.getOrderId())
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "ORDER_NOT_FOUND", "Order not found"));

        if (order.getAssignedRiderId() != null) {
            offer.setStatus(OfferStatus.CANCELLED);
            offerRepository.save(offer);
            throw new ApiException(HttpStatus.CONFLICT, "ORDER_ALREADY_ASSIGNED", "Order already assigned to another rider");
        }

        if (order.getStatus() != OrderStatus.READY) {
            offer.setStatus(OfferStatus.CANCELLED);
            offerRepository.save(offer);
            throw new ApiException(HttpStatus.CONFLICT, "ORDER_NOT_READY", "Order is no longer READY");
        }

        // 3. Lock the RIDER row third
        RiderEntity rider = riderRepository.findByIdForUpdate(riderId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "RIDER_NOT_FOUND", "Rider not found"));

        if (rider.getActiveOrdersCount() >= rider.getCapacity()) {
            throw new ApiException(HttpStatus.CONFLICT, "RIDER_AT_CAPACITY", "Rider has reached maximum carry capacity");
        }

        // 4. Atomic assignment across all three tables
        offer.setStatus(OfferStatus.ACCEPTED);
        order.setAssignedRiderId(riderId);
        rider.incrementActiveOrders();

        offerRepository.save(offer);
        orderRepository.save(order);
        riderRepository.save(rider);

        // TODO (Day 3): Publish RIDER_ASSIGNED event to Redis Pub/Sub for live SSE tracking

//        OrderEntity assignedOrder = order;
//        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
//            @Override
//            public void afterCommit() {
//                trackingPublisher.publishOrderUpdate(assignedOrder);
//            }
//        });
        OrderEntity assignedOrder = order;
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                trackingPublisher.registerActiveOrder(riderId, assignedOrder.getId());
                trackingPublisher.publishOrderUpdate(assignedOrder);
            }
        });


        return offer;
    }

    /**
     * Sweeps expired offers every second and re-queues unassigned READY orders.
     */
    @Transactional
    public void sweepExpiredAndRetry() {
        Instant now = Instant.now();

        List<DispatchOfferEntity> expired = offerRepository.findExpiredOffers(OfferStatus.PENDING, now);
        for (DispatchOfferEntity offer : expired) {
            offer.setStatus(OfferStatus.EXPIRED);
            offerRepository.save(offer);
            dispatchQueue.enqueue(offer.getOrderId());
            log.info("Offer {} expired; re-enqueued order {}", offer.getId(), offer.getOrderId());
        }

        Instant cutoff = now.minus(Duration.ofMinutes(10));
        List<UUID> waitingOrders = offerRepository.findUnassignedReadyOrdersWithoutActiveOffer(
                OrderStatus.READY, OfferStatus.PENDING, now, cutoff);

        for (UUID orderId : waitingOrders) {
            dispatchQueue.enqueue(orderId);
        }
    }
}
