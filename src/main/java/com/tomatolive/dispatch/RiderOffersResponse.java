package com.tomatolive.dispatch;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;

/**
 * Exact response contract for GET /api/riders/{id}/offers.
 */
public record RiderOffersResponse(List<OfferItem> offers) {

    public record OfferItem(
            @JsonProperty("offer_id") String offerId,
            @JsonProperty("order_id") String orderId
    ) {
        public static OfferItem from(RiderOffer offer) {
            return new OfferItem(offer.getId(), offer.getOrderId());
        }
    }
}
