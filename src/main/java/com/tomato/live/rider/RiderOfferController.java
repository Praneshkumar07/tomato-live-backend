package com.tomato.live.rider;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.tomato.live.auth.UserPrincipal;
import com.tomato.live.dispatch.DispatchOfferEntity;
import com.tomato.live.dispatch.DispatchService;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/riders")
public class RiderOfferController {

    private final DispatchService dispatchService;

    public RiderOfferController(DispatchService dispatchService) {
        this.dispatchService = dispatchService;
    }

    public record OfferItem(
            @JsonProperty("offer_id") UUID offerId,
            @JsonProperty("order_id") UUID orderId,
            @JsonProperty("expires_at") Instant expiresAt
    ) {}

    public record OffersResponse(List<OfferItem> offers) {}

    public record AcceptOfferResponse(
            @JsonProperty("offer_id") UUID offerId,
            @JsonProperty("order_id") UUID orderId,
            @JsonProperty("rider_id") UUID riderId,
            String status
    ) {}

    @GetMapping("/{id}/offers")
    public OffersResponse getOffers(
            @AuthenticationPrincipal UserPrincipal actor,
            @PathVariable UUID id) {
        List<OfferItem> items = dispatchService.getPendingOffers(actor, id).stream()
                .map(o -> new OfferItem(o.getId(), o.getOrderId(), o.getExpiresAt()))
                .toList();
        return new OffersResponse(items);
    }

    @PostMapping("/{id}/offers/{offerId}/accept")
    public AcceptOfferResponse acceptOffer(
            @AuthenticationPrincipal UserPrincipal actor,
            @PathVariable UUID id,
            @PathVariable UUID offerId) {
        DispatchOfferEntity accepted = dispatchService.acceptOffer(actor, id, offerId);
        return new AcceptOfferResponse(
                accepted.getId(),
                accepted.getOrderId(),
                accepted.getRiderId(),
                accepted.getStatus().name()
        );
    }
}
