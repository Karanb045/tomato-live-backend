package com.tomato.shared.api;

import jakarta.servlet.http.HttpServletRequest;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.slf4j.MDC;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice
public class GlobalExceptionHandler {
    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    @ExceptionHandler(ApiException.class)
    public ResponseEntity<Map<String, Object>> handle(ApiException ex, HttpServletRequest request) {
        String requestId = requestId(request);
        return ResponseEntity.status(ex.status()).body(Map.of("error",
            new ApiError(ex.code(), ex.getMessage(), ex.details(), requestId)));
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<Map<String, Object>> validation(MethodArgumentNotValidException ex,
                                                           HttpServletRequest request) {
        Map<String, Object> details = new LinkedHashMap<>();
        for (FieldError error : ex.getBindingResult().getFieldErrors()) {
            details.put(error.getField(), error.getDefaultMessage());
        }
        String requestId = requestId(request);
        return ResponseEntity.badRequest().body(Map.of("error",
            new ApiError(ErrorCode.VALIDATION_FAILED, "Validation failed", details, requestId)));
    }

    @ExceptionHandler({HttpMessageNotReadableException.class, MethodArgumentTypeMismatchException.class,
        MissingServletRequestParameterException.class})
    public ResponseEntity<Map<String, Object>> invalidRequest(Exception ex, HttpServletRequest request) {
        String requestId = requestId(request);
        return ResponseEntity.badRequest().body(Map.of("error",
            new ApiError(ErrorCode.BAD_REQUEST, "Request is invalid", Map.of(), requestId)));
    }

    @ExceptionHandler(AuthenticationException.class)
    public ResponseEntity<Map<String, Object>> authentication(AuthenticationException ex,
                                                              HttpServletRequest request) {
        String requestId = requestId(request);
        return ResponseEntity.status(401).body(Map.of("error",
            new ApiError(ErrorCode.UNAUTHORIZED, "Authentication required", Map.of(), requestId)));
    }

    @ExceptionHandler(AccessDeniedException.class)
    public ResponseEntity<Map<String, Object>> forbidden(AccessDeniedException ex,
                                                         HttpServletRequest request) {
        String requestId = requestId(request);
        return ResponseEntity.status(403).body(Map.of("error",
            new ApiError(ErrorCode.FORBIDDEN, "Forbidden", Map.of(), requestId)));
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<Map<String, Object>> unexpected(Exception ex, HttpServletRequest request) {
        String requestId = requestId(request);
        log.error("Unhandled request failure; requestId={}", requestId, ex);
        return ResponseEntity.status(500).body(Map.of("error",
            new ApiError(ErrorCode.INTERNAL_ERROR, "Internal server error", Map.of(), requestId)));
    }

    private String requestId(HttpServletRequest request) {
        String existing = request.getHeader("X-Request-ID");
        if (existing != null && !existing.isBlank()) return existing;
        String mdc = MDC.get("requestId");
        return mdc != null ? mdc : UUID.randomUUID().toString();
    }
}
