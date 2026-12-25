package com.portfolio.ai.application;

import com.fasterxml.jackson.databind.JsonNode;

public interface LanguageModelPort {
    String modelId();

    String generate(GenerationRequest request);

    record GenerationRequest(
            String systemPrompt,
            String userPrompt,
            JsonNode outputSchema,
            JsonNode input,
            boolean repairRequested) {
        @Override
        public String toString() {
            return "GenerationRequest[content=REDACTED, repairRequested=" + repairRequested + "]";
        }
    }
}
