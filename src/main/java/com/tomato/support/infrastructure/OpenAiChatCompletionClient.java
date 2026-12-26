package com.tomato.support.infrastructure;
import com.tomato.support.domain.SupportFallbackReason;
import com.tomato.support.exception.ModelUnavailableException;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class OpenAiChatCompletionClient implements ChatCompletionClient {
    private final ObjectMapper objectMapper;
    private final String baseUrl;
    private final String model;
    private final String apiKey;
    private final HttpClient httpClient;

    public OpenAiChatCompletionClient(
        ObjectMapper objectMapper,
        @Value("${llm.base-url:}") String baseUrl,
        @Value("${llm.model:}") String model,
        @Value("${llm.api-key:}") String apiKey) {
        this.objectMapper = objectMapper;
        this.baseUrl = baseUrl;
        this.model = model;
        this.apiKey = apiKey;
        this.httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(3))
            .build();
    }

    @Override
    public JsonNode complete(Map<String, Object> request) {
        if (baseUrl.isBlank() || model.isBlank() || apiKey.isBlank()) {
            throw new ModelUnavailableException(SupportFallbackReason.LLM_NOT_CONFIGURED);
        }

        try {
            String endpoint = baseUrl.replaceAll("/+$", "") + "/chat/completions";
            HttpRequest httpRequest = HttpRequest.newBuilder(URI.create(endpoint))
                .timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + apiKey)
                .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(
                    Map.of("model", model, "messages", request.get("messages"),
                        "tools", request.get("tools"), "tool_choice", "auto",
                        "temperature", 0.1))))
                .build();
            HttpResponse<String> response = httpClient.send(
                httpRequest, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw new ModelUnavailableException(
                    classifyProviderFailure(response.statusCode(), response.body()));
            }
            JsonNode choices = objectMapper.readTree(response.body()).path("choices");
            if (!choices.isArray() || choices.isEmpty()) {
                throw new ModelUnavailableException();
            }
            return choices.get(0).path("message");
        } catch (ModelUnavailableException ex) {
            throw ex;
        } catch (IOException ex) {
            throw new ModelUnavailableException(ex);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new ModelUnavailableException(ex);
        } catch (IllegalArgumentException ex) {
            throw new ModelUnavailableException();
        } catch (RuntimeException ex) {
            throw new ModelUnavailableException();
        }
    }

    private SupportFallbackReason classifyProviderFailure(int statusCode, String body) {
        if (statusCode == 429) {
            return SupportFallbackReason.RATE_LIMIT_OR_QUOTA;
        }
        try {
            JsonNode error = objectMapper.readTree(body).path("error");
            String code = error.path("code").asText("").toUpperCase(java.util.Locale.ROOT);
            String status = error.path("status").asText("").toUpperCase(java.util.Locale.ROOT);
            String message = error.path("message").asText("");
            if (code.equals("429") || status.contains("RESOURCE_EXHAUSTED")
                || code.contains("QUOTA") || code.contains("RATE_LIMIT")
                || message.matches("(?is).*\\b(quota|rate[ -]?limit|resource exhausted)\\b.*")) {
                return SupportFallbackReason.RATE_LIMIT_OR_QUOTA;
            }
        } catch (IOException ignored) {
            return SupportFallbackReason.MODEL_UNAVAILABLE;
        }
        return SupportFallbackReason.MODEL_UNAVAILABLE;
    }
}
