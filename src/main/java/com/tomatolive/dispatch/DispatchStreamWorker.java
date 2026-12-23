package com.tomatolive.dispatch;

import com.tomatolive.config.AppProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.stream.Consumer;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.PendingMessage;
import org.springframework.data.redis.connection.stream.PendingMessages;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.connection.stream.StreamReadOptions;
import org.springframework.data.redis.connection.stream.StreamRecords;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Consumes READY order events from Redis Stream {@code dispatch:orders} using consumer group
 * {@code dispatch-workers}, acknowledges only after DB commit, and recovers stale pending messages.
 */
@Service
public class DispatchStreamWorker {

    private static final Logger log = LoggerFactory.getLogger(DispatchStreamWorker.class);

    private final StringRedisTemplate stringRedisTemplate;
    private final DispatchService dispatchService;
    private final int maxRetries;
    private final String workerId = "worker-" + UUID.randomUUID().toString().substring(0, 8);

    public DispatchStreamWorker(
            StringRedisTemplate stringRedisTemplate,
            DispatchService dispatchService,
            AppProperties properties
    ) {
        this.stringRedisTemplate = stringRedisTemplate;
        this.dispatchService = dispatchService;
        this.maxRetries = properties.dispatch().maxRetries();
    }

    public void ensureConsumerGroup() {
        try {
            if (Boolean.FALSE.equals(stringRedisTemplate.hasKey(OutboxRelayService.DISPATCH_STREAM_KEY))) {
                stringRedisTemplate.opsForStream().createGroup(
                        OutboxRelayService.DISPATCH_STREAM_KEY,
                        ReadOffset.from("0-0"),
                        OutboxRelayService.DISPATCH_CONSUMER_GROUP
                );
            } else {
                stringRedisTemplate.opsForStream().createGroup(
                        OutboxRelayService.DISPATCH_STREAM_KEY,
                        ReadOffset.from("0-0"),
                        OutboxRelayService.DISPATCH_CONSUMER_GROUP
                );
            }
        } catch (Exception ex) {
            // BUSYGROUP Consumer Group name already exists is expected on subsequent calls
            if (ex.getMessage() == null || !ex.getMessage().contains("BUSYGROUP")) {
                log.debug("Consumer group initialization note: {}", ex.getMessage());
            }
        }
    }

    @Scheduled(fixedDelay = 500)
    @SuppressWarnings("unchecked")
    public int pollAndProcess() {
        try {
            ensureConsumerGroup();
            List<MapRecord<String, Object, Object>> records = stringRedisTemplate.opsForStream().read(
                    Consumer.from(OutboxRelayService.DISPATCH_CONSUMER_GROUP, workerId),
                    StreamReadOptions.empty().count(10),
                    StreamOffset.create(OutboxRelayService.DISPATCH_STREAM_KEY, ReadOffset.lastConsumed())
            );
            if (records == null || records.isEmpty()) {
                return 0;
            }
            int processed = 0;
            for (MapRecord<String, Object, Object> record : records) {
                if (processRecord(record)) {
                    processed++;
                }
            }
            return processed;
        } catch (Exception ex) {
            log.warn("Dispatch stream poll error (will retry): {}", ex.getMessage());
            return 0;
        }
    }

    @Scheduled(fixedDelay = 5000)
    public int recoverPendingMessages() {
        return recoverPendingMessages(Duration.ofSeconds(30));
    }

    public int recoverPendingMessages(Duration minIdleTime) {
        try {
            ensureConsumerGroup();
            PendingMessages pending = stringRedisTemplate.opsForStream().pending(
                    OutboxRelayService.DISPATCH_STREAM_KEY,
                    OutboxRelayService.DISPATCH_CONSUMER_GROUP,
                    Range.unbounded(),
                    50L
            );
            if (pending == null || pending.isEmpty()) {
                return 0;
            }

            int recovered = 0;
            for (PendingMessage msg : pending) {
                if (msg.getElapsedTimeSinceLastDelivery().compareTo(minIdleTime) < 0) {
                    continue;
                }
                List<MapRecord<String, Object, Object>> claimed = stringRedisTemplate.opsForStream().claim(
                        OutboxRelayService.DISPATCH_STREAM_KEY,
                        OutboxRelayService.DISPATCH_CONSUMER_GROUP,
                        workerId,
                        minIdleTime,
                        msg.getId()
                );
                if (claimed == null || claimed.isEmpty()) {
                    continue;
                }
                for (MapRecord<String, Object, Object> record : claimed) {
                    if (msg.getTotalDeliveryCount() > maxRetries) {
                        moveToDeadLetter(record, "Exceeded max retries (" + maxRetries + ")");
                        acknowledge(record);
                        recovered++;
                    } else if (processRecord(record)) {
                        recovered++;
                    }
                }
            }
            return recovered;
        } catch (Exception ex) {
            log.warn("Pending message recovery error: {}", ex.getMessage());
            return 0;
        }
    }

    private boolean processRecord(MapRecord<String, Object, Object> record) {
        Object orderIdObj = record.getValue().get("orderId");
        if (orderIdObj == null) {
            moveToDeadLetter(record, "Missing orderId field");
            acknowledge(record);
            return false;
        }
        String orderId = orderIdObj.toString();
        try {
            dispatchService.dispatchOrder(orderId);
            acknowledge(record);
            return true;
        } catch (Exception ex) {
            log.error("Failed to dispatch order {} from stream record {} (leaving pending for recovery)",
                    orderId, record.getId(), ex);
            return false;
        }
    }

    private void acknowledge(MapRecord<String, Object, Object> record) {
        stringRedisTemplate.opsForStream().acknowledge(
                OutboxRelayService.DISPATCH_STREAM_KEY,
                OutboxRelayService.DISPATCH_CONSUMER_GROUP,
                record.getId()
        );
    }

    private void moveToDeadLetter(MapRecord<String, Object, Object> record, String reason) {
        Map<String, String> dlqPayload = new HashMap<>();
        record.getValue().forEach((k, v) -> dlqPayload.put(k.toString(), v != null ? v.toString() : ""));
        dlqPayload.put("originalRecordId", record.getId().getValue());
        dlqPayload.put("reason", reason);
        stringRedisTemplate.opsForStream().add(
                StreamRecords.string(dlqPayload).withStreamKey(OutboxRelayService.DISPATCH_DLQ_STREAM_KEY)
        );
        log.error("Moved stream record {} to DLQ {}: {}", record.getId(), OutboxRelayService.DISPATCH_DLQ_STREAM_KEY, reason);
    }
}
