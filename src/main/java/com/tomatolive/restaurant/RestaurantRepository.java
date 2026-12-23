package com.tomatolive.restaurant;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;

public interface RestaurantRepository extends JpaRepository<Restaurant, String> {

    Optional<Restaurant> findByOwnerUserId(String ownerUserId);
}
