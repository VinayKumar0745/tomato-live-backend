package com.tomatolive.tracking;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomatolive.dispatch.AssignmentStatus;
import com.tomatolive.dispatch.RiderAssignment;
import com.tomatolive.dispatch.RiderAssignmentRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.connection.Message;
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * Receives Redis Pub/Sub tracking events and fans them out to local SSE connections.
 */
@Component
public class TrackingRedisListener implements MessageListener {

    private static final Logger log = LoggerFactory.getLogger(TrackingRedisListener.class);

    private final ObjectMapper objectMapper;
    private final TrackingService trackingService;
    private final RiderAssignmentRepository assignmentRepository;

    public TrackingRedisListener(
            ObjectMapper objectMapper,
            TrackingService trackingService,
            RiderAssignmentRepository assignmentRepository
    ) {
        this.objectMapper = objectMapper;
        this.trackingService = trackingService;
        this.assignmentRepository = assignmentRepository;
    }

    @Override
    public void onMessage(Message message, byte[] pattern) {
        try {
            String json = new String(message.getBody(), StandardCharsets.UTF_8);
            TrackingPubSubMessage event = objectMapper.readValue(json, TrackingPubSubMessage.class);

            if (TrackingPubSubMessage.TYPE_ORDER_UPDATED.equals(event.type()) && event.orderId() != null) {
                trackingService.pushOrderUpdate(event.orderId());
            } else if (TrackingPubSubMessage.TYPE_RIDER_LOCATION.equals(event.type()) && event.riderId() != null) {
                List<RiderAssignment> active = assignmentRepository
                        .findByRiderIdAndStatus(event.riderId(), AssignmentStatus.ASSIGNED);
                for (RiderAssignment assignment : active) {
                    trackingService.pushOrderUpdate(assignment.getOrderId());
                }
            }
        } catch (Exception ex) {
            log.warn("Failed to process tracking Pub/Sub message: {}", ex.getMessage());
        }
    }
}
