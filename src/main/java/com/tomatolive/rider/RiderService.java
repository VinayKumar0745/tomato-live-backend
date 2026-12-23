package com.tomatolive.rider;

import com.tomatolive.common.ApiException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class RiderService {

    private final RiderRepository riderRepository;

    public RiderService(RiderRepository riderRepository) {
        this.riderRepository = riderRepository;
    }

    @Transactional(readOnly = true)
    public Rider getById(String riderId) {
        return riderRepository.findById(riderId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "RIDER_NOT_FOUND", "Rider not found: " + riderId));
    }

    @Transactional(readOnly = true)
    public Rider verifyOwnership(String riderId, String authenticatedUserId) {
        Rider rider = getById(riderId);
        if (!rider.getUserId().equals(authenticatedUserId)) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "You can only access or update your own rider profile");
        }
        return rider;
    }
}
