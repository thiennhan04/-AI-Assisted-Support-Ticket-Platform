package com.portfolio.contracts;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

public record AiDraftCompletedV1(
        UUID jobId,
        UUID ticketId,
        long inputContentVersion,
        String reply,
        List<Citation> citations,
        boolean needsHumanReview,
        List<String> riskFlags,
        String promptVersion,
        String model,
        Instant generatedAt) {
    public static final String EVENT_TYPE = "ai.draft.completed.v1";

    public AiDraftCompletedV1 {
        citations = List.copyOf(citations);
        riskFlags = List.copyOf(riskFlags);
        needsHumanReview = true;
        if (jobId == null
                || ticketId == null
                || generatedAt == null
                || inputContentVersion < 0
                || reply == null
                || reply.isBlank()
                || reply.length() > 10000
                || citations.size() > 8
                || riskFlags.size() > 3
                || !java.util.Set.of("NO_KNOWLEDGE", "SENSITIVE_DATA", "UNCERTAIN")
                        .containsAll(riskFlags)
                || (citations.isEmpty() && !riskFlags.contains("NO_KNOWLEDGE"))
                || promptVersion == null
                || promptVersion.isBlank()
                || promptVersion.length() > 100
                || model == null
                || model.isBlank()
                || model.length() > 100) {
            throw new IllegalArgumentException("Invalid draft result");
        }
    }

    public record Citation(UUID chunkId, UUID documentId, String label, String excerpt) {
        public Citation {
            if (chunkId == null
                    || documentId == null
                    || label == null
                    || label.isBlank()
                    || label.length() > 330
                    || excerpt == null
                    || excerpt.isBlank()
                    || excerpt.length() > 300) {
                throw new IllegalArgumentException("Invalid draft citation");
            }
        }
    }
}
