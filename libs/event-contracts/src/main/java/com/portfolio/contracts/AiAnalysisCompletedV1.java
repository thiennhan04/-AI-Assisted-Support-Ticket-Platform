package com.portfolio.contracts;

import java.time.Instant;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

public record AiAnalysisCompletedV1(
        UUID jobId,
        UUID ticketId,
        long inputContentVersion,
        String summary,
        String suggestedCategory,
        String suggestedPriority,
        String rationale,
        String promptVersion,
        String model,
        Instant generatedAt) {
    public static final String EVENT_TYPE = "ai.analysis.completed.v1";
    public static final Set<String> CATEGORIES =
            Set.of("ACCOUNT", "PAYMENT", "TECHNICAL", "GENERAL", "OTHER");
    public static final Set<String> PRIORITIES = Set.of("LOW", "MEDIUM", "HIGH", "URGENT");

    public AiAnalysisCompletedV1 {
        Objects.requireNonNull(jobId);
        Objects.requireNonNull(ticketId);
        Objects.requireNonNull(generatedAt);
        if (inputContentVersion < 0
                || !validText(summary, 1000)
                || !validText(rationale, 1000)
                || !CATEGORIES.contains(suggestedCategory)
                || !PRIORITIES.contains(suggestedPriority)
                || !validText(promptVersion, 100)
                || !validText(model, 100)) {
            throw new IllegalArgumentException("Invalid analysis result");
        }
    }

    private static boolean validText(String value, int maximum) {
        return value != null && !value.isBlank() && value.length() <= maximum;
    }
}
