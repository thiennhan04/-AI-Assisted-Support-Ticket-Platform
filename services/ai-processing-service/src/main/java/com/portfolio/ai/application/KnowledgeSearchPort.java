package com.portfolio.ai.application;

import java.util.List;
import java.util.UUID;

public interface KnowledgeSearchPort {
    List<Source> search(ServicePrincipal caller, String query, String correlationId);

    record Source(
            UUID chunkId,
            UUID documentId,
            String title,
            int version,
            Integer pageNumber,
            String heading,
            String excerpt,
            double score) {}
}
