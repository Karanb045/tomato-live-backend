package com.tomato.riders.dto;

import java.util.List;
import java.util.UUID;

public record RiderOffersResponse(List<OfferSummary> offers) {
    public record OfferSummary(UUID offerId, UUID orderId) {}
}
