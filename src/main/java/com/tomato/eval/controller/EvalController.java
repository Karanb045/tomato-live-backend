package com.tomato.eval.controller;

import com.tomato.auth.service.JwtService;
import com.tomato.shared.api.ApiException;
import com.tomato.shared.api.ErrorCode;
import com.tomato.riders.service.RiderLocationService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/eval")
public class EvalController {
    private final JdbcTemplate jdbc;
    private final JwtService jwtService;
    private final RiderLocationService locations;
    private final boolean hooksEnabled;

    public EvalController(JdbcTemplate jdbc, JwtService jwtService, RiderLocationService locations,
                          @Value("${eval.hooks-enabled:false}") boolean hooksEnabled) {
        this.jdbc = jdbc;
        this.jwtService = jwtService;
        this.locations = locations;
        this.hooksEnabled = hooksEnabled;
    }

    @PostMapping("/actors")
    @Transactional
    public EvalResponse actors(@Valid @RequestBody EvalRequest request) {
        if (!hooksEnabled) {
            throw new ApiException(HttpStatus.NOT_FOUND, ErrorCode.EVAL_DISABLED,
                "Eval hooks are disabled");
        }

        List<EvalResponse.Rider> riders = new ArrayList<>();
        for (int i = 0; i < request.riders(); i++) {
            UUID id = UUID.randomUUID();
            String username = "eval_rider_" + UUID.randomUUID();
            jdbc.update(
                "INSERT INTO app_user(id, username, role) VALUES (?, ?, 'RIDER')",
                id.toString(), username);
            jdbc.update(
                "INSERT INTO rider(id, lat, lng, capacity, current_load, reserved_load, online) " +
                "VALUES (?, ?, ?, ?, 0, 0, TRUE)",
                id.toString(), request.near().lat(), request.near().lng(),
                request.riderCapacity());
            locations.recordLocation(id, request.near().lat(), request.near().lng());
            riders.add(new EvalResponse.Rider(id, jwtService.createToken(id, "RIDER"),
                request.riderCapacity()));
        }

        List<EvalResponse.Restaurant> restaurants = new ArrayList<>();
        for (int i = 0; i < request.restaurants(); i++) {
            UUID id = UUID.randomUUID();
            String username = "eval_restaurant_" + UUID.randomUUID();
            jdbc.update(
                "INSERT INTO app_user(id, username, role) VALUES (?, ?, 'RESTAURANT')",
                id.toString(), username);
            jdbc.update(
                "INSERT INTO restaurant(id, lat, lng) VALUES (?, ?, ?)",
                id.toString(), request.near().lat(), request.near().lng());
            restaurants.add(new EvalResponse.Restaurant(id, jwtService.createToken(id, "RESTAURANT")));
        }

        List<EvalResponse.Customer> customers = new ArrayList<>();
        for (int i = 0; i < request.customers(); i++) {
            UUID id = UUID.randomUUID();
            String username = "eval_customer_" + UUID.randomUUID();
            jdbc.update(
                "INSERT INTO app_user(id, username, role) VALUES (?, ?, 'CUSTOMER')",
                id.toString(), username);
            jdbc.update("INSERT INTO customer(id, lat, lng) VALUES (?, ?, ?)",
                id.toString(), request.near().lat(), request.near().lng());
            customers.add(new EvalResponse.Customer(id, jwtService.createToken(id, "CUSTOMER")));
        }
        return new EvalResponse(riders, restaurants, customers);
    }

    public record EvalRequest(
        @Min(0) @Max(10000) int riders,
        @Min(0) @Max(10000) int restaurants,
        @Min(0) @Max(10000) int customers,
        @Valid @NotNull Near near,
        @Min(1) @Max(100) int riderCapacity) {}

    public record Near(
        @DecimalMin("-90") @DecimalMax("90") double lat,
        @DecimalMin("-180") @DecimalMax("180") double lng) {}

    public record EvalResponse(
        List<Rider> riders,
        List<Restaurant> restaurants,
        List<Customer> customers) {
        public record Rider(UUID id, String token, int capacity) {}
        public record Restaurant(UUID id, String token) {}
        public record Customer(UUID id, String token) {}
    }
}
