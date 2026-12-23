package com.tomato.live.order;

import com.tomato.live.auth.UserPrincipal;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.UUID;

@RestController
@RequestMapping("/api/orders")
public class OrderController {

    private final OrderService orderService;

    public OrderController(OrderService orderService) {
        this.orderService = orderService;
    }

    @PostMapping
    public ResponseEntity<OrderDtos.OrderResponse> createOrder(
            @AuthenticationPrincipal UserPrincipal actor,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @Valid @RequestBody OrderDtos.CreateOrderRequest req) {

        OrderService.CreateOrderResult result = orderService.createOrder(actor, idempotencyKey, req);
        HttpStatus status = result.created() ? HttpStatus.CREATED : HttpStatus.OK;
        return ResponseEntity.status(status).body(OrderDtos.OrderResponse.from(result.order()));
    }

    @GetMapping("/{id}")
    public OrderDtos.OrderResponse getOrder(
            @AuthenticationPrincipal UserPrincipal actor,
            @PathVariable UUID id) {
        return OrderDtos.OrderResponse.from(orderService.getOrder(actor, id));
    }

    @PostMapping("/{id}/status")
    public OrderDtos.OrderResponse updateStatus(
            @AuthenticationPrincipal UserPrincipal actor,
            @PathVariable UUID id,
            @Valid @RequestBody OrderDtos.UpdateStatusRequest req) {
        return OrderDtos.OrderResponse.from(orderService.updateStatus(actor, id, req.status()));
    }
}
