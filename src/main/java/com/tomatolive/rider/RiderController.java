package com.tomatolive.rider;

import com.tomatolive.auth.AuthUserPrincipal;
import com.tomatolive.dispatch.AcceptOfferResponse;
import com.tomatolive.dispatch.DispatchService;
import com.tomatolive.dispatch.RiderOffersResponse;
import com.tomatolive.location.LocationService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;

@RestController
@RequestMapping("/api/riders")
@Tag(name = "Riders", description = "Rider location updates, offers, and assignment acceptance")
public class RiderController {

    private final RiderService riderService;
    private final LocationService locationService;
    private final DispatchService dispatchService;

    public RiderController(
            RiderService riderService,
            LocationService locationService,
            DispatchService dispatchService
    ) {
        this.riderService = riderService;
        this.locationService = locationService;
        this.dispatchService = dispatchService;
    }

    @PostMapping("/{id}/location")
    @PreAuthorize("hasRole('RIDER')")
    @Operation(summary = "Update the authenticated rider's current GPS coordinates in Redis GEO")
    public ResponseEntity<RiderLocationResponse> updateLocation(
            @PathVariable String id,
            @AuthenticationPrincipal AuthUserPrincipal principal,
            @Valid @RequestBody RiderLocationRequest request
    ) {
        riderService.verifyOwnership(id, principal.getUserId());
        Instant updatedAt = locationService.updateLocation(id, request.lat(), request.lng());
        return ResponseEntity.ok(new RiderLocationResponse(id, request.lat(), request.lng(), true, updatedAt));
    }

    @GetMapping("/{id}/offers")
    @PreAuthorize("hasRole('RIDER')")
    @Operation(summary = "List active pending offers for the authenticated rider")
    public ResponseEntity<RiderOffersResponse> getOffers(
            @PathVariable String id,
            @AuthenticationPrincipal AuthUserPrincipal principal
    ) {
        return ResponseEntity.ok(dispatchService.getPendingOffers(id, principal.getUserId()));
    }

    @PostMapping("/{id}/offers/{offerId}/accept")
    @PreAuthorize("hasRole('RIDER')")
    @Operation(summary = "Accept a pending offer atomically enforcing order exclusivity and rider capacity")
    public ResponseEntity<AcceptOfferResponse> acceptOffer(
            @PathVariable String id,
            @PathVariable String offerId,
            @AuthenticationPrincipal AuthUserPrincipal principal
    ) {
        return ResponseEntity.ok(dispatchService.acceptOffer(id, offerId, principal.getUserId()));
    }
}
