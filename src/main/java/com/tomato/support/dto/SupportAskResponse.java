package com.tomato.support.dto;
import com.tomato.support.service.SupportFallbackCheck;
import com.tomato.support.domain.SupportFallbackReason;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.Map;

@JsonInclude(JsonInclude.Include.ALWAYS)
public record SupportAskResponse(
    String answer,
    Map<String, Object> facts,
    String mode,
    SupportFallbackReason fallbackReason,
    SupportFallbackCheck fallbackCheck) {
}
