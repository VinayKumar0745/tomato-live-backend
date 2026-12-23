package com.tomatolive.dispatch;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.List;

/**
 * Periodically expires 30-second PENDING offers and triggers next-rider dispatch retries.
 */
@Component
public class OfferExpirationWorker {

    private final RiderOfferRepository offerRepository;
    private final DispatchService dispatchService;

    public OfferExpirationWorker(RiderOfferRepository offerRepository, DispatchService dispatchService) {
        this.offerRepository = offerRepository;
        this.dispatchService = dispatchService;
    }

    @Scheduled(fixedDelay = 2000)
    public int expirePendingOffers() {
        List<String> expiredIds = offerRepository.findExpiredPendingOfferIds(Instant.now());
        int count = 0;
        for (String offerId : expiredIds) {
            if (dispatchService.expireSingleOffer(offerId)) {
                count++;
            }
        }
        return count;
    }
}
