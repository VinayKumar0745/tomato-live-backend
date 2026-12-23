package com.tomatolive.dispatch;

import java.time.Instant;

public record AcceptOfferResponse(
        String assignmentId,
        String orderId,
        String riderId,
        String offerId,
        AssignmentStatus status,
        Instant assignedAt
) {
    public static AcceptOfferResponse from(RiderAssignment assignment, String offerId) {
        return new AcceptOfferResponse(
                assignment.getId(),
                assignment.getOrderId(),
                assignment.getRiderId(),
                offerId,
                assignment.getStatus(),
                assignment.getAssignedAt()
        );
    }
}
