package com.tomato.support;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.Map;

public interface ChatCompletionClient {
    JsonNode complete(Map<String, Object> request);
}
