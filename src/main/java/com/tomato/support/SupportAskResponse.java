package com.tomato.support;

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
