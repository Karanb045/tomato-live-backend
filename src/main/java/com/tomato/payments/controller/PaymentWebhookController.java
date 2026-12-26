package com.tomato.payments.controller;
import com.tomato.payments.service.PaymentWebhookService;
import com.tomato.payments.dto.PaymentWebhookResponse;

import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/payments")
public class PaymentWebhookController {
    private final PaymentWebhookService paymentWebhookService;

    public PaymentWebhookController(PaymentWebhookService paymentWebhookService) {
        this.paymentWebhookService = paymentWebhookService;
    }

    @PostMapping("/webhook")
    public ResponseEntity<PaymentWebhookResponse> receive(
        @Parameter(name = "X-Signature", in = ParameterIn.HEADER, required = true)
        @RequestHeader(name = "X-Signature", required = false) String signature,
        @RequestBody byte[] rawBody) {
        return ResponseEntity.ok(paymentWebhookService.process(signature, rawBody));
    }
}
