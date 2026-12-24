package com.tomato.live.support;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.live.auth.UserPrincipal;
import com.tomato.live.order.OrderEntity;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;

import java.util.*;

@Service
public class AiSupportService {

    private static final Logger log = LoggerFactory.getLogger(AiSupportService.class);

    private static final String SYSTEM_PROMPT = """
            You are Tomato Live's order support assistant.
            STRICT RULES:
            1. You MUST call the provided tools to read real order status, live tracking, dispatch history, and delay classification before answering.
            2. NEVER invent, guess, or alter an order status, ETA, or rider location.
            3. Quote the exact real status (PLACED, ACCEPTED, READY, PICKED_UP, DELIVERED, or CANCELLED) returned by the tools.
            4. Keep answers concise, factual, and helpful (2-4 sentences).
            """;

    private final SupportTools supportTools;
    private final ObjectMapper objectMapper;
    private final RestClient restClient;
    private final String geminiApiKey;
    private final String geminiModel;

    public AiSupportService(
            SupportTools supportTools,
            ObjectMapper objectMapper,
            @Value("${tomato.ai.gemini-api-key:}") String geminiApiKey,
            @Value("${tomato.ai.gemini-model:gemini-2.5-flash}") String geminiModel) {
        this.supportTools = supportTools;
        this.objectMapper = objectMapper;
        this.restClient = RestClient.create();
        this.geminiApiKey = geminiApiKey;
        this.geminiModel = geminiModel;
    }

    public SupportDtos.AskResponse ask(UserPrincipal actor, SupportDtos.AskRequest req) {
        // Security boundary: verify the authenticated user is allowed to access this order
        OrderEntity order = supportTools.authorizeAndLoadOrder(actor, req.orderId());
        List<String> toolsCalled = new ArrayList<>();

        String answer = null;
        if (geminiApiKey != null && !geminiApiKey.isBlank()) {
            answer = runGeminiToolLoop(order, req.question(), toolsCalled);
        }

        // Always compute live tracking + ops delay classification from real state
        Map<String, Object> tracking = supportTools.getLiveTracking(order);
        SupportDtos.DelayClassification classification = supportTools.classifyDelay(order);

        if (answer == null || answer.isBlank()) {
            // Deterministic grounded fallback when no API key is configured or LLM call fails
            if (!toolsCalled.contains("get_order_details")) {
                supportTools.getOrderDetails(order);
                toolsCalled.add("get_order_details");
            }
            if (!toolsCalled.contains("get_live_tracking")) {
                toolsCalled.add("get_live_tracking");
            }
            if (!toolsCalled.contains("get_dispatch_history")) {
                supportTools.getDispatchHistory(order.getId());
                toolsCalled.add("get_dispatch_history");
            }
            if (!toolsCalled.contains("classify_delay_reason")) {
                toolsCalled.add("classify_delay_reason");
            }
            answer = buildGroundedFallbackAnswer(order, tracking, classification);
        }

        Integer etaMinutes = (tracking.get("eta_minutes") instanceof Number n) ? n.intValue() : null;

        return new SupportDtos.AskResponse(
                order.getId(),
                order.getStatus(),
                answer,
                etaMinutes,
                classification,
                toolsCalled,
                true
        );
    }

    private String runGeminiToolLoop(OrderEntity order, String question, List<String> toolsCalled) {
        try {
            List contents = new ArrayList<>();
            contents.add(Map.of(
                    "role", "user",
                    "parts", List.of(Map.of(
                            "text", "Order ID: " + order.getId() + "\nCustomer question: " + question
                    ))
            ));

            String url = "https://generativelanguage.googleapis.com/v1beta/models/"
                    + geminiModel + ":generateContent?key=" + geminiApiKey;

            // Max 4 tool-calling rounds
            for (int round = 0; round < 4; round++) {
                Map<String, Object> requestBody = Map.of(
                        "systemInstruction", Map.of("parts", List.of(Map.of("text", SYSTEM_PROMPT))),
                        "contents", contents,
                        "tools", List.of(Map.of("functionDeclarations", buildToolDeclarations())),
                        "generationConfig", Map.of("temperature", 0.1)
                );

                String rawResponse = restClient.post()
                        .uri(url)
                        .contentType(MediaType.APPLICATION_JSON)
                        .body(requestBody)
                        .retrieve()
                        .body(String.class);

                JsonNode root = objectMapper.readTree(rawResponse);
                JsonNode contentNode = root.path("candidates").path(0).path("content");
                JsonNode parts = contentNode.path("parts");

                List functionResponses = new ArrayList<>();
                StringBuilder textReply = new StringBuilder();

                for (JsonNode part : parts) {
                    if (part.has("functionCall")) {
                        String toolName = part.path("functionCall").path("name").asText();
                        Object toolResult = executeTool(toolName, order, toolsCalled);
                        functionResponses.add(Map.of(
                                "functionResponse", Map.of(
                                        "name", toolName,
                                        "response", Map.of("result", toolResult)
                                )
                        ));
                    } else if (part.has("text")) {
                        textReply.append(part.path("text").asText());
                    }
                }

                if (functionResponses.isEmpty()) {
                    return textReply.toString().trim();
                }

                // Append model's tool-call turn and our tool results for the next round
                @SuppressWarnings("unchecked")
                Map<String, Object> modelTurn = objectMapper.convertValue(contentNode, Map.class);
                contents.add(modelTurn);
                contents.add(Map.of("role", "user", "parts", functionResponses));
            }
        } catch (Exception ex) {
            log.warn("Gemini tool-calling failed; falling back to grounded deterministic answer: {}", ex.getMessage());
        }
        return null;
    }

    private Object executeTool(String toolName, OrderEntity order, List<String> toolsCalled) {
        if (!toolsCalled.contains(toolName)) {
            toolsCalled.add(toolName);
        }
        return switch (toolName) {
            case "get_order_details" -> supportTools.getOrderDetails(order);
            case "get_live_tracking" -> supportTools.getLiveTracking(order);
            case "get_dispatch_history" -> supportTools.getDispatchHistory(order.getId());
            case "classify_delay_reason" -> supportTools.classifyDelay(order);
            default -> Map.of("error", "Unknown tool: " + toolName);
        };
    }

    private List buildToolDeclarations() {
        Map<String, Object> emptyParams = Map.of("type", "OBJECT", "properties", Map.of());
        return List.of(
                Map.of(
                        "name", "get_order_details",
                        "description", "Returns the real order status, payment status, assigned rider, and lifecycle timestamps.",
                        "parameters", emptyParams
                ),
                Map.of(
                        "name", "get_live_tracking",
                        "description", "Returns live rider coordinates, whether the rider is online, distance remaining in km, and ETA in minutes.",
                        "parameters", emptyParams
                ),
                Map.of(
                        "name", "get_dispatch_history",
                        "description", "Returns how many dispatch offers were sent, expired, pending, or accepted for this order.",
                        "parameters", emptyParams
                ),
                Map.of(
                        "name", "classify_delay_reason",
                        "description", "Classifies why an order is delayed for operations with severity and recommended action.",
                        "parameters", emptyParams
                )
        );
    }

    private String buildGroundedFallbackAnswer(
            OrderEntity order,
            Map<String, Object> tracking,
            SupportDtos.DelayClassification delay) {

        int eta = (tracking.get("eta_minutes") instanceof Number n) ? n.intValue() : 0;
        double dist = (tracking.get("distance_km") instanceof Number n) ? n.doubleValue() : 0.0;
        boolean riderAssigned = Boolean.TRUE.equals(tracking.get("rider_assigned"));

        return switch (order.getStatus()) {
            case DELIVERED -> "Your order is DELIVERED.";
            case CANCELLED -> "Your order has been CANCELLED. " + delay.opsSummary();
            case PLACED -> "Your order status is PLACED (payment: " + order.getPaymentStatus() + "). "
                    + delay.opsSummary() + " Estimated ETA is " + eta + " minutes.";
            case ACCEPTED -> "Your order status is ACCEPTED and is being prepared by the restaurant. "
                    + delay.opsSummary() + " Estimated ETA is " + eta + " minutes.";
            case READY -> riderAssigned
                    ? "Your order status is READY and a rider is assigned (" + dist + " km total distance, ETA ~"
                    + eta + " minutes). " + delay.opsSummary()
                    : "Your order status is READY and we are assigning a nearby rider. "
                    + delay.opsSummary() + " Estimated ETA is " + eta + " minutes.";
            case PICKED_UP -> "Your order status is PICKED_UP and is on the way (" + dist
                    + " km away, ETA ~" + eta + " minutes). " + delay.opsSummary();
        };
    }
}
