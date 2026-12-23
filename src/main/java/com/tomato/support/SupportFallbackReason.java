package com.tomato.support;

public enum SupportFallbackReason {
    LLM_NOT_CONFIGURED,
    RATE_LIMIT_OR_QUOTA,
    TIMEOUT,
    TOOL_CALL_ERROR,
    ANSWER_CONTRADICTS_FACTS,
    MODEL_UNAVAILABLE
}
