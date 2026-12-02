package com.portfolio.ai.api.dto;

import com.fasterxml.jackson.databind.JsonNode;
import com.portfolio.ai.domain.AiJobType;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import java.util.UUID;

public record CreateAiJobRequest(
        @NotNull UUID jobId,
        @NotNull UUID tenantId,
        @NotNull AiJobType jobType,
        @NotNull @Pattern(regexp = "TICKET") String subjectType,
        @NotNull UUID subjectId,
        @NotNull JsonNode input,
        @NotNull UUID requestedBy,
        @NotNull @Pattern(regexp = "[A-Za-z0-9._:-]{1,128}") String correlationId) {
    @Override
    public String toString() {
        return "CreateAiJobRequest[jobId=" + jobId + ", jobType=" + jobType + ", input=REDACTED]";
    }
}
