package com.portfolio.ticket.infrastructure.persistence;

import com.portfolio.ticket.domain.TicketAnalysis;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.*;
import org.springframework.data.repository.query.Param;

public interface TicketAnalysisRepository extends JpaRepository<TicketAnalysis, UUID> {
    Optional<TicketAnalysis> findByTenantIdAndJobId(UUID tenantId, UUID jobId);

    @Query(
            value =
                    """
            SELECT * FROM ticket.ticket_ai_analysis WHERE tenant_id = :tenant AND ticket_id = :ticket
            ORDER BY input_content_version DESC NULLS LAST, generated_at DESC, job_id DESC LIMIT 1
            """,
            nativeQuery = true)
    Optional<TicketAnalysis> latest(@Param("tenant") UUID tenant, @Param("ticket") UUID ticket);

    @Modifying
    @Query(
            value =
                    """
            INSERT INTO ticket.processed_event (consumer_name, event_id, processed_at)
            VALUES ('ticket-ai-analysis', :event, :now) ON CONFLICT DO NOTHING
            """,
            nativeQuery = true)
    int rememberEvent(@Param("event") UUID event, @Param("now") Instant now);
}
