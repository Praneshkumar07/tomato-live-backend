package com.tomato.live.order;

import com.tomato.live.auth.Role;
import com.tomato.live.auth.UserPrincipal;
import com.tomato.live.common.ApiException;
import com.tomato.live.dispatch.DispatchQueue;
import com.tomato.live.eval.RiderRepository;
import com.tomato.live.eval.UserEntity;
import com.tomato.live.eval.UserRepository;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import com.tomato.live.tracking.TrackingPublisher;

import java.util.UUID;

@Service
public class OrderService {

    private final OrderRepository orderRepository;
    private final UserRepository userRepository;
    private final RiderRepository riderRepository;
    private final DispatchQueue dispatchQueue;
    private final TrackingPublisher trackingPublisher;

    public OrderService(
            OrderRepository orderRepository,
            UserRepository userRepository,
            RiderRepository riderRepository,DispatchQueue dispatchQueue,TrackingPublisher trackingPublisher) {
        this.orderRepository = orderRepository;
        this.userRepository = userRepository;
        this.riderRepository = riderRepository;
        this.dispatchQueue=dispatchQueue;
        this.trackingPublisher=trackingPublisher;
    }

    public record CreateOrderResult(OrderEntity order, boolean created) {}

    public CreateOrderResult createOrder(
            UserPrincipal actor,
            String idempotencyKey,
            OrderDtos.CreateOrderRequest req) {

        if (actor.role() != Role.CUSTOMER && actor.role() != Role.ADMIN) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Only customers can place orders");
        }
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "MISSING_IDEMPOTENCY_KEY", "Idempotency-Key header is required");
        }

        // Fast path: return existing order if this key was already used
        var existing = orderRepository.findByCustomerIdAndIdempotencyKey(actor.userId(), idempotencyKey);
        if (existing.isPresent()) {
            return new CreateOrderResult(existing.get(), false);
        }

        UserEntity restaurant = userRepository.findById(req.restaurantId())
                .filter(u -> u.getRole() == Role.RESTAURANT)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "RESTAURANT_NOT_FOUND", "Restaurant not found"));

        OrderEntity order = new OrderEntity(
                UUID.randomUUID(),
                actor.userId(),
                restaurant.getId(),
                req.total(),
                req.deliveryLat(),
                req.deliveryLng(),
                idempotencyKey
        );

        try {
            return new CreateOrderResult(orderRepository.saveAndFlush(order), true);
        } catch (DataIntegrityViolationException ex) {
            // Race condition: two identical requests arrived simultaneously; return the winner
            OrderEntity winner = orderRepository.findByCustomerIdAndIdempotencyKey(actor.userId(), idempotencyKey)
                    .orElseThrow(() -> ex);
            return new CreateOrderResult(winner, false);
        }
    }

    @Transactional(readOnly = true)
    public OrderEntity getOrder(UserPrincipal actor, UUID orderId) {
        OrderEntity order = orderRepository.findById(orderId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "ORDER_NOT_FOUND", "Order not found"));

        boolean allowed = actor.role() == Role.ADMIN
                || order.getCustomerId().equals(actor.userId())
                || order.getRestaurantId().equals(actor.userId())
                || actor.userId().equals(order.getAssignedRiderId());

        if (!allowed) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "You do not have access to this order");
        }
        return order;
    }

    @Transactional
    public OrderEntity updateStatus(UserPrincipal actor, UUID orderId, OrderStatus nextStatus) {
        OrderEntity order = orderRepository.findByIdForUpdate(orderId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "ORDER_NOT_FOUND", "Order not found"));

        if (!order.getStatus().canTransitionTo(nextStatus)) {
            throw new ApiException(
                    HttpStatus.CONFLICT,
                    "ILLEGAL_TRANSITION",
                    "Cannot transition order from " + order.getStatus() + " to " + nextStatus
            );
        }

        authorizeTransition(actor, order, nextStatus);

        // M6 rule: an order can only be ACCEPTED after payment succeeds
        if (nextStatus == OrderStatus.ACCEPTED && order.getPaymentStatus() != PaymentStatus.SUCCEEDED) {
            throw new ApiException(
                    HttpStatus.CONFLICT,
                    "PAYMENT_REQUIRED",
                    "Order cannot be accepted until payment succeeds"
            );
        }

        order.transitionTo(nextStatus);

        // Free up rider capacity when an assigned order finishes or is cancelled
        if ((nextStatus == OrderStatus.DELIVERED || nextStatus == OrderStatus.CANCELLED)
                && order.getAssignedRiderId() != null) {
            riderRepository.findByIdForUpdate(order.getAssignedRiderId())
                    .ifPresent(rider -> {
                        rider.decrementActiveOrders();
                        riderRepository.save(rider);
                    });
        }

        OrderEntity saved = orderRepository.save(order);

        // TODO (Day 2): When nextStatus == READY, enqueue orderId to Redis dispatch queue!
        if (nextStatus == OrderStatus.READY) {
            UUID readyOrderId = saved.getId();
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    dispatchQueue.enqueue(readyOrderId);
                }
            });
        }

        // TODO (Day 3): Publish status update to Redis Pub/Sub for live SSE tracking!
//        OrderEntity finalSaved = saved;
//        boolean enqueueDispatch = (nextStatus == OrderStatus.READY);
//        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
//            @Override
//            public void afterCommit() {
//                if (enqueueDispatch) {
//                    dispatchQueue.enqueue(finalSaved.getId());
//                }
//                trackingPublisher.publishOrderUpdate(finalSaved);
//            }
//        });

        OrderEntity finalSaved = saved;
        boolean enqueueDispatch = (nextStatus == OrderStatus.READY);
        boolean releaseTracking = (nextStatus == OrderStatus.DELIVERED || nextStatus == OrderStatus.CANCELLED)
                && finalSaved.getAssignedRiderId() != null;

        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                if (enqueueDispatch) {
                    dispatchQueue.enqueue(finalSaved.getId());
                }
                if (releaseTracking) {
                    trackingPublisher.unregisterActiveOrder(finalSaved.getAssignedRiderId(), finalSaved.getId());
                }
                trackingPublisher.publishOrderUpdate(finalSaved);
            }
        });



        return saved;
    }

    private void authorizeTransition(UserPrincipal actor, OrderEntity order, OrderStatus nextStatus) {
        if (actor.role() == Role.ADMIN) return;

        switch (nextStatus) {
            case ACCEPTED, READY -> {
                if (actor.role() != Role.RESTAURANT || !order.getRestaurantId().equals(actor.userId())) {
                    throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Only the order's restaurant can set " + nextStatus);
                }
            }
            case PICKED_UP, DELIVERED -> {
                if (actor.role() != Role.RIDER || !actor.userId().equals(order.getAssignedRiderId())) {
                    throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Only the assigned rider can set " + nextStatus);
                }
            }
            case CANCELLED -> {
                boolean isCustomer = actor.role() == Role.CUSTOMER && order.getCustomerId().equals(actor.userId());
                boolean isRestaurant = actor.role() == Role.RESTAURANT && order.getRestaurantId().equals(actor.userId());
                if (!isCustomer && !isRestaurant) {
                    throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Only the customer or restaurant can cancel");
                }
            }
            default -> throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_STATUS", "Unsupported target status");
        }
    }
}
