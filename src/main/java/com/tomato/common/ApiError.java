package com.tomato.common;

import java.util.Map;

public record ApiError(ErrorCode code, String message, Map<String, Object> details, String requestId) {}
