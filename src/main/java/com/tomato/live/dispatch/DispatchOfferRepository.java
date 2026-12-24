package com.tomato.live.dispatch;

import com.tomato.live.order.OrderStatus;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

public interface DispatchOfferRepository extends JpaRepository<DispatchOfferEntity, UUID> {

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT d FROM DispatchOfferEntity d WHERE d.id = :id")
    Optional<DispatchOfferEntity> findByIdForUpdate(@Param("id") UUID id);

    // Active (non-expired) pending offers for GET /api/riders/:id/offers
    @Query("""
            SELECT d FROM DispatchOfferEntity d
            WHERE d.riderId = :riderId
              AND d.status = :status
              AND d.expiresAt > :now
            ORDER BY d.createdAt ASC
            """)
    List<DispatchOfferEntity> findActiveOffersForRider(
            @Param("riderId") UUID riderId,
            @Param("status") OfferStatus status,
            @Param("now") Instant now
    );

    @Query("""
            SELECT COUNT(d) > 0 FROM DispatchOfferEntity d
            WHERE d.orderId = :orderId
              AND d.status = :status
              AND d.expiresAt > :now
            """)
    boolean hasActivePendingOffer(
            @Param("orderId") UUID orderId,
            @Param("status") OfferStatus status,
            @Param("now") Instant now
    );

    @Query("SELECT d.riderId FROM DispatchOfferEntity d WHERE d.orderId = :orderId")
    Set<UUID> findTriedRiderIdsByOrderId(@Param("orderId") UUID orderId);

    @Query("""
            SELECT COUNT(d) FROM DispatchOfferEntity d
            WHERE d.riderId = :riderId
              AND d.status = :status
              AND d.expiresAt > :now
            """)
    long countActivePendingOffersForRider(
            @Param("riderId") UUID riderId,
            @Param("status") OfferStatus status,
            @Param("now") Instant now
    );

    // Stale offers past their 30-second window
    @Query("""
            SELECT d FROM DispatchOfferEntity d
            WHERE d.status = :status
              AND d.expiresAt <= :now
            """)
    List<DispatchOfferEntity> findExpiredOffers(
            @Param("status") OfferStatus status,
            @Param("now") Instant now
    );

    // READY orders with no rider and no active PENDING offer (catches orders when all riders were briefly busy)
    @Query("""
            SELECT o.id FROM OrderEntity o
            WHERE o.status = :readyStatus
              AND o.assignedRiderId IS NULL
              AND NOT EXISTS (
                  SELECT 1 FROM DispatchOfferEntity d
                  WHERE d.orderId = o.id
                    AND d.status = :pendingStatus
                    AND d.expiresAt > :now
              )
            """)
//    List<UUID> findUnassignedReadyOrdersWithoutActiveOffer(
//            @Param("readyStatus") OrderStatus readyStatus,
//            @Param("pendingStatus") OfferStatus pendingStatus,
//            @Param("now") Instant now
//    );
    List<DispatchOfferEntity> findByOrderIdOrderByCreatedAtAsc(UUID orderId);
    @Query("""
            SELECT o.id FROM OrderEntity o
            WHERE o.status = :readyStatus
              AND o.assignedRiderId IS NULL
              AND o.readyAt >= :cutoff
              AND NOT EXISTS (
                  SELECT 1 FROM DispatchOfferEntity d
                  WHERE d.orderId = o.id
                    AND d.status = :pendingStatus
                    AND d.expiresAt > :now
              )
            """)
    List<UUID> findUnassignedReadyOrdersWithoutActiveOffer(
            @Param("readyStatus") OrderStatus readyStatus,
            @Param("pendingStatus") OfferStatus pendingStatus,
            @Param("now") Instant now,
            @Param("cutoff") Instant cutoff
    );

}
