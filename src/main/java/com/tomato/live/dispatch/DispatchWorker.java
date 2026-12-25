package com.tomato.live.dispatch;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

@Component
public class DispatchWorker {

    private static final Logger log = LoggerFactory.getLogger(DispatchWorker.class);
    private final DispatchQueue dispatchQueue;
    private final DispatchService dispatchService;
    private final AtomicBoolean running = new AtomicBoolean(true);

    public DispatchWorker(DispatchQueue dispatchQueue, DispatchService dispatchService) {
        this.dispatchQueue = dispatchQueue;
        this.dispatchService = dispatchService;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void startWorkerLoop() {
        for (int i = 1; i <= 4; i++) {
            final int workerNum = i;
            Thread.ofVirtual().name("dispatch-worker-" + workerNum).start(() -> {
                log.info("Async dispatch worker {} started", workerNum);
                while (running.get()) {
                    try {
                        UUID orderId = dispatchQueue.dequeueBlocking(Duration.ofSeconds(5));
                        if (orderId != null) {
                            dispatchService.dispatchOrder(orderId);
                        }
                    } catch (Exception ex) {
                        if (running.get()) {
                            log.error("Error in dispatch worker loop", ex);
                            try {
                                Thread.sleep(500);
                            } catch (InterruptedException ignored) {
                                Thread.currentThread().interrupt();
                                break;
                            }
                        }
                    }
                }
            });
        }
    }

    @Scheduled(fixedDelay = 3000)
    public void runExpirySweeper() {
        try {
            dispatchService.sweepExpiredAndRetry();
        } catch (Exception ex) {
            log.error("Error in expiry sweeper", ex);
        }
    }


    @PreDestroy
    public void stop() {
        running.set(false);
    }
}
