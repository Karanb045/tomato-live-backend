package com.tomato.shared.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.stereotype.Component;

@Component
public class ApiAuthenticationEntryPoint implements AuthenticationEntryPoint {
    private final ApiErrorResponseWriter writer;

    public ApiAuthenticationEntryPoint(ObjectMapper objectMapper) {
        this.writer = new ApiErrorResponseWriter(objectMapper);
    }

    @Override
    public void commence(HttpServletRequest request, HttpServletResponse response,
                         AuthenticationException exception) throws IOException {
        writer.write(request, response, HttpServletResponse.SC_UNAUTHORIZED,
            ErrorCode.UNAUTHORIZED, "Authentication required");
    }
}

