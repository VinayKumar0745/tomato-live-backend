package com.tomatolive.dispatch;

import com.tomatolive.config.AppProperties;
import com.tomatolive.order.DispatchOutbox;
import com.tomatolive.order.DispatchOutboxRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.connection.stream.StreamRecords;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * Polls dispatch_outbox using FOR UPDATE SKIP LOCKED and publishes READY events to Redis Streams.
 */
@Service
public class OutboxRelayService {

    private static final Logger log = LoggerFactory.getLogger(OutboxRelayService.class);

    public static final String DISPATCH_STREAM_KEY = "dispatch:orders";
    public static final String DISPATCH_DLQ_STREAM_KEY = "dispatch:orders:dlq";
    public static final String DISPATCH_CONSUMER_GROUP = "dispatch-workers";

    private final DispatchOutboxRepository outboxRepository;
    private final StringRedisTemplate stringRedisTemplate;
    private final int maxRetries;

    public OutboxRelayService(
            DispatchOutboxRepository outboxRepository,
            StringRedisTemplate stringRedisTemplate,
            AppProperties properties
    ) {
        this.outboxRepository = outboxRepository;
        this.stringRedisTemplate = stringRedisTemplate;
        this.maxRetries = properties.dispatch().maxRetries();
    }

    @Scheduled(fixedDelay = 1000)
    @Transactional
    public int relayPendingOutbox() {
        List<DispatchOutbox> pending = outboxRepository.findPendingForUpdateSkipLocked();
        int publishedCount = 0;

        for (DispatchOutbox event : pending) {
            try {
                Map<String, String> body = Map.of(
                        "outboxId", event.getId(),
                        "orderId", event.getOrderId(),
                        "eventType", event.getEventType(),
                        "payload", event.getPayload()
                );
                stringRedisTemplate.opsForStream().add(
                        StreamRecords.string(body).withStreamKey(DISPATCH_STREAM_KEY)
                );
                event.setStatus("PUBLISHED");
                event.setPublishedAt(Instant.now());
                outboxRepository.save(event);
                publishedCount++;
            } catch (Exception ex) {
                int retries = event.getRetryCount() + 1;
                event.setRetryCount(retries);
                if (retries >= maxRetries) {
                    event.setStatus("FAILED");
                    log.error("Outbox event {} permanently failed after {} retries", event.getId(), retries, ex);
                } else {
                    long backoffSeconds = Math.min(60L, 1L << Math.min(6, retries));
                    event.setNextAttemptAt(Instant.now().plusSeconds(backoffSeconds));
                    log.warn("Failed to publish outbox event {} (attempt {}), retrying in {}s",
                            event.getId(), retries, backoffSeconds, ex);
                }
                outboxRepository.save(event);
            }
        }
        return publishedCount;
    }
}
