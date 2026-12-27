package com.portfolio.contracts;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

public record AiJobFailedV1(
        UUID jobId,
        UUID ticketId,
        Long inputContentVersion,
        String errorCode,
        boolean retryable,
        int attemptCount,
        Instant failedAt) {
    public static final String ANALYSIS_EVENT_TYPE = "ai.analysis.failed.v1";
    public static final String DRAFT_EVENT_TYPE = "ai.draft.failed.v1";

    public AiJobFailedV1 {
        Objects.requireNonNull(jobId);
        Objects.requireNonNull(ticketId);
        Objects.requireNonNull(failedAt);
        if ((inputContentVersion != null && inputContentVersion < 0)
                || attemptCount < 1
                || errorCode == null
                || !errorCode.matches("[A-Z][A-Z0-9_]{0,99}")) {
            throw new IllegalArgumentException("Invalid job failure");
        }
    }
}
