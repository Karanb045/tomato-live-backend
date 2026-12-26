package com.tomato.orders.dto;
import com.tomato.orders.domain.OrderStatus;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import jakarta.validation.constraints.NotNull;

@JsonIgnoreProperties(ignoreUnknown = true)
public record UpdateOrderStatusRequest(
    @NotNull @JsonAlias({"new_status", "newStatus"}) OrderStatus status) {}
