package com.tomato.live.eval;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Optional;
import java.util.UUID;

public interface RiderRepository extends JpaRepository<RiderEntity, UUID> {

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT r FROM RiderEntity r WHERE r.userId = :id")
    Optional<RiderEntity> findByIdForUpdate(@Param("id") UUID id);
}
