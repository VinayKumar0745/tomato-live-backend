package com.tomatolive.dispatch;

import com.tomatolive.common.ApiException;
import com.tomatolive.config.AppProperties;
import com.tomatolive.location.LocationService;
import com.tomatolive.location.NearbyRider;
import com.tomatolive.order.DispatchOutbox;
import com.tomatolive.order.DispatchOutboxRepository;
import com.tomatolive.order.Order;
import com.tomatolive.order.OrderRepository;
import com.tomatolive.order.OrderStatus;
import com.tomatolive.restaurant.Restaurant;
import com.tomatolive.restaurant.RestaurantRepository;
import com.tomatolive.rider.Rider;
import com.tomatolive.rider.RiderRepository;
import com.tomatolive.rider.RiderService;
import com.tomatolive.tracking.TrackingPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Coordinates rider selection, 30s offer creation, expiration retries, and concurrency-safe offer acceptance.
 * Enforces strict DB lock order: orders -> rider_offers -> riders.
 */
@Service
public class DispatchService {

    private final OrderRepository orderRepository;
    private final RestaurantRepository restaurantRepository;
    private final RiderRepository riderRepository;
    private final RiderOfferRepository offerRepository;
    private final RiderAssignmentRepository assignmentRepository;
    private final DispatchOutboxRepository outboxRepository;
    private final LocationService locationService;
    private final RiderService riderService;
    private final TrackingPublisher trackingPublisher;
    private final AppProperties properties;

    public DispatchService(
            OrderRepository orderRepository,
            RestaurantRepository restaurantRepository,
            RiderRepository riderRepository,
            RiderOfferRepository offerRepository,
            RiderAssignmentRepository assignmentRepository,
            DispatchOutboxRepository outboxRepository,
            LocationService locationService,
            RiderService riderService,
            TrackingPublisher trackingPublisher,
            AppProperties properties
    ) {
        this.orderRepository = orderRepository;
        this.restaurantRepository = restaurantRepository;
        this.riderRepository = riderRepository;
        this.offerRepository = offerRepository;
        this.assignmentRepository = assignmentRepository;
        this.outboxRepository = outboxRepository;
        this.locationService = locationService;
        this.riderService = riderService;
        this.trackingPublisher = trackingPublisher;
        this.properties = properties;
    }

    @Transactional
    public Optional<RiderOffer> dispatchOrder(String orderId) {
        Order order = orderRepository.findByIdForUpdate(orderId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "ORDER_NOT_FOUND", "Order not found: " + orderId));

        if (order.getStatus() != OrderStatus.READY) {
            return Optional.empty();
        }
        if (assignmentRepository.existsByOrderId(orderId)) {
            return Optional.empty();
        }
        Instant now = Instant.now();
        if (!offerRepository.findActiveByOrderIdAndStatus(orderId, OfferStatus.PENDING, now).isEmpty()) {
            return Optional.empty();
        }

        Restaurant restaurant = restaurantRepository.findById(order.getRestaurantId())
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "RESTAURANT_NOT_FOUND", "Restaurant not found"));

        Optional<RiderOffer> created = tryOfferWithinRadius(
                orderId, restaurant.getLat(), restaurant.getLng(), properties.dispatch().searchRadiusKm(), now);
        if (created.isEmpty() && properties.dispatch().maxRadiusKm() > properties.dispatch().searchRadiusKm()) {
            created = tryOfferWithinRadius(
                    orderId, restaurant.getLat(), restaurant.getLng(), properties.dispatch().maxRadiusKm(), now);
        }
        return created;
    }

    private Optional<RiderOffer> tryOfferWithinRadius(
            String orderId, double lat, double lng, double radiusKm, Instant now
    ) {
        List<NearbyRider> candidates = locationService.findNearbyOnlineRiders(lat, lng, radiusKm);
        for (NearbyRider candidate : candidates) {
            if (offerRepository.existsByOrderIdAndRiderId(orderId, candidate.riderId())) {
                continue;
            }
            Optional<Rider> riderOpt = riderRepository.findById(candidate.riderId());
            if (riderOpt.isEmpty()) {
                continue;
            }
            Rider rider = riderOpt.get();
            if (rider.getActiveAssignments() >= rider.getMaxCapacity()) {
                continue;
            }
            Instant expiresAt = now.plusSeconds(properties.dispatch().offerTtlSeconds());
            RiderOffer offer = new RiderOffer(orderId, rider.getId(), candidate.distanceKm(), expiresAt);
            return Optional.of(offerRepository.save(offer));
        }
        return Optional.empty();
    }

    @Transactional
    public boolean expireSingleOffer(String offerId) {
        Optional<RiderOffer> refOpt = offerRepository.findById(offerId);
        if (refOpt.isEmpty()) {
            return false;
        }
        String orderId = refOpt.get().getOrderId();

        // Strict lock order: orders -> rider_offers
        Order order = orderRepository.findByIdForUpdate(orderId).orElse(null);
        RiderOffer offer = offerRepository.findByIdForUpdate(offerId).orElse(null);
        if (order == null || offer == null) {
            return false;
        }

        Instant now = Instant.now();
        if (offer.getStatus() != OfferStatus.PENDING || offer.getExpiresAt().isAfter(now)) {
            return false;
        }

        offer.setStatus(OfferStatus.EXPIRED);
        offerRepository.save(offer);

        if (order.getStatus() == OrderStatus.READY && !assignmentRepository.existsByOrderId(orderId)) {
            outboxRepository.save(new DispatchOutbox(
                    orderId,
                    "ORDER_DISPATCH_RETRY",
                    String.format("{\"orderId\":\"%s\",\"expiredOfferId\":\"%s\"}", orderId, offerId)
            ));
        }
        return true;
    }

    @Transactional(readOnly = true)
    public RiderOffersResponse getPendingOffers(String riderId, String authenticatedUserId) {
        riderService.verifyOwnership(riderId, authenticatedUserId);
        List<RiderOffersResponse.OfferItem> items = offerRepository
                .findActivePendingByRiderId(riderId, Instant.now())
                .stream()
                .map(RiderOffersResponse.OfferItem::from)
                .toList();
        return new RiderOffersResponse(items);
    }

    @Transactional
    public AcceptOfferResponse acceptOffer(String riderId, String offerId, String authenticatedUserId) {
        riderService.verifyOwnership(riderId, authenticatedUserId);

        RiderOffer offerRef = offerRepository.findById(offerId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "OFFER_NOT_FOUND", "Offer not found: " + offerId));

        // Strict lock order: orders -> rider_offers -> riders
        Order order = orderRepository.findByIdForUpdate(offerRef.getOrderId())
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "ORDER_NOT_FOUND", "Order not found"));
        RiderOffer offer = offerRepository.findByIdForUpdate(offerId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "OFFER_NOT_FOUND", "Offer not found"));
        riderRepository.findByIdForUpdate(riderId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "RIDER_NOT_FOUND", "Rider not found"));

        if (!offer.getRiderId().equals(riderId)) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "This offer does not belong to you");
        }

        Instant now = Instant.now();
        if (offer.getStatus() != OfferStatus.PENDING) {
            throw new ApiException(HttpStatus.CONFLICT, "OFFER_NOT_PENDING",
                    "Offer cannot be accepted in status " + offer.getStatus());
        }
        if (!offer.getExpiresAt().isAfter(now)) {
            throw new ApiException(HttpStatus.CONFLICT, "OFFER_EXPIRED", "Offer has expired");
        }
        if (order.getStatus() != OrderStatus.READY || assignmentRepository.existsByOrderId(order.getId())) {
            throw new ApiException(HttpStatus.CONFLICT, "ORDER_ALREADY_ASSIGNED",
                    "Order is no longer available for assignment");
        }

        int updated = riderRepository.incrementActiveAssignmentsIfAvailable(riderId);
        if (updated == 0) {
            throw new ApiException(HttpStatus.CONFLICT, "RIDER_CAPACITY_EXCEEDED",
                    "Rider has reached maximum active assignment capacity");
        }

        offer.setStatus(OfferStatus.ACCEPTED);
        offerRepository.save(offer);

        RiderAssignment assignment = assignmentRepository.saveAndFlush(new RiderAssignment(order.getId(), riderId));
        trackingPublisher.publishOrderUpdatedAfterCommit(order.getId());
        return AcceptOfferResponse.from(assignment, offer.getId());
    }
}
