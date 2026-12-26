package com.tomato.support.infrastructure;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.Map;

public interface ChatCompletionClient {
    JsonNode complete(Map<String, Object> request);
}
