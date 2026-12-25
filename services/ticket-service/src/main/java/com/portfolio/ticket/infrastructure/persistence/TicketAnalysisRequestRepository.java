package com.portfolio.ticket.infrastructure.persistence;

import com.portfolio.ticket.domain.TicketAnalysisRequest;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

public interface TicketAnalysisRequestRepository
        extends JpaRepository<TicketAnalysisRequest, UUID> {
    Optional<TicketAnalysisRequest> findByTenantIdAndTicketIdAndRequestedByAndInputContentVersion(
            UUID tenantId, UUID ticketId, UUID requestedBy, long inputContentVersion);

    Optional<TicketAnalysisRequest>
            findFirstByTenantIdAndTicketIdOrderByInputContentVersionDescRequestedAtDesc(
                    UUID tenantId, UUID ticketId);
}
