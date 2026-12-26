package com.tomato.shared.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.web.access.AccessDeniedHandler;
import org.springframework.stereotype.Component;

@Component
public class ApiAccessDeniedHandler implements AccessDeniedHandler {
    private final ApiErrorResponseWriter writer;

    public ApiAccessDeniedHandler(ObjectMapper objectMapper) {
        this.writer = new ApiErrorResponseWriter(objectMapper);
    }

    @Override
    public void handle(HttpServletRequest request, HttpServletResponse response,
                       AccessDeniedException exception) throws IOException {
        writer.write(request, response, HttpServletResponse.SC_FORBIDDEN,
            ErrorCode.FORBIDDEN, "Forbidden");
    }
}
