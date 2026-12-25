package com.portfolio.ticket.domain;

import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.UUID;

/** Tracks a request separately from the immutable analysis result. */
@Entity
@Table(name = "ticket_analysis_request", schema = "ticket")
public class TicketAnalysisRequest {
    @Id private UUID jobId;
    private UUID tenantId;
    private UUID ticketId;
    private UUID requestedBy;
    private long inputContentVersion;
    private Instant requestedAt;

    protected TicketAnalysisRequest() {}

    public static TicketAnalysisRequest create(Ticket ticket, UUID requestedBy, Instant now) {
        var request = new TicketAnalysisRequest();
        request.jobId = UUID.randomUUID();
        request.tenantId = ticket.tenantId();
        request.ticketId = ticket.id();
        request.requestedBy = requestedBy;
        request.inputContentVersion = ticket.contentVersion();
        request.requestedAt = now;
        return request;
    }

    public UUID getJobId() {
        return jobId;
    }

    public UUID getTenantId() {
        return tenantId;
    }

    public UUID getTicketId() {
        return ticketId;
    }

    public UUID getRequestedBy() {
        return requestedBy;
    }

    public long getInputContentVersion() {
        return inputContentVersion;
    }

    public Instant getRequestedAt() {
        return requestedAt;
    }
}
