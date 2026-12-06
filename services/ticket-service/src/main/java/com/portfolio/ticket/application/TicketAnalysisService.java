package com.portfolio.ticket.application;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.portfolio.contracts.AiAnalysisCompletedV1;
import com.portfolio.contracts.AiJobFailedV1;
import com.portfolio.ticket.domain.TicketAnalysis;
import com.portfolio.ticket.domain.TicketAuditAction;
import com.portfolio.ticket.domain.TicketHistoryRepository;
import com.portfolio.ticket.domain.TicketRepository;
import com.portfolio.ticket.infrastructure.persistence.TicketAnalysisRepository;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.util.HexFormat;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class TicketAnalysisService {
    private final TicketRepository tickets;
    private final TicketAnalysisRepository analyses;
    private final TicketHistoryRepository history;
    private final TicketPolicy policy;
    private final ObjectMapper mapper;
    private final Clock clock;

    public TicketAnalysisService(
            TicketRepository tickets,
            TicketAnalysisRepository analyses,
            TicketHistoryRepository history,
            TicketPolicy policy,
            ObjectMapper mapper,
            Clock clock) {
        this.tickets = tickets;
        this.analyses = analyses;
        this.history = history;
        this.policy = policy;
        this.mapper = mapper;
        this.clock = clock;
    }

    @Transactional
    public void receiveCompleted(
            UUID eventId, UUID tenantId, UUID ticketId, AiAnalysisCompletedV1 data) {
        if (!ticketId.equals(data.ticketId())) {
            throw new IllegalArgumentException("Ticket identity mismatch");
        }
        var payloadHash = hash(mapper.valueToTree(data));
        var analysis = TicketAnalysis.completed(tenantId, data, payloadHash, clock.instant());
        receive(eventId, analysis);
    }

    @Transactional
    public void receiveFailed(UUID eventId, UUID tenantId, UUID ticketId, AiJobFailedV1 data) {
        if (!ticketId.equals(data.ticketId())) {
            throw new IllegalArgumentException("Ticket identity mismatch");
        }
        var payloadHash = hash(mapper.valueToTree(data));
        var analysis = TicketAnalysis.failed(tenantId, data, payloadHash, clock.instant());
        receive(eventId, analysis);
    }

    @Transactional(readOnly = true)
    public AnalysisView get(AuthenticatedPrincipal caller, UUID ticketId) {
        var ticket =
                tickets.findByTenantIdAndId(caller.tenantId(), ticketId)
                        .orElseThrow(TicketNotFoundException::new);
        policy.requireCanManage(caller, ticket);
        var analysis = analyses.latest(caller.tenantId(), ticketId);
        if (analysis.isEmpty()) {
            return new AnalysisView(
                    null,
                    "NOT_REQUESTED",
                    null,
                    false,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null);
        }
        var saved = analysis.get();
        boolean stale = saved.isStale(ticket.contentVersion());
        return new AnalysisView(
                saved.getId(),
                saved.getStatus(),
                saved.getInputContentVersion(),
                stale,
                saved.getSummary(),
                saved.getSuggestedCategory(),
                saved.getSuggestedPriority(),
                saved.getRationale(),
                saved.getPromptVersion(),
                saved.getModel(),
                saved.getErrorCode(),
                saved.getGeneratedAt());
    }

    private void receive(UUID eventId, TicketAnalysis analysis) {
        var ticket =
                tickets.findByTenantIdAndIdForUpdate(analysis.getTenantId(), analysis.getTicketId())
                        .orElseThrow(
                                () -> new IllegalArgumentException("Unknown ticket for tenant"));
        var inputVersion = analysis.getInputContentVersion();
        if (inputVersion != null && inputVersion > ticket.contentVersion()) {
            throw new IllegalArgumentException("Result version is ahead of the ticket");
        }
        if (analyses.rememberEvent(eventId, clock.instant()) == 0) {
            return;
        }
        var existing = analyses.findByTenantIdAndJobId(analysis.getTenantId(), analysis.getId());
        if (existing.isPresent()) {
            if (!existing.get().matches(analysis)) {
                throw new IllegalArgumentException("Conflicting result for job");
            }
            return;
        }
        analyses.saveAndFlush(analysis);
        // A null audit actor represents a system event, not a human action.
        history.appendAudit(
                analysis.getTenantId(),
                analysis.getTicketId(),
                null,
                TicketAuditAction.AI_ANALYSIS_RECEIVED,
                null,
                analysis.getId().toString(),
                clock.instant());
    }

    private String hash(JsonNode payload) {
        try {
            var bytes = payload.toString().getBytes(StandardCharsets.UTF_8);
            var digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(bytes));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is unavailable", exception);
        }
    }

    public record AnalysisView(
            UUID jobId,
            String status,
            Long inputContentVersion,
            boolean stale,
            String summary,
            String suggestedCategory,
            String suggestedPriority,
            String rationale,
            String promptVersion,
            String model,
            String errorCode,
            Instant generatedAt) {}
}
