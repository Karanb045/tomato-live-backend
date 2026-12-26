package com.tomato.orders.dto;
import com.tomato.orders.domain.OrderStatus;

import java.util.UUID;

public record OrderResponse(UUID id, OrderStatus status, int total) {}
