package com.tomato.live.support;

import com.tomato.live.dispatch.DispatchOfferEntity;
import com.tomato.live.dispatch.OfferStatus;
import com.tomato.live.order.OrderEntity;
import com.tomato.live.order.OrderStatus;
import com.tomato.live.order.PaymentStatus;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

@Component
public class DelayClassifier {

    public SupportDtos.DelayClassification classify(
            OrderEntity order,
            List<DispatchOfferEntity> offers,
            boolean riderOnline) {

        Instant now = Instant.now();
        long totalElapsedMin = Math.max(0, Duration.between(order.getCreatedAt(), now).toMinutes());

        if (order.getStatus() == OrderStatus.DELIVERED) {
            return new SupportDtos.DelayClassification(
                    DelayReason.DELIVERED, "NONE", totalElapsedMin,
                    "Order was delivered.", "No ops action required."
            );
        }

        if (order.getStatus() == OrderStatus.CANCELLED) {
            return new SupportDtos.DelayClassification(
                    DelayReason.CANCELLED, "NONE", totalElapsedMin,
                    "Order was cancelled.", "Verify refund if payment succeeded."
            );
        }

        if (order.getStatus() == OrderStatus.PLACED) {
            if (order.getPaymentStatus() != PaymentStatus.SUCCEEDED) {
                return new SupportDtos.DelayClassification(
                        DelayReason.PAYMENT_PENDING, "MEDIUM", totalElapsedMin,
                        "Payment status is " + order.getPaymentStatus() + "; restaurant cannot accept yet.",
                        "Wait for payment confirmation or prompt customer to retry payment."
                );
            }
            if (totalElapsedMin >= 5) {
                return new SupportDtos.DelayClassification(
                        DelayReason.RESTAURANT_ACCEPT_DELAY, "HIGH", totalElapsedMin,
                        "Paid order waiting " + totalElapsedMin + " min for restaurant acceptance.",
                        "Ping restaurant partner to accept order."
                );
            }
        }

        if (order.getStatus() == OrderStatus.ACCEPTED) {
            Instant since = order.getAcceptedAt() != null ? order.getAcceptedAt() : order.getUpdatedAt();
            long prepMin = Math.max(0, Duration.between(since, now).toMinutes());
            if (prepMin >= 15) {
                return new SupportDtos.DelayClassification(
                        DelayReason.KITCHEN_DELAY, "HIGH", prepMin,
                        "Kitchen preparation has exceeded 15 minutes (" + prepMin + " min).",
                        "Contact restaurant kitchen for updated ready time."
                );
            }
        }

        if (order.getStatus() == OrderStatus.READY) {
            Instant since = order.getReadyAt() != null ? order.getReadyAt() : order.getUpdatedAt();
            long readyMin = Math.max(0, Duration.between(since, now).toMinutes());

            if (order.getAssignedRiderId() == null) {
                long expiredCount = offers.stream()
                        .filter(o -> o.getStatus() == OfferStatus.EXPIRED)
                        .count();
                String severity = (readyMin >= 3 || expiredCount >= 2) ? "HIGH" : "MEDIUM";
                return new SupportDtos.DelayClassification(
                        DelayReason.DISPATCH_DELAY, severity, readyMin,
                        "Order is READY with no rider assigned yet (" + expiredCount + " expired offers, waiting " + readyMin + " min).",
                        "Expand dispatch radius or incentivize nearby idle riders."
                );
            }

            if (!riderOnline) {
                return new SupportDtos.DelayClassification(
                        DelayReason.RIDER_OFFLINE, "HIGH", readyMin,
                        "Assigned rider has been silent for over 60 seconds before pickup.",
                        "Contact rider or reassign order to another nearby rider."
                );
            }

            if (readyMin >= 10) {
                return new SupportDtos.DelayClassification(
                        DelayReason.RIDER_PICKUP_DELAY, "MEDIUM", readyMin,
                        "Rider assigned but pickup has taken " + readyMin + " min since food was ready.",
                        "Check rider progress toward restaurant."
                );
            }
        }

        if (order.getStatus() == OrderStatus.PICKED_UP) {
            Instant since = order.getPickedUpAt() != null ? order.getPickedUpAt() : order.getUpdatedAt();
            long transitMin = Math.max(0, Duration.between(since, now).toMinutes());

            if (!riderOnline) {
                return new SupportDtos.DelayClassification(
                        DelayReason.RIDER_OFFLINE, "HIGH", transitMin,
                        "Assigned rider went offline (no GPS ping in 60s) during delivery.",
                        "Reach out to rider immediately to confirm delivery status."
                );
            }

            if (transitMin >= 20) {
                return new SupportDtos.DelayClassification(
                        DelayReason.TRANSIT_DELAY, "HIGH", transitMin,
                        "Order has been in transit for " + transitMin + " min.",
                        "Check traffic conditions and update customer ETA."
                );
            }
        }

        return new SupportDtos.DelayClassification(
                DelayReason.ON_TIME, "LOW", totalElapsedMin,
                "Order is progressing normally in state " + order.getStatus() + ".",
                "No ops intervention required."
        );
    }
}
