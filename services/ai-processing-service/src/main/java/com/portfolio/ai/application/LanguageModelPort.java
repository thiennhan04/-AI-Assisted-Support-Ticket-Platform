package com.portfolio.ai.application;

import com.fasterxml.jackson.databind.JsonNode;

public interface LanguageModelPort {
    String modelId();

    GenerationResult generate(GenerationRequest request);

    default boolean supportsIdempotency() {
        return false;
    }

    record GenerationRequest(
            String systemPrompt,
            String userPrompt,
            JsonNode outputSchema,
            JsonNode input,
            boolean repairRequested,
            String requestId,
            String correlationId,
            String traceparent,
            int maxOutputTokens) {
        public GenerationRequest(
                String systemPrompt,
                String userPrompt,
                JsonNode outputSchema,
                JsonNode input,
                boolean repairRequested) {
            this(
                    systemPrompt,
                    userPrompt,
                    outputSchema,
                    input,
                    repairRequested,
                    null,
                    null,
                    null,
                    0);
        }

        public GenerationRequest forProvider(
                String requestId, String correlationId, String traceparent, int maxOutputTokens) {
            return new GenerationRequest(
                    systemPrompt,
                    userPrompt,
                    outputSchema,
                    input,
                    repairRequested,
                    requestId,
                    correlationId,
                    traceparent,
                    maxOutputTokens);
        }

        @Override
        public String toString() {
            return "GenerationRequest[content=REDACTED, repairRequested=" + repairRequested + "]";
        }
    }

    record GenerationResult(
            String output,
            int inputTokens,
            int outputTokens,
            int cachedInputTokens,
            boolean usageEstimated) {
        @Override
        public String toString() {
            return "GenerationResult[output=REDACTED]";
        }
    }
}
