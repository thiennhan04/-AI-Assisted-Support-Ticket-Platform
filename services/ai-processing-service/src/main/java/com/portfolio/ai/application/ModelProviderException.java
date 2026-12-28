package com.portfolio.ai.application;

import java.util.Set;

/** Only safe codes cross the provider boundary; never retain remote response bodies. */
public class ModelProviderException extends RuntimeException {
    private final String code;
    private final boolean retryable;
    private final boolean requestMayHaveBeenSent;
    private final boolean providerCalled;

    public ModelProviderException(
            String code,
            boolean retryable,
            boolean requestMayHaveBeenSent,
            boolean providerCalled) {
        super(code);
        this.code = code;
        this.retryable = retryable;
        this.requestMayHaveBeenSent = requestMayHaveBeenSent;
        this.providerCalled = providerCalled;
    }

    public String code() {
        return code;
    }

    public boolean retryable() {
        return retryable;
    }

    public boolean requestMayHaveBeenSent() {
        return requestMayHaveBeenSent;
    }

    public boolean providerCalled() {
        return providerCalled;
    }

    public static ModelProviderException blocked(String code) {
        return new ModelProviderException(code, false, false, false);
    }

    public static boolean isRetryableCode(String code) {
        return Set.of(
                        "AI_MODEL_UNAVAILABLE",
                        "AI_MODEL_TIMEOUT",
                        "AI_MODEL_RATE_LIMITED",
                        "AI_MODEL_CIRCUIT_OPEN",
                        "AI_MODEL_BUSY",
                        "AI_BUDGET_UNAVAILABLE")
                .contains(code);
    }
}
