package com.tomato.live.tracking;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.connection.Message;
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.http.MediaType;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

@Component
public class TrackingRegistry implements MessageListener {

    private static final Logger log = LoggerFactory.getLogger(TrackingRegistry.class);
    private final Map<UUID, CopyOnWriteArrayList<SseEmitter>> subscribers = new ConcurrentHashMap<>();

    public SseEmitter register(UUID orderId, TrackingEvent initialSnapshot) {
        // 0L = no artificial Tomcat timeout; we keep the stream alive with 15s heartbeats
        SseEmitter emitter = new SseEmitter(0L);
        subscribers.computeIfAbsent(orderId, k -> new CopyOnWriteArrayList<>()).add(emitter);

        Runnable cleanup = () -> removeEmitter(orderId, emitter);
        emitter.onCompletion(cleanup);
        emitter.onTimeout(cleanup);
        emitter.onError(e -> cleanup.run());

        // Send immediate initial snapshot so the client sees current status + ETA right away
        try {
            emitter.send(SseEmitter.event()
                    .name("snapshot")
                    .data(initialSnapshot, MediaType.APPLICATION_JSON));
        } catch (Exception ex) {
            removeEmitter(orderId, emitter);
        }

        return emitter;
    }

    /**
     * Triggered by Redis Pub/Sub whenever any instance publishes to "order:track:<orderId>".
     */
    @Override
    public void onMessage(Message message, byte[] pattern) {
        String channel = new String(message.getChannel(), StandardCharsets.UTF_8);
        if (!channel.startsWith(TrackingPublisher.CHANNEL_PREFIX)) {
            return;
        }

        UUID orderId;
        try {
            orderId = UUID.fromString(channel.substring(TrackingPublisher.CHANNEL_PREFIX.length()));
        } catch (IllegalArgumentException ex) {
            return;
        }

        List<SseEmitter> emitters = subscribers.get(orderId);
        if (emitters == null || emitters.isEmpty()) {
            return;
        }

        String jsonPayload = new String(message.getBody(), StandardCharsets.UTF_8);
        for (SseEmitter emitter : emitters) {
            try {
                emitter.send(SseEmitter.event()
                        .name("update")
                        .data(jsonPayload, MediaType.TEXT_PLAIN));
            } catch (Exception ex) {
                log.debug("Removing SSE emitter for order {} after send error: {}", orderId, ex.getMessage());
                removeEmitter(orderId, emitter);
            }
        }

    }

    /**
     * Sends SSE comment heartbeats every 15s so Render/Fly/Railway proxies don't close idle streams.
     */
    @Scheduled(fixedRate = 15000)
    public void sendHeartbeats() {
        subscribers.forEach((orderId, emitters) -> {
            for (SseEmitter emitter : emitters) {
                try {
                    emitter.send(SseEmitter.event().comment("keepalive"));
                } catch (Exception ex) {
                    removeEmitter(orderId, emitter);
                }
            }
        });
    }

    private void removeEmitter(UUID orderId, SseEmitter emitter) {
        CopyOnWriteArrayList<SseEmitter> list = subscribers.get(orderId);
        if (list != null) {
            list.remove(emitter);
            if (list.isEmpty()) {
                subscribers.remove(orderId, list);
            }
        }
        log.debug("Cleaned up SSE subscriber for order {}", orderId);
    }
}
