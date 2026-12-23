package com.tomatolive.admin;

import com.tomatolive.auth.JwtService;
import com.tomatolive.common.ApiException;
import com.tomatolive.config.AppProperties;
import com.tomatolive.location.LocationService;
import com.tomatolive.restaurant.Restaurant;
import com.tomatolive.restaurant.RestaurantRepository;
import com.tomatolive.rider.Rider;
import com.tomatolive.rider.RiderRepository;
import com.tomatolive.user.Role;
import com.tomatolive.user.User;
import com.tomatolive.user.UserRepository;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Seeds real database and Redis GEO actors for automated evaluation when APP_EVAL_ENABLED=true.
 */
@Service
public class EvalService {

    private final AppProperties properties;
    private final UserRepository userRepository;
    private final RiderRepository riderRepository;
    private final RestaurantRepository restaurantRepository;
    private final PasswordEncoder passwordEncoder;
    private final JwtService jwtService;
    private final LocationService locationService;

    public EvalService(
            AppProperties properties,
            UserRepository userRepository,
            RiderRepository riderRepository,
            RestaurantRepository restaurantRepository,
            PasswordEncoder passwordEncoder,
            JwtService jwtService,
            LocationService locationService
    ) {
        this.properties = properties;
        this.userRepository = userRepository;
        this.riderRepository = riderRepository;
        this.restaurantRepository = restaurantRepository;
        this.passwordEncoder = passwordEncoder;
        this.jwtService = jwtService;
        this.locationService = locationService;
    }

    @Transactional
    public EvalActorsResponse seedActors(EvalActorsRequest request) {
        if (!properties.eval().hooksEnabled()) {
            throw new ApiException(HttpStatus.FORBIDDEN, "EVAL_DISABLED",
                    "Evaluation endpoint is disabled. Set APP_EVAL_ENABLED=true to enable.");
        }

        String batch = UUID.randomUUID().toString().substring(0, 8);
        String defaultHash = passwordEncoder.encode("EvalPass123!");
        double baseLat = request.near().lat();
        double baseLng = request.near().lng();

        List<EvalActorsResponse.EvalRider> riders = new ArrayList<>(request.riders());
        for (int i = 0; i < request.riders(); i++) {
            String userId = UUID.randomUUID().toString();
            String riderId = UUID.randomUUID().toString();
            User user = userRepository.save(new User(
                    userId,
                    "eval-rider-" + batch + "-" + i + "@eval.local",
                    defaultHash,
                    Role.RIDER,
                    "Eval Rider " + i
            ));
            Rider rider = riderRepository.save(new Rider(riderId, user.getId(), request.riderCapacity()));
            double lat = clampLat(baseLat + randomOffset());
            double lng = clampLng(baseLng + randomOffset());
            locationService.updateLocation(rider.getId(), lat, lng);

            String token = jwtService.generateToken(user);
            riders.add(new EvalActorsResponse.EvalRider(rider.getId(), token, rider.getMaxCapacity()));
        }

        List<EvalActorsResponse.EvalActor> restaurants = new ArrayList<>(request.restaurants());
        for (int i = 0; i < request.restaurants(); i++) {
            String userId = UUID.randomUUID().toString();
            String restId = UUID.randomUUID().toString();
            User user = userRepository.save(new User(
                    userId,
                    "eval-rest-" + batch + "-" + i + "@eval.local",
                    defaultHash,
                    Role.RESTAURANT,
                    "Eval Restaurant Owner " + i
            ));
            double lat = clampLat(baseLat + randomOffset());
            double lng = clampLng(baseLng + randomOffset());
            Restaurant rest = restaurantRepository.save(new Restaurant(
                    restId, user.getId(), "Eval Kitchen " + batch + "-" + i, lat, lng));

            String token = jwtService.generateToken(user);
            restaurants.add(new EvalActorsResponse.EvalActor(rest.getId(), token));
        }

        List<EvalActorsResponse.EvalActor> customers = new ArrayList<>(request.customers());
        for (int i = 0; i < request.customers(); i++) {
            String userId = UUID.randomUUID().toString();
            User user = userRepository.save(new User(
                    userId,
                    "eval-cust-" + batch + "-" + i + "@eval.local",
                    defaultHash,
                    Role.CUSTOMER,
                    "Eval Customer " + i
            ));
            String token = jwtService.generateToken(user);
            customers.add(new EvalActorsResponse.EvalActor(user.getId(), token));
        }

        return new EvalActorsResponse(riders, restaurants, customers);
    }

    private double randomOffset() {
        return ThreadLocalRandom.current().nextDouble(-0.005, 0.005);
    }

    private double clampLat(double lat) {
        return Math.max(-90.0, Math.min(90.0, lat));
    }

    private double clampLng(double lng) {
        return Math.max(-180.0, Math.min(180.0, lng));
    }
}
