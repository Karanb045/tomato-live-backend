package com.tomato.eval;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.tomato.auth.JwtService;
import com.tomato.common.ApiException;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

class EvalControllerTest {
    @Test
    void disabledHooksAreRejectedWithoutCreatingActors() {
        JdbcTemplate jdbc = org.mockito.Mockito.mock(JdbcTemplate.class);
        JwtService jwt = new JwtService("test-secret-at-least-32-bytes-long", 60);
        EvalController controller = new EvalController(jdbc, jwt, false);
        EvalController.EvalRequest request = new EvalController.EvalRequest(
            1, 1, 1, new EvalController.Near(12.9716, 77.5946), 2);

        ApiException ex = assertThrows(ApiException.class, () -> controller.actors(request));

        assertEquals(com.tomato.common.ErrorCode.EVAL_DISABLED, ex.code());
        org.mockito.Mockito.verifyNoInteractions(jdbc);
    }
}
