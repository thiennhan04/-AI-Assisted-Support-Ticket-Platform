package com.portfolio.ai.domain;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.PostLoad;
import jakarta.persistence.PostPersist;
import jakarta.persistence.Table;
import jakarta.persistence.Transient;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;
import org.springframework.data.domain.Persistable;

@Entity
@Table(name = "ai_job", schema = "ai")
public class AiJob implements Persistable<UUID> {
    @Id private UUID id;

    @Column(nullable = false, updatable = false)
    private UUID tenantId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, updatable = false)
    private AiJobType jobType;

    @Column(nullable = false, updatable = false)
    private String subjectType;

    @Column(nullable = false, updatable = false)
    private UUID subjectId;

    @Column(nullable = false, updatable = false, length = 64)
    private String inputHash;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(nullable = false, updatable = false, columnDefinition = "jsonb")
    private JsonNode inputPayload;

    @Column(nullable = false, updatable = false)
    private UUID requestedBy;

    @Column(nullable = false, updatable = false, length = 128)
    private String correlationId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private AiJobStatus status;

    @Column(nullable = false)
    private int attemptCount;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(columnDefinition = "jsonb")
    private JsonNode outputPayload;

    @Column(length = 100)
    private String errorCode;

    @Column(nullable = false, updatable = false)
    private Instant createdAt;

    private Instant startedAt;
    private Instant completedAt;

    private UUID promptTemplateId;
    private String promptVersion;
    private String promptChecksum;
    private String model;
    private String systemPrompt;
    private String userPromptTemplate;

    @JdbcTypeCode(SqlTypes.JSON)
    private JsonNode outputSchema;

    private int modelCallCount;
    private long modelLatencyMs;
    private int providerAttemptCount;
    private long inputTokens;
    private long outputTokens;
    private long cachedInputTokens;
    private BigDecimal estimatedCostUsd = BigDecimal.ZERO;
    private boolean usageEstimated;

    @Transient private boolean newJob = true;

    protected AiJob() {}

    public static AiJob create(
            UUID id,
            UUID tenantId,
            AiJobType jobType,
            UUID subjectId,
            String inputHash,
            JsonNode input,
            UUID requestedBy,
            String correlationId,
            Instant now) {
        var job = new AiJob();
        job.id = id;
        job.tenantId = tenantId;
        job.jobType = jobType;
        job.subjectType = "TICKET";
        job.subjectId = subjectId;
        job.inputHash = inputHash;
        job.inputPayload = input.deepCopy();
        job.requestedBy = requestedBy;
        job.correlationId = correlationId;
        job.status = AiJobStatus.QUEUED;
        job.createdAt = now;
        return job;
    }

    public void start(Instant now) {
        if (status != AiJobStatus.QUEUED) {
            throw invalidTransition();
        }
        status = AiJobStatus.RUNNING;
        attemptCount++;
        startedAt = now;
    }

    public void startWithPrompt(AnalysisPrompt prompt, String modelId, Instant now) {
        start(now);
        promptTemplateId = prompt.getId();
        promptVersion = prompt.getVersion();
        promptChecksum = prompt.getChecksum();
        systemPrompt = prompt.getSystemTemplate();
        userPromptTemplate = prompt.getUserTemplate();
        outputSchema = prompt.getOutputSchema();
        model = modelId;
    }

    public void recordModelUsage(int callCount, long elapsedMs) {
        if (status != AiJobStatus.RUNNING || callCount < 0 || callCount > 2 || elapsedMs < 0) {
            throw invalidTransition();
        }
        modelCallCount = callCount;
        modelLatencyMs = elapsedMs;
    }

    public String getPromptVersion() {
        return promptVersion;
    }

    public void recordProviderUsage(
            int attempts,
            long input,
            long output,
            long cached,
            BigDecimal cost,
            boolean estimated) {
        if (status != AiJobStatus.RUNNING
                || attempts < 0
                || input < 0
                || output < 0
                || cached < 0
                || cached > input
                || cost == null
                || cost.signum() < 0) {
            throw invalidTransition();
        }
        providerAttemptCount = attempts;
        inputTokens = input;
        outputTokens = output;
        cachedInputTokens = cached;
        estimatedCostUsd = cost;
        usageEstimated = estimated;
    }

    public int getProviderAttemptCount() {
        return providerAttemptCount;
    }

    public long getInputTokens() {
        return inputTokens;
    }

    public long getOutputTokens() {
        return outputTokens;
    }

    public long getCachedInputTokens() {
        return cachedInputTokens;
    }

    public BigDecimal getEstimatedCostUsd() {
        return estimatedCostUsd;
    }

    public boolean isUsageEstimated() {
        return usageEstimated;
    }

    public String getPromptChecksum() {
        return promptChecksum;
    }

    public String getModel() {
        return model;
    }

    public String getSystemPrompt() {
        return systemPrompt;
    }

    public String getUserPromptTemplate() {
        return userPromptTemplate;
    }

    public JsonNode getOutputSchema() {
        return outputSchema == null ? null : outputSchema.deepCopy();
    }

    public int getModelCallCount() {
        return modelCallCount;
    }

    public long getModelLatencyMs() {
        return modelLatencyMs;
    }

    public void succeed(JsonNode result, Instant now) {
        if (result == null || !result.isObject() || result.isEmpty()) {
            throw new AiJobException(
                    "INVALID_JOB_OUTPUT", 400, "Job output must be a non-empty object");
        }
        if (status == AiJobStatus.SUCCEEDED && Objects.equals(outputPayload, result)) {
            return;
        }
        if (status != AiJobStatus.RUNNING) {
            throw invalidTransition();
        }
        status = AiJobStatus.SUCCEEDED;
        outputPayload = result.deepCopy();
        completedAt = now;
    }

    public void fail(String code, Instant now) {
        if (code == null || !code.matches("[A-Z][A-Z0-9_]{0,99}")) {
            throw new AiJobException("INVALID_JOB_ERROR", 400, "A safe error code is required");
        }
        if (status == AiJobStatus.FAILED && code.equals(errorCode)) {
            return;
        }
        if (status != AiJobStatus.RUNNING) {
            throw invalidTransition();
        }
        status = AiJobStatus.FAILED;
        errorCode = code;
        completedAt = now;
    }

    // Client-generated IDs still need insert-only semantics; new jobs must never be merged.
    @Override
    public boolean isNew() {
        return newJob;
    }

    @PostLoad
    @PostPersist
    private void markPersisted() {
        newJob = false;
    }

    @Override
    public UUID getId() {
        return id;
    }

    public UUID getTenantId() {
        return tenantId;
    }

    public AiJobType getJobType() {
        return jobType;
    }

    public String getSubjectType() {
        return subjectType;
    }

    public UUID getSubjectId() {
        return subjectId;
    }

    public String getInputHash() {
        return inputHash;
    }

    public JsonNode getInputPayload() {
        return inputPayload.deepCopy();
    }

    public UUID getRequestedBy() {
        return requestedBy;
    }

    public String getCorrelationId() {
        return correlationId;
    }

    public AiJobStatus getStatus() {
        return status;
    }

    public int getAttemptCount() {
        return attemptCount;
    }

    public JsonNode getOutputPayload() {
        return outputPayload == null ? null : outputPayload.deepCopy();
    }

    public String getErrorCode() {
        return errorCode;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getStartedAt() {
        return startedAt;
    }

    public Instant getCompletedAt() {
        return completedAt;
    }

    private AiJobException invalidTransition() {
        return new AiJobException(
                "AI_JOB_STATE_CONFLICT", 409, "Job state does not allow this operation");
    }
}
