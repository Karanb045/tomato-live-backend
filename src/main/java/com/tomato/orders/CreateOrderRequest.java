package com.tomato.orders;

import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.UUID;

public record CreateOrderRequest(
    @NotNull UUID restaurantId,
    @NotEmpty @Size(max = 50) List<@Valid Item> items,
    @NotNull @Valid DeliveryLocation deliveryLocation
) {
    public record Item(
        @NotBlank @Size(max = 255) String name,
        @NotNull @Min(1) @Max(10000) Integer qty,
        @NotNull @Min(0) Integer price
    ) {}

    public record DeliveryLocation(
        @NotNull @DecimalMin("-90.0") @DecimalMax("90.0") Double lat,
        @NotNull @DecimalMin("-180.0") @DecimalMax("180.0") Double lng
    ) {}
}
