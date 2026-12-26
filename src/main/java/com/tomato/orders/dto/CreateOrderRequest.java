package com.tomato.orders.dto;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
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

@JsonIgnoreProperties(ignoreUnknown = true)
public record CreateOrderRequest(
    @NotNull @JsonAlias("restaurantId") UUID restaurantId,
    @NotEmpty @Size(max = 50) List<@Valid Item> items,
    @JsonAlias("deliveryLocation") @Valid DeliveryLocation deliveryLocation
) {
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Item(
        @NotBlank @Size(max = 255) String name,
        @JsonAlias("quantity") @Min(1) @Max(10000) Integer qty,
        @NotNull @Min(0) @JsonAlias("unit_price") Integer price
    ) {
        public Item {
            if (qty == null) {
                qty = 1;
            }
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record DeliveryLocation(
        @NotNull @DecimalMin("-90.0") @DecimalMax("90.0") Double lat,
        @NotNull @DecimalMin("-180.0") @DecimalMax("180.0") Double lng
    ) {}
}
