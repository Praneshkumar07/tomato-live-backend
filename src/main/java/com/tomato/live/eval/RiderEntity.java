package com.tomato.live.eval;

import jakarta.persistence.*;
import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "riders")
public class RiderEntity {

    @Id
    @Column(name = "user_id")
    private UUID userId;

    @Column(nullable = false)
    private int capacity;

    @Column(name = "active_orders_count", nullable = false)
    private int activeOrdersCount;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected RiderEntity() {}

    public RiderEntity(UUID userId, int capacity) {
        this.userId = userId;
        this.capacity = capacity;
        this.activeOrdersCount = 0;
        this.updatedAt = Instant.now();
    }

    public UUID getUserId() { return userId; }
    public int getCapacity() { return capacity; }
    public int getActiveOrdersCount() { return activeOrdersCount; }
    public void incrementActiveOrders() {
        this.activeOrdersCount++;
        this.updatedAt = Instant.now();
    }
    public void decrementActiveOrders() {
        if (this.activeOrdersCount > 0) {
            this.activeOrdersCount--;
            this.updatedAt = Instant.now();
        }
    }
}
