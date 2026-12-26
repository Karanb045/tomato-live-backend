package com.tomato.orders.controller;
import com.tomato.orders.service.OrderService;
import com.tomato.orders.dto.CreateOrderRequest;
import com.tomato.orders.dto.OrderResponse;
import com.tomato.orders.dto.UpdateOrderStatusRequest;

import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import com.tomato.auth.security.AuthPrincipal;
import jakarta.validation.Valid;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/orders")
public class OrderController {
    private final OrderService orderService;

    public OrderController(OrderService orderService) {
        this.orderService = orderService;
    }

    @PostMapping
    public ResponseEntity<OrderResponse> create(
        @AuthenticationPrincipal AuthPrincipal principal,
        @Parameter(name = "Idempotency-Key", in = ParameterIn.HEADER, required = true)
        @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey,
        @Valid @RequestBody CreateOrderRequest request) {
        return ResponseEntity.status(HttpStatus.CREATED)
            .body(orderService.create(principal, idempotencyKey, request));
    }

    @GetMapping("/{orderId}")
    public OrderResponse get(@PathVariable UUID orderId,
                             @AuthenticationPrincipal AuthPrincipal principal) {
        return orderService.get(orderId, principal);
    }

    @PostMapping("/{orderId}/status")
    public OrderResponse updateStatus(@PathVariable UUID orderId,
                                      @AuthenticationPrincipal AuthPrincipal principal,
                                      @Valid @RequestBody UpdateOrderStatusRequest request) {
        return orderService.transition(orderId, principal, request.status());
    }
}
