package com.tomato.support.controller;
import com.tomato.support.service.SupportService;
import com.tomato.support.dto.SupportAskRequest;
import com.tomato.support.dto.SupportAskResponse;

import com.tomato.auth.security.AuthPrincipal;
import jakarta.validation.Valid;
import java.util.Map;
import java.util.UUID;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api")
public class SupportController {
    private final SupportService support;

    public SupportController(SupportService support) {
        this.support = support;
    }

    @PostMapping("/support/ask")
    public SupportAskResponse ask(
        @AuthenticationPrincipal AuthPrincipal principal,
        @Valid @RequestBody SupportAskRequest request) {
        return support.ask(principal, request.orderId(), request.question());
    }

    @GetMapping("/admin/support/delays/{orderId}")
    public Map<String, Object> classifyDelay(
        @AuthenticationPrincipal AuthPrincipal principal,
        @PathVariable UUID orderId) {
        return support.classifyForOps(principal, orderId);
    }
}
