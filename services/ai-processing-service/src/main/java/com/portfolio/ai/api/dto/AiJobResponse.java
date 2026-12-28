package com.portfolio.ai.api.dto;

import com.fasterxml.jackson.databind.JsonNode;
import com.portfolio.ai.domain.AiJob;
import com.portfolio.ai.domain.AiJobStatus;
import com.portfolio.ai.domain.AiJobType;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

public record AiJobResponse(
        UUID jobId,
        UUID tenantId,
        AiJobType jobType,
        String subjectType,
        UUID subjectId,
        AiJobStatus status,
        UUID requestedBy,
        String correlationId,
        int attemptCount,
        JsonNode output,
        String errorCode,
        Instant createdAt,
        Instant startedAt,
        Instant completedAt,
        String promptVersion,
        String promptChecksum,
        String model,
        int modelCallCount,
        long modelLatencyMs,
        int providerAttemptCount,
        long inputTokens,
        long outputTokens,
        long cachedInputTokens,
        BigDecimal estimatedCostUsd,
        boolean usageEstimated) {
    public static AiJobResponse from(AiJob job) {
        return new AiJobResponse(
                job.getId(),
                job.getTenantId(),
                job.getJobType(),
                job.getSubjectType(),
                job.getSubjectId(),
                job.getStatus(),
                job.getRequestedBy(),
                job.getCorrelationId(),
                job.getAttemptCount(),
                job.getOutputPayload(),
                job.getErrorCode(),
                job.getCreatedAt(),
                job.getStartedAt(),
                job.getCompletedAt(),
                job.getPromptVersion(),
                job.getPromptChecksum(),
                job.getModel(),
                job.getModelCallCount(),
                job.getModelLatencyMs(),
                job.getProviderAttemptCount(),
                job.getInputTokens(),
                job.getOutputTokens(),
                job.getCachedInputTokens(),
                job.getEstimatedCostUsd(),
                job.isUsageEstimated());
    }
}
