package com.tomatolive.tracking;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Publishes order and rider-location tracking triggers to Redis Pub/Sub channel {@code tracking:events}.
 * Uses after-commit synchronization when called inside a database transaction so rolled-back changes are never broadcast.
 */
@Service
public class TrackingPublisher {

    private static final Logger log = LoggerFactory.getLogger(TrackingPublisher.class);
    public static final String TRACKING_CHANNEL = "tracking:events";

    private final StringRedisTemplate stringRedisTemplate;
    private final ObjectMapper objectMapper;

    public TrackingPublisher(StringRedisTemplate stringRedisTemplate, ObjectMapper objectMapper) {
        this.stringRedisTemplate = stringRedisTemplate;
        this.objectMapper = objectMapper;
    }

    public void publishOrderUpdatedAfterCommit(String orderId) {
        TrackingPubSubMessage msg = new TrackingPubSubMessage(
                TrackingPubSubMessage.TYPE_ORDER_UPDATED, orderId, null);
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    publishNow(msg);
                }
            });
        } else {
            publishNow(msg);
        }
    }

    public void publishRiderLocation(String riderId) {
        publishNow(new TrackingPubSubMessage(TrackingPubSubMessage.TYPE_RIDER_LOCATION, null, riderId));
    }

    private void publishNow(TrackingPubSubMessage message) {
        try {
            String json = objectMapper.writeValueAsString(message);
            stringRedisTemplate.convertAndSend(TRACKING_CHANNEL, json);
        } catch (JsonProcessingException ex) {
            log.warn("Failed to serialize tracking pub/sub message: {}", ex.getMessage());
        } catch (Exception ex) {
            log.warn("Failed to publish tracking event to Redis Pub/Sub: {}", ex.getMessage());
        }
    }
}
