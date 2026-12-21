package com.tomato.orders;

import java.util.UUID;

public record OrderResponse(UUID id, OrderStatus status, int total) {}
