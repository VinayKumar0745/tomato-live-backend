package com.tomatolive.rider;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Optional;

public interface RiderRepository extends JpaRepository<Rider, String> {

    Optional<Rider> findByUserId(String userId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT r FROM Rider r WHERE r.id = :id")
    Optional<Rider> findByIdForUpdate(@Param("id") String id);

    @Modifying
    @Query("UPDATE Rider r SET r.activeAssignments = r.activeAssignments + 1 " +
            "WHERE r.id = :id AND r.activeAssignments < r.maxCapacity")
    int incrementActiveAssignmentsIfAvailable(@Param("id") String id);

    @Modifying
    @Query("UPDATE Rider r SET r.activeAssignments = r.activeAssignments - 1 " +
            "WHERE r.id = :id AND r.activeAssignments > 0")
    int decrementActiveAssignments(@Param("id") String id);
}
