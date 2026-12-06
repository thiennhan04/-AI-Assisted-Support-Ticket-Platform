package com.portfolio.ai.infrastructure.persistence;

import com.portfolio.ai.domain.AnalysisPrompt;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

public interface AnalysisPromptRepository extends JpaRepository<AnalysisPrompt, UUID> {
    Optional<AnalysisPrompt> findByTenantIdAndJobTypeAndStatus(
            UUID tenantId, String jobType, String status);
}
