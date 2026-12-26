package com.tomato.riders.dto;

import java.util.UUID;

public record RiderOfferAcceptedResponse(UUID offerId, UUID orderId, String status) {}
