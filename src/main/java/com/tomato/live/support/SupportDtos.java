package com.tomato.live.support;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.tomato.live.order.OrderStatus;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;

import java.util.List;
import java.util.UUID;

public final class SupportDtos {

    private SupportDtos() {}

    public record AskRequest(
            @NotNull
            @JsonProperty("order_id")
            @JsonAlias("orderId")
            UUID orderId,

            @NotBlank
            @JsonAlias("message")
            String question
    ) {}

    public record DelayClassification(
            DelayReason reason,
            String severity,
            @JsonProperty("elapsed_minutes") long elapsedMinutes,
            @JsonProperty("ops_summary") String opsSummary,
            @JsonProperty("recommended_action") String recommendedAction
    ) {}

    public record AskResponse(
            @JsonProperty("order_id") UUID orderId,
            OrderStatus status,
            String answer,
            @JsonProperty("eta_minutes") Integer etaMinutes,
            @JsonProperty("delay_classification") DelayClassification delayClassification,
            @JsonProperty("tools_called") List<String> toolsCalled,
            boolean grounded
    ) {}
}
