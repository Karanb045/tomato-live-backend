package com.tomato.tracking.controller;
import com.tomato.tracking.service.TrackingService;

import com.tomato.auth.security.AuthPrincipal;
import com.tomato.shared.api.ApiException;
import com.tomato.shared.api.ErrorCode;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@RestController
@RequestMapping("/api/orders")
public class TrackingController {
    private final TrackingService tracking;

    public TrackingController(TrackingService tracking) {
        this.tracking = tracking;
    }

    @GetMapping(value = "/{orderId}/track", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter track(@PathVariable UUID orderId,
                            @AuthenticationPrincipal AuthPrincipal principal) {
        if (principal == null) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, ErrorCode.UNAUTHORIZED,
                "Authentication required");
        }
        if (!"ADMIN".equals(principal.role())
            && (!"CUSTOMER".equals(principal.role()) || !tracking.isCustomerOwner(orderId, principal.id()))) {
            throw new ApiException(HttpStatus.FORBIDDEN, ErrorCode.FORBIDDEN,
                "Only the order customer and admins may track this order");
        }
        return tracking.subscribe(orderId);
    }
}
