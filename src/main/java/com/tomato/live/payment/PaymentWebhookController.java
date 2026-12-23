package com.tomato.live.payment;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.live.common.ApiException;
import com.tomato.live.order.OrderEntity;
import com.tomato.live.order.OrderRepository;
import com.tomato.live.order.PaymentStatus;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.math.BigDecimal;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/payments")
public class PaymentWebhookController {

    private final HmacVerifier hmacVerifier;
    private final ObjectMapper objectMapper;
    private final OrderRepository orderRepository;
    private final ProcessedWebhookEventRepository eventRepository;

    public PaymentWebhookController(
            HmacVerifier hmacVerifier,
            ObjectMapper objectMapper,
            OrderRepository orderRepository,
            ProcessedWebhookEventRepository eventRepository) {
        this.hmacVerifier = hmacVerifier;
        this.objectMapper = objectMapper;
        this.orderRepository = orderRepository;
        this.eventRepository = eventRepository;
    }

    public record PaymentData(@JsonProperty("order_id") UUID orderId, BigDecimal amount) {}
    public record WebhookPayload(String id, String type, PaymentData data) {}

    @PostMapping("/webhook")
    @Transactional

    public ResponseEntity handleWebhook(
            @RequestHeader(value = "X-Signature", required = false) String signature,
            @RequestBody String rawBody) {

        // 1. Verify HMAC signature against the exact raw bytes
        if (!hmacVerifier.verify(signature, rawBody)) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_SIGNATURE", "Invalid or expired webhook signature");
        }

        // 2. Parse JSON only after signature passes
        WebhookPayload payload;
        try {
            payload = objectMapper.readValue(rawBody, WebhookPayload.class);
        } catch (Exception e) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "MALFORMED_WEBHOOK", "Invalid webhook JSON");
        }

        if (payload.id() == null || payload.type() == null || payload.data() == null || payload.data().orderId() == null) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_WEBHOOK", "Missing required webhook fields");
        }

        // 3. Idempotency: if this event ID was already processed, return 200 without re-applying
        if (eventRepository.existsById(payload.id())) {
            return ResponseEntity.ok(Map.of("received", true, "duplicate", true));
        }

        // 4. Lock order and update payment status
        OrderEntity order = orderRepository.findByIdForUpdate(payload.data().orderId())
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "ORDER_NOT_FOUND", "Order not found"));

        try {
            eventRepository.saveAndFlush(new ProcessedWebhookEvent(payload.id(), order.getId(), payload.type()));
        } catch (DataIntegrityViolationException ex) {
            // Concurrent replay race: already processed
            return ResponseEntity.ok(Map.of("received", true, "duplicate", true));
        }

        if ("payment.succeeded".equals(payload.type())) {
            order.setPaymentStatus(PaymentStatus.SUCCEEDED);
            orderRepository.save(order);
        } else if ("payment.failed".equals(payload.type())) {
            order.setPaymentStatus(PaymentStatus.FAILED);
            orderRepository.save(order);
        }

        return ResponseEntity.ok(Map.of("received", true, "duplicate", false));
    }
}
