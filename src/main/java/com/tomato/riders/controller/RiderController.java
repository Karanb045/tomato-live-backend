package com.tomato.riders.controller;
import com.tomato.riders.service.RiderLocationService;
import com.tomato.riders.dto.RiderLocationRequest;
import com.tomato.riders.dto.RiderLocationResponse;
import com.tomato.riders.dto.RiderOfferAcceptedResponse;
import com.tomato.riders.dto.RiderOffersResponse;

import com.tomato.auth.security.AuthPrincipal;
import com.tomato.shared.api.ApiException;
import com.tomato.shared.api.ErrorCode;
import com.tomato.dispatch.service.DispatchService;
import jakarta.validation.Valid;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/riders")
public class RiderController {
    private final RiderLocationService locations;
    private final DispatchService dispatch;

    public RiderController(RiderLocationService locations, DispatchService dispatch) {
        this.locations = locations;
        this.dispatch = dispatch;
    }

    @PostMapping("/{riderId}/location")
    public RiderLocationResponse updateLocation(
        @PathVariable UUID riderId,
        @AuthenticationPrincipal AuthPrincipal principal,
        @Valid @RequestBody RiderLocationRequest request) {
        requireOwner(riderId, principal);
        locations.recordLocation(riderId, request.lat(), request.lng());
        return new RiderLocationResponse("UPDATED");
    }

    @GetMapping("/{riderId}/offers")
    public RiderOffersResponse getOffers(
        @PathVariable UUID riderId,
        @AuthenticationPrincipal AuthPrincipal principal) {
        requireOwner(riderId, principal);
        return dispatch.getOffers(riderId);
    }

    @PostMapping("/{riderId}/offers/{offerId}/accept")
    public RiderOfferAcceptedResponse acceptOffer(
        @PathVariable UUID riderId,
        @PathVariable UUID offerId,
        @AuthenticationPrincipal AuthPrincipal principal) {
        requireOwner(riderId, principal);
        return dispatch.acceptOffer(riderId, offerId);
    }

    private void requireOwner(UUID riderId, AuthPrincipal principal) {
        if (principal == null || !"RIDER".equals(principal.role()) || !riderId.equals(principal.id())) {
            throw new ApiException(HttpStatus.FORBIDDEN, ErrorCode.FORBIDDEN,
                "Only the matching rider can perform this operation");
        }
    }
}
