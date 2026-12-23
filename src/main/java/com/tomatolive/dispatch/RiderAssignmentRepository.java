package com.tomatolive.dispatch;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface RiderAssignmentRepository extends JpaRepository<RiderAssignment, String> {

    boolean existsByOrderId(String orderId);

    Optional<RiderAssignment> findByOrderId(String orderId);

    List<RiderAssignment> findByRiderIdAndStatus(String riderId, AssignmentStatus status);
}
