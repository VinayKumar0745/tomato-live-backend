package com.tomatolive.dispatch;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

public interface RiderOfferRepository extends JpaRepository<RiderOffer, String> {

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT o FROM RiderOffer o WHERE o.id = :id")
    Optional<RiderOffer> findByIdForUpdate(@Param("id") String id);

    boolean existsByOrderIdAndRiderId(String orderId, String riderId);

    @Query("SELECT o FROM RiderOffer o WHERE o.orderId = :orderId AND o.status = :status AND o.expiresAt > :now")
    List<RiderOffer> findActiveByOrderIdAndStatus(
            @Param("orderId") String orderId,
            @Param("status") OfferStatus status,
            @Param("now") Instant now
    );

    @Query("SELECT o FROM RiderOffer o WHERE o.riderId = :riderId AND o.status = 'PENDING' AND o.expiresAt > :now ORDER BY o.createdAt ASC")
    List<RiderOffer> findActivePendingByRiderId(@Param("riderId") String riderId, @Param("now") Instant now);

    @Query("SELECT o.id FROM RiderOffer o WHERE o.status = 'PENDING' AND o.expiresAt <= :now")
    List<String> findExpiredPendingOfferIds(@Param("now") Instant now);
}
