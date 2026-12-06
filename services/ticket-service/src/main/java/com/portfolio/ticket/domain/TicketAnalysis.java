package com.portfolio.ticket.domain;

import com.portfolio.contracts.AiAnalysisCompletedV1;
import com.portfolio.contracts.AiJobFailedV1;
import jakarta.persistence.*;
import java.time.Instant;
import java.util.UUID;
import org.springframework.data.domain.Persistable;

@Entity
@Table(name = "ticket_ai_analysis", schema = "ticket")
public class TicketAnalysis implements Persistable<UUID> {
    @Id private UUID jobId;
    private UUID tenantId;
    private UUID ticketId;
    private Long inputContentVersion;
    private String status;
    private String summary;
    private String suggestedCategory;
    private String suggestedPriority;
    private String rationale;
    private String promptVersion;
    private String model;
    private String errorCode;
    private String payloadHash;
    private Instant generatedAt;
    private Instant createdAt;
    @Transient private boolean newAnalysis = true;

    protected TicketAnalysis() {}

    public static TicketAnalysis completed(
            UUID tenantId, AiAnalysisCompletedV1 data, String payloadHash, Instant now) {
        var analysis =
                base(
                        data.jobId(),
                        tenantId,
                        data.ticketId(),
                        data.inputContentVersion(),
                        data.generatedAt(),
                        payloadHash,
                        now);
        analysis.status = "SUCCEEDED";
        analysis.summary = data.summary();
        analysis.suggestedCategory = data.suggestedCategory();
        analysis.suggestedPriority = data.suggestedPriority();
        analysis.rationale = data.rationale();
        analysis.promptVersion = data.promptVersion();
        analysis.model = data.model();
        return analysis;
    }

    public static TicketAnalysis failed(
            UUID tenantId, AiJobFailedV1 data, String payloadHash, Instant now) {
        var analysis =
                base(
                        data.jobId(),
                        tenantId,
                        data.ticketId(),
                        data.inputContentVersion(),
                        data.failedAt(),
                        payloadHash,
                        now);
        analysis.status = "FAILED";
        analysis.errorCode = data.errorCode();
        return analysis;
    }

    public boolean matches(TicketAnalysis other) {
        return tenantId.equals(other.tenantId)
                && ticketId.equals(other.ticketId)
                && payloadHash.equals(other.payloadHash);
    }

    public boolean isStale(long currentContentVersion) {
        return inputContentVersion == null || inputContentVersion != currentContentVersion;
    }

    private static TicketAnalysis base(
            UUID jobId,
            UUID tenantId,
            UUID ticketId,
            Long version,
            Instant generatedAt,
            String payloadHash,
            Instant now) {
        var analysis = new TicketAnalysis();
        analysis.jobId = jobId;
        analysis.tenantId = tenantId;
        analysis.ticketId = ticketId;
        analysis.inputContentVersion = version;
        analysis.generatedAt = generatedAt;
        analysis.createdAt = now;
        analysis.payloadHash = payloadHash;
        return analysis;
    }

    @Override
    public UUID getId() {
        return jobId;
    }

    @Override
    public boolean isNew() {
        return newAnalysis;
    }

    @PostLoad
    @PostPersist
    private void markPersisted() {
        newAnalysis = false;
    }

    public UUID getTenantId() {
        return tenantId;
    }

    public UUID getTicketId() {
        return ticketId;
    }

    public Long getInputContentVersion() {
        return inputContentVersion;
    }

    public String getStatus() {
        return status;
    }

    public String getSummary() {
        return summary;
    }

    public String getSuggestedCategory() {
        return suggestedCategory;
    }

    public String getSuggestedPriority() {
        return suggestedPriority;
    }

    public String getRationale() {
        return rationale;
    }

    public String getPromptVersion() {
        return promptVersion;
    }

    public String getModel() {
        return model;
    }

    public String getErrorCode() {
        return errorCode;
    }

    public Instant getGeneratedAt() {
        return generatedAt;
    }
}
