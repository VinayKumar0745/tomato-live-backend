package com.tomatolive.tracking;

import com.tomatolive.auth.AuthUserPrincipal;
import com.tomatolive.common.ApiException;
import com.tomatolive.dispatch.RiderAssignment;
import com.tomatolive.dispatch.RiderAssignmentRepository;
import com.tomatolive.location.LocationService;
import com.tomatolive.location.RiderLocationMetadata;
import com.tomatolive.order.Order;
import com.tomatolive.order.OrderRepository;
import com.tomatolive.order.OrderStatus;
import com.tomatolive.restaurant.Restaurant;
import com.tomatolive.restaurant.RestaurantRepository;
import com.tomatolive.user.Role;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Manages active SSE connections per orderId, sends initial DB snapshots,
 * pushes live Redis Pub/Sub updates, emits periodic heartbeats, and cleans up on disconnect.
 */
@Service
public class TrackingService {

    private static final Logger log = LoggerFactory.getLogger(TrackingService.class);
    private static final long SSE_TIMEOUT_MS = 300_000L;

    private final OrderRepository orderRepository;
    private final RestaurantRepository restaurantRepository;
    private final RiderAssignmentRepository assignmentRepository;
    private final LocationService locationService;
    private final EtaService etaService;

    private final Map<String, CopyOnWriteArrayList<SseEmitter>> emittersByOrderId = new ConcurrentHashMap<>();

    public TrackingService(
            OrderRepository orderRepository,
            RestaurantRepository restaurantRepository,
            RiderAssignmentRepository assignmentRepository,
            LocationService locationService,
            EtaService etaService
    ) {
        this.orderRepository = orderRepository;
        this.restaurantRepository = restaurantRepository;
        this.assignmentRepository = assignmentRepository;
        this.locationService = locationService;
        this.etaService = etaService;
    }

    @Transactional(readOnly = true)
    public SseEmitter subscribe(String orderId, AuthUserPrincipal actor) {
        Order order = orderRepository.findById(orderId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "ORDER_NOT_FOUND", "Order not found"));

        if (actor.getRole() != Role.ADMIN
                && !(actor.getRole() == Role.CUSTOMER && order.getCustomerId().equals(actor.getUserId()))) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "You are not authorized to track this order");
        }

        SseEmitter emitter = new SseEmitter(SSE_TIMEOUT_MS);
        emittersByOrderId.computeIfAbsent(orderId, k -> new CopyOnWriteArrayList<>()).add(emitter);

        emitter.onCompletion(() -> removeEmitter(orderId, emitter));
        emitter.onTimeout(() -> {
            removeEmitter(orderId, emitter);
            emitter.complete();
        });
        emitter.onError(ex -> removeEmitter(orderId, emitter));

        TrackingEvent snapshot = buildTrackingEvent(order);
        try {
            emitter.send(SseEmitter.event()
                    .name("SNAPSHOT")
                    .data(snapshot, MediaType.APPLICATION_JSON));
            if (isTerminal(order.getStatus())) {
                emitter.complete();
                removeEmitter(orderId, emitter);
            }
        } catch (IOException ex) {
            removeEmitter(orderId, emitter);
            emitter.completeWithError(ex);
        }

        return emitter;
    }

    @Transactional(readOnly = true)
    public void pushOrderUpdate(String orderId) {
        CopyOnWriteArrayList<SseEmitter> emitters = emittersByOrderId.get(orderId);
        if (emitters == null || emitters.isEmpty()) {
            return;
        }

        Optional<Order> orderOpt = orderRepository.findById(orderId);
        if (orderOpt.isEmpty()) {
            return;
        }
        Order order = orderOpt.get();
        TrackingEvent event = buildTrackingEvent(order);
        boolean terminal = isTerminal(order.getStatus());
        String eventName = terminal ? "FINAL_UPDATE" : "TRACKING_UPDATE";

        for (SseEmitter emitter : emitters) {
            try {
                emitter.send(SseEmitter.event()
                        .name(eventName)
                        .data(event, MediaType.APPLICATION_JSON));
                if (terminal) {
                    emitter.complete();
                    removeEmitter(orderId, emitter);
                }
            } catch (IOException | IllegalStateException ex) {
                removeEmitter(orderId, emitter);
            }
        }
    }

    @Scheduled(fixedDelay = 15000)
    public void sendHeartbeats() {
        for (Map.Entry<String, CopyOnWriteArrayList<SseEmitter>> entry : emittersByOrderId.entrySet()) {
            String orderId = entry.getKey();
            for (SseEmitter emitter : entry.getValue()) {
                try {
                    emitter.send(SseEmitter.event().name("HEARTBEAT").data("ping"));
                } catch (IOException | IllegalStateException ex) {
                    removeEmitter(orderId, emitter);
                }
            }
        }
    }

    public int getActiveConnectionCount(String orderId) {
        CopyOnWriteArrayList<SseEmitter> list = emittersByOrderId.get(orderId);
        return list == null ? 0 : list.size();
    }

    public TrackingEvent buildTrackingEvent(Order order) {
        Instant now = Instant.now();
        Optional<RiderAssignment> assignmentOpt = assignmentRepository.findByOrderId(order.getId());

        TrackingEvent.RiderInfo riderInfo = null;
        RiderLocationMetadata riderLoc = null;

        if (assignmentOpt.isPresent()) {
            String riderId = assignmentOpt.get().getRiderId();
            riderLoc = locationService.getLatestLocation(riderId).orElse(null);
            if (riderLoc != null) {
                riderInfo = new TrackingEvent.RiderInfo(riderId, riderLoc.lat(), riderLoc.lng());
            } else {
                riderInfo = new TrackingEvent.RiderInfo(riderId, null, null);
            }
        }

        Restaurant restaurant = restaurantRepository.findById(order.getRestaurantId()).orElse(null);
        EtaService.EtaResult eta = restaurant != null
                ? etaService.calculateEta(order, restaurant, riderLoc, now)
                : new EtaService.EtaResult(null, null);

        return new TrackingEvent(
                order.getId(),
                order.getStatus(),
                riderInfo,
                eta.etaMinutes(),
                eta.distanceKm(),
                now
        );
    }

    private void removeEmitter(String orderId, SseEmitter emitter) {
        emittersByOrderId.computeIfPresent(orderId, (k, list) -> {
            list.remove(emitter);
            return list.isEmpty() ? null : list;
        });
    }

    private boolean isTerminal(OrderStatus status) {
        return status == OrderStatus.DELIVERED || status == OrderStatus.CANCELLED;
    }
}
