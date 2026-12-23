package com.tomato.live.order;

import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotNull;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

public final class OrderDtos {

    private OrderDtos() {}

    public record CreateOrderRequest(
            @NotNull @JsonProperty("restaurant_id") UUID restaurantId,
            @NotNull @DecimalMin("0.01") BigDecimal total,
            @NotNull @JsonProperty("delivery_lat") Double deliveryLat,
            @NotNull @JsonProperty("delivery_lng") Double deliveryLng
    ) {}

    public record UpdateStatusRequest(
            @NotNull OrderStatus status
    ) {}

    public record OrderResponse(
            UUID id,
            OrderStatus status,
            BigDecimal total,
            @JsonProperty("payment_status") PaymentStatus paymentStatus,
            @JsonProperty("customer_id") UUID customerId,
            @JsonProperty("restaurant_id") UUID restaurantId,
            @JsonProperty("assigned_rider_id") UUID assignedRiderId,
            @JsonProperty("delivery_lat") double deliveryLat,
            @JsonProperty("delivery_lng") double deliveryLng,
            @JsonProperty("created_at") Instant createdAt,
            @JsonProperty("updated_at") Instant updatedAt
    ) {
        public static OrderResponse from(OrderEntity o) {
            return new OrderResponse(
                    o.getId(), o.getStatus(), o.getTotal(), o.getPaymentStatus(),
                    o.getCustomerId(), o.getRestaurantId(), o.getAssignedRiderId(),
                    o.getDeliveryLat(), o.getDeliveryLng(),
                    o.getCreatedAt(), o.getUpdatedAt()
            );
        }
    }
}
