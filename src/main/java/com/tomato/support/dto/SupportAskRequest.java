package com.tomato.support.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.UUID;

public record SupportAskRequest(
    @NotNull UUID orderId,
    @NotBlank @Size(max = 2000) String question) {
}
