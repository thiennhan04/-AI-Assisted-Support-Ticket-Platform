package com.portfolio.ticket;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.portfolio.contracts.AiAnalysisCompletedV1;
import com.portfolio.contracts.AiJobFailedV1;
import com.portfolio.contracts.EventEnvelope;
import com.portfolio.ticket.application.AuthenticatedPrincipal;
import com.portfolio.ticket.application.TicketAnalysisService;
import com.portfolio.ticket.domain.Priority;
import com.portfolio.ticket.domain.Ticket;
import com.portfolio.ticket.domain.TicketRepository;
import com.portfolio.ticket.infrastructure.persistence.TicketAnalysisRepository;
import com.portfolio.ticket.infrastructure.security.PlatformJwtAuthenticationConverter;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.RabbitMQContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Start with agentCanReadReceivedAnalysis, then the duplicate-delivery and stale-result tests. Each
 * test gets a new ticket. Database and RabbitMQ setup is at the bottom of this file.
 */
@SpringBootTest(properties = {"ticket.outbox.enabled=false", "ticket.ai-analysis.enabled=true"})
@AutoConfigureMockMvc
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@Testcontainers
class TicketAnalysisIT {
    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    @Container
    static final RabbitMQContainer RABBIT =
            new RabbitMQContainer("rabbitmq:3.13-management-alpine");

    @Autowired TicketAnalysisService analysisService;
    @Autowired TicketRepository ticketRepository;
    @Autowired TicketAnalysisRepository analysisRepository;
    @Autowired JdbcTemplate database;
    @Autowired ObjectMapper objectMapper;
    @Autowired RabbitTemplate rabbitTemplate;
    @Autowired MockMvc mockMvc;
    @Autowired PlatformTransactionManager transactionManager;

    private final UUID tenantId = UUID.randomUUID();
    private final UUID customerId = UUID.randomUUID();
    private final UUID agentId = UUID.randomUUID();
    private Ticket ticket;

    // Basic business flow: receive a suggestion, read it, and leave accepted ticket fields alone.

    @Test
    @DisplayName("Concurrent requests for the same snapshot create only one job")
    void concurrentRequestsCreateOnlyOneJob() throws Exception {
        // Given
        var caller = agentCaller();
        var startTogether = new java.util.concurrent.CountDownLatch(1);
        try (var executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var firstCall =
                    executor.submit(
                            () -> {
                                startTogether.await();
                                return analysisService.requestAnalysis(caller, ticket.id());
                            });
            var secondCall =
                    executor.submit(
                            () -> {
                                startTogether.await();
                                return analysisService.requestAnalysis(caller, ticket.id());
                            });

            // When
            startTogether.countDown();
            var firstResponse = firstCall.get(10, java.util.concurrent.TimeUnit.SECONDS);
            var secondResponse = secondCall.get(10, java.util.concurrent.TimeUnit.SECONDS);

            // Then
            assertThat(firstResponse.jobId()).isEqualTo(secondResponse.jobId());
            int eventCount =
                    database.queryForObject(
                            "SELECT count(*) FROM ticket.outbox_event WHERE subject_id = ?",
                            Integer.class,
                            ticket.id());
            assertThat(eventCount).isEqualTo(1);
        }
    }

    @Test
    @DisplayName("An agent requests analysis and immediately sees a queued job")
    void agentRequestsAnalysisAndSeesQueuedJob() throws Exception {
        // Given
        var agentAuthentication = authenticatedAs(tenantId, agentId, "AGENT");

        // When
        var response = mockMvc.perform(post(analysisUrl()).with(agentAuthentication));

        // Then
        response.andExpect(status().isAccepted())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.status").value("QUEUED"))
                .andExpect(jsonPath("$.inputContentVersion").value(0));
        mockMvc.perform(get(analysisUrl()).with(agentAuthentication))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("QUEUED"));
    }

    @Test
    @DisplayName("Repeating a request for unchanged content reuses the same job and outbox event")
    void repeatingRequestReusesJobAndOutboxEvent() {
        // Given
        var caller = agentCaller();
        var firstRequest = analysisService.requestAnalysis(caller, ticket.id());

        // When
        var repeatedRequest = analysisService.requestAnalysis(caller, ticket.id());

        // Then
        assertThat(repeatedRequest.jobId()).isEqualTo(firstRequest.jobId());
        int eventCount =
                database.queryForObject(
                        "SELECT count(*) FROM ticket.outbox_event WHERE subject_id = ?",
                        Integer.class,
                        ticket.id());
        assertThat(eventCount).isEqualTo(1);
        int auditCount =
                database.queryForObject(
                        "SELECT count(*) FROM ticket.ticket_audit WHERE ticket_id = ? AND action = 'AI_ANALYSIS_REQUESTED'",
                        Integer.class,
                        ticket.id());
        assertThat(auditCount).isEqualTo(1);
    }

    @Test
    @DisplayName("Queued event retains the original snapshot after ticket content changes")
    void queuedEventKeepsOriginalContentSnapshot() throws Exception {
        // Given
        var queuedRequest = analysisService.requestAnalysis(agentCaller(), ticket.id());

        // When
        advanceTicketContentVersion();

        // Then
        String eventJson =
                database.queryForObject(
                        "SELECT payload::text FROM ticket.outbox_event WHERE id = ?",
                        String.class,
                        queuedRequest.jobId());
        var event = objectMapper.readTree(eventJson);
        assertThat(event.path("data").path("contentVersion").longValue()).isZero();
        assertThat(event.path("data").path("subject").asText()).isEqualTo("Cannot sign in");
        var analysisView = analysisService.get(agentCaller(), ticket.id());
        assertThat(analysisView.stale()).isTrue();
    }

    @Test
    @DisplayName("Editing ticket content allows a new analysis job")
    void changedContentCreatesNewAnalysisJob() {
        // Given
        var previousRequest = analysisService.requestAnalysis(agentCaller(), ticket.id());
        advanceTicketContentVersion();

        // When
        var nextRequest = analysisService.requestAnalysis(agentCaller(), ticket.id());

        // Then
        assertThat(nextRequest.jobId()).isNotEqualTo(previousRequest.jobId());
        assertThat(nextRequest.inputContentVersion()).isEqualTo(1);
    }

    @Test
    @DisplayName("A customer cannot request AI analysis")
    void customerCannotRequestAnalysis() throws Exception {
        // Given
        var customerAuthentication = authenticatedAs(tenantId, customerId, "CUSTOMER");

        // When
        var response = mockMvc.perform(post(analysisUrl()).with(customerAuthentication));

        // Then
        response.andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("An agent from another tenant cannot request analysis")
    void anotherTenantCannotRequestAnalysis() throws Exception {
        // Given
        var otherTenantAuthentication = authenticatedAs(UUID.randomUUID(), agentId, "AGENT");

        // When
        var response = mockMvc.perform(post(analysisUrl()).with(otherTenantAuthentication));

        // Then
        response.andExpect(status().isNotFound());
    }

    @Test
    @DisplayName("A received result replaces the queued view without creating another job")
    void receivedResultCompletesQueuedRequest() {
        // Given
        var queuedRequest = analysisService.requestAnalysis(agentCaller(), ticket.id());
        var completedResult =
                new AiAnalysisCompletedV1(
                        queuedRequest.jobId(),
                        ticket.id(),
                        0,
                        "Cannot sign in",
                        "ACCOUNT",
                        "HIGH",
                        "Login issue",
                        "ticket-analysis/1.0.0",
                        "fake-ticket-analysis-v1",
                        Instant.now());

        // When
        analysisService.receiveCompleted(UUID.randomUUID(), tenantId, ticket.id(), completedResult);

        // Then
        var view = analysisService.get(agentCaller(), ticket.id());
        assertThat(view.status()).isEqualTo("SUCCEEDED");
        var repeatedRequest = analysisService.requestAnalysis(agentCaller(), ticket.id());
        assertThat(repeatedRequest.jobId()).isEqualTo(queuedRequest.jobId());
        assertThat(repeatedRequest.status()).isEqualTo("SUCCEEDED");
    }

    @Test
    @DisplayName("Request, outbox and audit roll back together when audit insertion fails")
    void failedAuditRollsBackAnalysisRequestAndOutbox() {
        // Given
        database.execute(
                """
                CREATE OR REPLACE FUNCTION ticket.reject_request_audit() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    IF NEW.action = 'AI_ANALYSIS_REQUESTED' THEN RAISE EXCEPTION 'test rollback'; END IF;
                    RETURN NEW;
                END $$
                """);
        database.execute(
                """
                CREATE TRIGGER reject_request_audit BEFORE INSERT ON ticket.ticket_audit
                FOR EACH ROW EXECUTE FUNCTION ticket.reject_request_audit()
                """);
        try {
            // When
            assertThatThrownBy(() -> analysisService.requestAnalysis(agentCaller(), ticket.id()))
                    .isInstanceOf(RuntimeException.class);

            // Then
            int requestCount =
                    database.queryForObject(
                            "SELECT count(*) FROM ticket.ticket_analysis_request WHERE ticket_id = ?",
                            Integer.class,
                            ticket.id());
            int eventCount =
                    database.queryForObject(
                            "SELECT count(*) FROM ticket.outbox_event WHERE subject_id = ?",
                            Integer.class,
                            ticket.id());
            assertThat(requestCount).isZero();
            assertThat(eventCount).isZero();
        } finally {
            database.execute("DROP TRIGGER reject_request_audit ON ticket.ticket_audit");
        }
    }

    @Test
    @DisplayName("An agent can read the analysis received for a ticket")
    void agentCanReadReceivedAnalysis() throws Exception {
        // Given: Ticket Service has received a successful analysis.
        var analysisResult = successfulAnalysis(0, Instant.now());
        var eventId = UUID.randomUUID();
        analysisService.receiveCompleted(eventId, tenantId, ticket.id(), analysisResult);
        var agentAuthentication = authenticatedAs(tenantId, agentId, "AGENT");

        // When: the agent reads the analysis endpoint.
        var response = mockMvc.perform(get(analysisUrl()).with(agentAuthentication));

        // Then: the suggestion is visible and still matches the ticket content.
        response.andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.jobId").value(analysisResult.jobId().toString()))
                .andExpect(jsonPath("$.suggestedPriority").value("HIGH"))
                .andExpect(jsonPath("$.stale").value(false));
    }

    @Test
    @DisplayName("Receiving an AI suggestion does not change accepted ticket fields or versions")
    void receivingSuggestionDoesNotModifyTicket() {
        // Given: the actual ticket priority is MEDIUM, but AI suggests HIGH.
        var analysisResult = successfulAnalysis(0, Instant.now());
        var eventId = UUID.randomUUID();

        // When
        analysisService.receiveCompleted(eventId, tenantId, ticket.id(), analysisResult);

        // Then: the AI result is separate from the ticket's accepted values.
        var unchangedTicket =
                ticketRepository.findByTenantIdAndId(tenantId, ticket.id()).orElseThrow();
        assertThat(unchangedTicket.priority()).isEqualTo(Priority.MEDIUM);
        assertThat(unchangedTicket.category()).isNull();
        assertThat(unchangedTicket.version()).isZero();
        assertThat(unchangedTicket.contentVersion()).isZero();
    }

    @Test
    @DisplayName("Receiving the same event twice saves one analysis and one audit entry")
    void ignoresDuplicateEvent() {
        // Given
        var analysisResult = successfulAnalysis(0, Instant.now());
        var eventId = UUID.randomUUID();
        analysisService.receiveCompleted(eventId, tenantId, ticket.id(), analysisResult);

        // When: the broker delivers the exact same event again.
        analysisService.receiveCompleted(eventId, tenantId, ticket.id(), analysisResult);

        // Then
        int savedAnalysisCount = countAnalysesForTicket();
        int savedAuditCount = countAnalysisAuditsForTicket();
        int processedEventCount = countProcessedEvent(eventId);
        assertThat(savedAnalysisCount).isEqualTo(1);
        assertThat(savedAuditCount).isEqualTo(1);
        assertThat(processedEventCount).isEqualTo(1);
    }

    @Test
    @DisplayName("Another event carrying the same job result does not duplicate the analysis")
    void ignoresSameJobResultWithAnotherEventId() {
        // Given
        var analysisResult = successfulAnalysis(0, Instant.now());
        var firstEventId = UUID.randomUUID();
        var secondEventId = UUID.randomUUID();
        analysisService.receiveCompleted(firstEventId, tenantId, ticket.id(), analysisResult);

        // When: the immutable job result arrives with a different event ID.
        analysisService.receiveCompleted(secondEventId, tenantId, ticket.id(), analysisResult);

        // Then: both event IDs are remembered, but the job result and audit are stored once.
        int savedAnalysisCount = countAnalysesForTicket();
        int savedAuditCount = countAnalysisAuditsForTicket();
        int firstProcessedCount = countProcessedEvent(firstEventId);
        int secondProcessedCount = countProcessedEvent(secondEventId);
        assertThat(savedAnalysisCount).isEqualTo(1);
        assertThat(savedAuditCount).isEqualTo(1);
        assertThat(firstProcessedCount).isEqualTo(1);
        assertThat(secondProcessedCount).isEqualTo(1);
    }

    @Test
    @DisplayName("Editing ticket content makes the previous analysis stale")
    void marksPreviousAnalysisStaleAfterContentChanges() {
        // Given: analysis was generated for content version 0.
        var analysisResult = successfulAnalysis(0, Instant.now());
        var eventId = UUID.randomUUID();
        analysisService.receiveCompleted(eventId, tenantId, ticket.id(), analysisResult);

        // When: the ticket advances to content version 1.
        advanceTicketContentVersion();
        var analysisView = analysisService.get(agentCaller(), ticket.id());

        // Then: the stored result still refers to version 0 and must be shown as stale.
        assertThat(analysisView.inputContentVersion()).isZero();
        assertThat(analysisView.stale()).isTrue();
    }

    @Test
    @DisplayName("A delayed old-version result cannot replace a newer-version result")
    void keepsNewerVersionWhenOldResultArrivesLate() {
        // Given: the ticket and its latest analysis are already at version 1.
        advanceTicketContentVersion();
        var newVersionResult = successfulAnalysis(1, Instant.now());
        var newVersionEventId = UUID.randomUUID();
        analysisService.receiveCompleted(
                newVersionEventId, tenantId, ticket.id(), newVersionResult);
        var laterDeliveryTime = Instant.now().plusSeconds(60);
        var delayedOldResult = successfulAnalysis(0, laterDeliveryTime);
        var oldVersionEventId = UUID.randomUUID();

        // When: an old-version result arrives, even with a later generatedAt timestamp.
        analysisService.receiveCompleted(
                oldVersionEventId, tenantId, ticket.id(), delayedOldResult);

        // Then: content version takes precedence over timestamp.
        var latestAnalysis = analysisService.get(agentCaller(), ticket.id());
        assertThat(latestAnalysis.jobId()).isEqualTo(newVersionResult.jobId());
        assertThat(latestAnalysis.stale()).isFalse();
    }

    @Test
    @DisplayName("An analysis failure is visible with a safe error code")
    void showsFailedAnalysis() {
        // Given: invalid input prevented the AI from determining its content version.
        var failureResult = failedAnalysisWithUnknownVersion();
        var eventId = UUID.randomUUID();

        // When
        analysisService.receiveFailed(eventId, tenantId, ticket.id(), failureResult);
        var analysisView = analysisService.get(agentCaller(), ticket.id());

        // Then
        assertThat(analysisView.errorCode()).isEqualTo("AI_INPUT_INVALID");
        assertThat(analysisView.stale()).isTrue();
    }

    @Test
    @DisplayName("A failure with unknown version does not hide a known-version successful result")
    void unknownVersionFailureDoesNotHideSuccessfulAnalysis() {
        // Given: a successful analysis for the current version is already saved.
        var successfulResult = successfulAnalysis(0, Instant.now());
        var successEventId = UUID.randomUUID();
        analysisService.receiveCompleted(successEventId, tenantId, ticket.id(), successfulResult);
        var failureResult = failedAnalysisWithUnknownVersion();
        var failureEventId = UUID.randomUUID();

        // When: another job fails without a known input version.
        analysisService.receiveFailed(failureEventId, tenantId, ticket.id(), failureResult);

        // Then: the existing versioned result is still selected.
        var latestAnalysis = analysisService.get(agentCaller(), ticket.id());
        assertThat(latestAnalysis.jobId()).isEqualTo(successfulResult.jobId());
    }

    @Test
    @DisplayName("A ticket with no received analysis returns NOT_REQUESTED")
    void showsNotRequestedWhenNoResultExists() throws Exception {
        // Given: a new ticket and an administrator from its tenant.
        var adminAuthentication = authenticatedAs(tenantId, agentId, "ADMIN");

        // When
        var response = mockMvc.perform(get(analysisUrl()).with(adminAuthentication));

        // Then
        response.andExpect(status().isOk()).andExpect(jsonPath("$.status").value("NOT_REQUESTED"));
    }

    // Access rules and invalid events.

    @Test
    @DisplayName("A customer cannot read staff-only analysis, even for their own ticket")
    void rejectsCustomerReadingAnalysis() throws Exception {
        // Given
        var analysisResult = successfulAnalysis(0, Instant.now());
        var eventId = UUID.randomUUID();
        analysisService.receiveCompleted(eventId, tenantId, ticket.id(), analysisResult);
        var customerAuthentication = authenticatedAs(tenantId, customerId, "CUSTOMER");

        // When
        var response = mockMvc.perform(get(analysisUrl()).with(customerAuthentication));

        // Then
        response.andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("An administrator from another tenant receives 404")
    void hidesAnalysisFromAnotherTenant() throws Exception {
        // Given
        var analysisResult = successfulAnalysis(0, Instant.now());
        var eventId = UUID.randomUUID();
        analysisService.receiveCompleted(eventId, tenantId, ticket.id(), analysisResult);
        var otherTenantId = UUID.randomUUID();
        var otherAdminId = UUID.randomUUID();
        var otherTenantAuthentication = authenticatedAs(otherTenantId, otherAdminId, "ADMIN");

        // When
        var response = mockMvc.perform(get(analysisUrl()).with(otherTenantAuthentication));

        // Then: do not reveal that the ticket or its analysis exists.
        response.andExpect(status().isNotFound());
    }

    @Test
    @DisplayName("Reading analysis requires authentication")
    void rejectsUnauthenticatedRead() throws Exception {
        // Given: no Authorization header.

        // When
        var response = mockMvc.perform(get(analysisUrl()));

        // Then
        response.andExpect(status().isUnauthorized());
    }

    @Test
    @DisplayName("An incoming result cannot use another tenant to refer to this ticket")
    void rejectsResultWithWrongTenant() {
        // Given
        var analysisResult = successfulAnalysis(0, Instant.now());
        var eventId = UUID.randomUUID();
        var wrongTenantId = UUID.randomUUID();

        // When / Then
        assertThatThrownBy(
                        () ->
                                analysisService.receiveCompleted(
                                        eventId, wrongTenantId, ticket.id(), analysisResult))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("An incoming result cannot refer to a future ticket content version")
    void rejectsResultForFutureContentVersion() {
        // Given: the ticket is still at version 0.
        var futureVersionResult = successfulAnalysis(1, Instant.now());
        var eventId = UUID.randomUUID();

        // When / Then
        assertThatThrownBy(
                        () ->
                                analysisService.receiveCompleted(
                                        eventId, tenantId, ticket.id(), futureVersionResult))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("A different output for an already completed job is rejected")
    void rejectsConflictingResultForSameJob() {
        // Given: the original immutable result has already been received.
        var originalResult = successfulAnalysis(0, Instant.now());
        var originalEventId = UUID.randomUUID();
        analysisService.receiveCompleted(originalEventId, tenantId, ticket.id(), originalResult);
        var changedResult =
                new AiAnalysisCompletedV1(
                        originalResult.jobId(),
                        ticket.id(),
                        0,
                        "Changed output",
                        "ACCOUNT",
                        "HIGH",
                        "reason",
                        "ticket-analysis/1.0.0",
                        "fake-ticket-analysis-v1",
                        originalResult.generatedAt());
        var conflictingEventId = UUID.randomUUID();

        // When / Then
        assertThatThrownBy(
                        () ->
                                analysisService.receiveCompleted(
                                        conflictingEventId, tenantId, ticket.id(), changedResult))
                .isInstanceOf(IllegalArgumentException.class);

        var savedAnalysis = analysisRepository.findById(originalResult.jobId()).orElseThrow();
        assertThat(savedAnalysis.getSummary()).isEqualTo(originalResult.summary());
    }

    // Infrastructure cases: actual broker delivery, poison messages and transaction rollback.

    @Test
    @DisplayName("RabbitMQ delivery reaches the Ticket analysis consumer without duplicating data")
    void receivesAnalysisFromRabbit() throws Exception {
        // Given
        var analysisResult = successfulAnalysis(0, Instant.now());
        var eventId = UUID.randomUUID();

        // When: send the same event twice through the real broker.
        publishAnalysisEvent(eventId, analysisResult);
        publishAnalysisEvent(eventId, analysisResult);

        // Then: wait for the asynchronous consumer to commit the result.
        await().atMost(Duration.ofSeconds(10))
                .untilAsserted(
                        () -> {
                            var receivedAnalysis =
                                    analysisRepository.findById(analysisResult.jobId());
                            int savedAuditCount = countAnalysisAuditsForTicket();
                            int processedEventCount = countProcessedEvent(eventId);
                            assertThat(receivedAnalysis).isPresent();
                            assertThat(savedAuditCount).isEqualTo(1);
                            assertThat(processedEventCount).isEqualTo(1);
                        });
        int savedAnalysisCount = countAnalysesForTicket();
        assertThat(savedAnalysisCount).isEqualTo(1);
    }

    @Test
    @DisplayName("An invalid event is dead-lettered without saving analysis or a dedup marker")
    void sendsInvalidEventToDeadLetterQueue() throws Exception {
        // Given: an event with a known ID but missing required analysis data.
        var eventId = UUID.randomUUID();
        var invalidAnalysisData = objectMapper.createObjectNode();

        // When
        publishAnalysisEvent(eventId, invalidAnalysisData);

        // Then: the bad event reaches the DLQ and leaves no partial projection.
        var rejectedMessage = rabbitTemplate.receive("ticket.ai-analysis.dlq", 10000);
        int savedAnalysisCount = countAnalysesForTicket();
        int processedEventCount = countProcessedEvent(eventId);
        assertThat(rejectedMessage).isNotNull();
        assertThat(savedAnalysisCount).isZero();
        assertThat(processedEventCount).isZero();
    }

    @Test
    @DisplayName(
            "An audit failure rolls back analysis and dedup together, so delivery can be retried")
    void failedProjectionCanBeRetriedWithoutLosingResult() {
        // Given: the database will reject the audit insert.
        var eventId = UUID.randomUUID();
        var analysisResult = successfulAnalysis(0, Instant.now());
        rejectAnalysisAuditInserts();

        try {
            // When / Then: failure must not leave either half of the projection committed.
            assertThatThrownBy(
                            () ->
                                    analysisService.receiveCompleted(
                                            eventId, tenantId, ticket.id(), analysisResult))
                    .isInstanceOf(RuntimeException.class);

            var savedAnalysis = analysisRepository.findById(analysisResult.jobId());
            int processedEventCount = countProcessedEvent(eventId);
            assertThat(savedAnalysis).isEmpty();
            assertThat(processedEventCount).isZero();
        } finally {
            database.execute("DROP TRIGGER reject_analysis_audit ON ticket.ticket_audit");
        }

        // When: retry the same event after the temporary database failure is gone.
        analysisService.receiveCompleted(eventId, tenantId, ticket.id(), analysisResult);

        // Then
        var savedAnalysis = analysisRepository.findById(analysisResult.jobId());
        assertThat(savedAnalysis).isPresent();
    }

    @Test
    @DisplayName("Malformed JSON goes to the dead-letter queue instead of being retried forever")
    void sendsMalformedJsonToDeadLetterQueue() {
        // Given: this message is not valid JSON at all.
        var malformedJson = "{broken";

        // When
        rabbitTemplate.convertAndSend(
                "platform.domain.x", AiAnalysisCompletedV1.EVENT_TYPE, malformedJson);

        // Then
        var rejectedMessage = rabbitTemplate.receive("ticket.ai-analysis.dlq", 10000);
        assertThat(rejectedMessage).isNotNull();
        var rejectedBody =
                new String(rejectedMessage.getBody(), java.nio.charset.StandardCharsets.UTF_8);
        assertThat(rejectedBody).isEqualTo(malformedJson);
    }

    @Test
    @DisplayName("Results queued before the service rename can still be received")
    void receivesResultQueuedBeforeServiceRename() throws Exception {
        // Given: an old producer name remains in an already queued event.
        var result = successfulAnalysis(0, Instant.now());
        var eventId = UUID.randomUUID();
        var event =
                new EventEnvelope<>(
                        eventId,
                        AiAnalysisCompletedV1.EVENT_TYPE,
                        Instant.now(),
                        "ai-orchestrator-service",
                        "rename-compatibility-test",
                        null,
                        tenantId,
                        ticket.id(),
                        1,
                        result);
        var eventJson = objectMapper.writeValueAsString(event);

        // When
        rabbitTemplate.convertAndSend(
                "platform.domain.x", AiAnalysisCompletedV1.EVENT_TYPE, eventJson);

        // Then
        await().atMost(Duration.ofSeconds(10))
                .untilAsserted(
                        () -> {
                            var savedResult =
                                    analysisRepository.findByTenantIdAndJobId(
                                            tenantId, result.jobId());
                            assertThat(savedResult).isPresent();
                        });
    }

    @Test
    @DisplayName("Renaming the service does not allow results from an unrelated producer")
    void rejectsResultFromUnrelatedProducerAfterRename() throws Exception {
        // Given
        var result = successfulAnalysis(0, Instant.now());
        var event =
                new EventEnvelope<>(
                        UUID.randomUUID(),
                        AiAnalysisCompletedV1.EVENT_TYPE,
                        Instant.now(),
                        "unrelated-service",
                        "rename-producer-test",
                        null,
                        tenantId,
                        ticket.id(),
                        1,
                        result);
        var eventJson = objectMapper.writeValueAsString(event);

        // When
        rabbitTemplate.convertAndSend(
                "platform.domain.x", AiAnalysisCompletedV1.EVENT_TYPE, eventJson);

        // Then
        var rejectedMessage = rabbitTemplate.receive("ticket.ai-analysis.dlq", 10000);
        assertThat(rejectedMessage).isNotNull();
        var savedResult = analysisRepository.findByTenantIdAndJobId(tenantId, result.jobId());
        assertThat(savedResult).isEmpty();
    }

    // Test fixtures and infrastructure. Test methods above are the main reading path.

    @BeforeEach
    void createNewTicket() {
        var ticketId = UUID.randomUUID();
        var ticketNumber = "SUP-" + ticketId.toString().substring(0, 8);
        var now = Instant.now();
        var newTicket =
                Ticket.open(
                        ticketId,
                        tenantId,
                        ticketNumber,
                        customerId,
                        "Cannot sign in",
                        "Cannot sign in after password reset",
                        Priority.MEDIUM,
                        now);
        var databaseTransaction = new TransactionTemplate(transactionManager);
        ticket = databaseTransaction.execute(status -> ticketRepository.create(newTicket));
    }

    private AiAnalysisCompletedV1 successfulAnalysis(long contentVersion, Instant generatedAt) {
        var jobId = UUID.randomUUID();
        return new AiAnalysisCompletedV1(
                jobId,
                ticket.id(),
                contentVersion,
                "Cannot sign in",
                "ACCOUNT",
                "HIGH",
                "Login failure",
                "ticket-analysis/1.0.0",
                "fake-ticket-analysis-v1",
                generatedAt);
    }

    private AiJobFailedV1 failedAnalysisWithUnknownVersion() {
        var jobId = UUID.randomUUID();
        return new AiJobFailedV1(
                jobId, ticket.id(), null, "AI_INPUT_INVALID", false, 1, Instant.now());
    }

    private void advanceTicketContentVersion() {
        // Test fixture: simulate a committed content edit without involving the update HTTP API.
        database.update(
                "UPDATE ticket.ticket SET content_version = content_version + 1 WHERE id = ?",
                ticket.id());
    }

    private int countAnalysesForTicket() {
        return database.queryForObject(
                "SELECT count(*) FROM ticket.ticket_ai_analysis WHERE ticket_id = ?",
                Integer.class,
                ticket.id());
    }

    private int countAnalysisAuditsForTicket() {
        return database.queryForObject(
                """
                SELECT count(*) FROM ticket.ticket_audit
                WHERE ticket_id = ? AND action = 'AI_ANALYSIS_RECEIVED'
                """,
                Integer.class,
                ticket.id());
    }

    private int countProcessedEvent(UUID eventId) {
        return database.queryForObject(
                "SELECT count(*) FROM ticket.processed_event WHERE event_id = ?",
                Integer.class,
                eventId);
    }

    private void publishAnalysisEvent(UUID eventId, Object analysisData) throws Exception {
        var eventEnvelope =
                new EventEnvelope<>(
                        eventId,
                        AiAnalysisCompletedV1.EVENT_TYPE,
                        Instant.now(),
                        "ai-processing-service",
                        "analysis-test",
                        null,
                        tenantId,
                        ticket.id(),
                        1,
                        analysisData);
        var eventJson = objectMapper.writeValueAsString(eventEnvelope);
        rabbitTemplate.convertAndSend(
                "platform.domain.x", AiAnalysisCompletedV1.EVENT_TYPE, eventJson);
    }

    private void rejectAnalysisAuditInserts() {
        database.execute(
                """
                CREATE OR REPLACE FUNCTION ticket.reject_analysis_audit() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    IF NEW.action = 'AI_ANALYSIS_RECEIVED' THEN RAISE EXCEPTION 'test rollback'; END IF;
                    RETURN NEW;
                END $$
                """);
        database.execute(
                """
                CREATE TRIGGER reject_analysis_audit BEFORE INSERT ON ticket.ticket_audit
                FOR EACH ROW EXECUTE FUNCTION ticket.reject_analysis_audit()
                """);
    }

    private AuthenticatedPrincipal agentCaller() {
        return new AuthenticatedPrincipal(agentId, tenantId, Set.of("AGENT"));
    }

    private String analysisUrl() {
        return "/v1/tickets/" + ticket.id() + "/ai-analysis";
    }

    private RequestPostProcessor authenticatedAs(UUID callerTenantId, UUID userId, String role) {
        var token =
                Jwt.withTokenValue("test")
                        .header("alg", "RS256")
                        .subject(userId.toString())
                        .claim("tid", callerTenantId.toString())
                        .claim("roles", List.of(role))
                        .build();
        var authenticationConverter = new PlatformJwtAuthenticationConverter();
        return authentication(authenticationConverter.convert(token));
    }

    @DynamicPropertySource
    static void configureTestContainers(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        properties.add("spring.datasource.username", POSTGRES::getUsername);
        properties.add("spring.datasource.password", POSTGRES::getPassword);
        properties.add("spring.rabbitmq.host", RABBIT::getHost);
        properties.add("spring.rabbitmq.port", RABBIT::getAmqpPort);
        properties.add("spring.rabbitmq.username", RABBIT::getAdminUsername);
        properties.add("spring.rabbitmq.password", RABBIT::getAdminPassword);
    }
}
