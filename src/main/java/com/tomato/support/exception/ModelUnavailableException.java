package com.tomato.support.exception;
import com.tomato.support.domain.SupportFallbackReason;

import java.net.SocketTimeoutException;
import java.net.http.HttpTimeoutException;

public class ModelUnavailableException extends RuntimeException {
    private final SupportFallbackReason fallbackReason;

    public ModelUnavailableException() {
        this(SupportFallbackReason.MODEL_UNAVAILABLE);
    }

    public ModelUnavailableException(Throwable cause) {
        this(timeoutCause(cause) ? SupportFallbackReason.TIMEOUT
            : SupportFallbackReason.MODEL_UNAVAILABLE, cause);
    }

    public ModelUnavailableException(SupportFallbackReason fallbackReason) {
        this(fallbackReason, null);
    }

    private ModelUnavailableException(SupportFallbackReason fallbackReason, Throwable cause) {
        super("Language model is unavailable", cause);
        this.fallbackReason = fallbackReason;
    }

    public SupportFallbackReason fallbackReason() {
        return fallbackReason;
    }

    private static boolean timeoutCause(Throwable cause) {
        for (Throwable current = cause; current != null; current = current.getCause()) {
            if (current instanceof HttpTimeoutException || current instanceof SocketTimeoutException) {
                return true;
            }
        }
        return false;
    }
}
