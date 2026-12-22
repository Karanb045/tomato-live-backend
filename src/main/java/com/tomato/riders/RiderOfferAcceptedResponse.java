package com.tomato.riders;

import java.util.UUID;

public record RiderOfferAcceptedResponse(UUID offerId, UUID orderId, String status) {}
