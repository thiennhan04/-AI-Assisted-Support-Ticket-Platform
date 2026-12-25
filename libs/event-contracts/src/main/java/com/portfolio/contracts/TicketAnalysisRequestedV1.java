package com.portfolio.contracts;

import java.util.Objects;
import java.util.UUID;

public record TicketAnalysisRequestedV1(
        UUID jobId,
        UUID ticketId,
        UUID requestedBy,
        String subject,
        String description,
        long contentVersion) {
    public static final String EVENT_TYPE = "ticket.analysis.requested.v1";

    public TicketAnalysisRequestedV1 {
        Objects.requireNonNull(jobId, "jobId");
        Objects.requireNonNull(ticketId, "ticketId");
        Objects.requireNonNull(requestedBy, "requestedBy");
        if (subject == null
                || subject.isBlank()
                || subject.length() > 300
                || description == null
                || description.isBlank()
                || description.length() > 20000
                || contentVersion < 0) {
            throw new IllegalArgumentException("Invalid analysis request snapshot");
        }
    }

    @Override
    public String toString() {
        return "TicketAnalysisRequestedV1[jobId=" + jobId + ", content=REDACTED]";
    }
}
