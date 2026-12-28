package com.portfolio.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.portfolio.ai.api.dto.CreateAiJobRequest;
import com.portfolio.ai.application.AiJobService;
import com.portfolio.ai.application.AnalysisService;
import com.portfolio.ai.application.LanguageModelPort;
import com.portfolio.ai.application.ServicePrincipal;
import com.portfolio.ai.domain.AiJob;
import com.portfolio.ai.domain.AiJobException;
import com.portfolio.ai.domain.AiJobStatus;
import com.portfolio.ai.domain.AiJobType;
import com.portfolio.ai.infrastructure.messaging.AiResultPublisher;
import com.portfolio.ai.infrastructure.persistence.AiJobSpringDataRepository;
import com.portfolio.ai.infrastructure.persistence.AiResultEvent;
import com.portfolio.ai.infrastructure.persistence.AiResultEventRepository;
import jakarta.persistence.EntityManager;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.amqp.core.AmqpAdmin;
import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.RabbitMQContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Start with succeedsWhenModelReturnsValidJson. Business cases come before infrastructure cases.
 * Every test has its own data; source order is a reading guide, not an execution dependency.
 */
@SpringBootTest(
        properties = {
            "ai.results.enabled=true",
            "ai.results.poll-ms=600000",
            "ai.model.budget-enabled=false",
            "ai.model.failure-threshold=100"
        })
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@Testcontainers
class AnalysisIT {
    private LanguageModelPort.GenerationResult modelResult(String output) {
        return new LanguageModelPort.GenerationResult(output, 1, 1, 0, true);
    }

    private static final String RESULT_QUEUE = "analysis-test.q";
    private static final String VALID_TICKET_INPUT =
            """
            {
              "subject": "Cannot sign in",
              "description": "Password reset fails",
              "contentVersion": 2
            }
            """;
    private static final String VALID_MODEL_OUTPUT =
            """
            {
              "summary": "Cannot sign in",
              "category": "ACCOUNT",
              "priority": "HIGH",
              "rationale": "Login problem"
            }
            """;

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    @Container
    static final RabbitMQContainer RABBIT =
            new RabbitMQContainer("rabbitmq:3.13-management-alpine")
                    .withStartupTimeout(java.time.Duration.ofMinutes(2));

    @Autowired AiJobService jobService;
    @Autowired AnalysisService analysisService;
    @Autowired AiJobSpringDataRepository jobRepository;
    @Autowired AiResultEventRepository eventRepository;
    @Autowired AiResultPublisher resultPublisher;
    @Autowired RabbitTemplate rabbitTemplate;
    @Autowired AmqpAdmin rabbitAdmin;
    @Autowired ObjectMapper objectMapper;
    @Autowired EntityManager entityManager;
    @Autowired PlatformTransactionManager transactionManager;
    @Autowired org.springframework.jdbc.core.JdbcTemplate database;
    @MockitoBean LanguageModelPort languageModel;

    private final ServicePrincipal caller =
            new ServicePrincipal(UUID.randomUUID(), UUID.randomUUID());

    // Basic business flow: read these tests first.

    @Test
    @DisplayName("Valid model output completes the analysis job")
    void succeedsWhenModelReturnsValidJson() throws Exception {
        // Given: a queued job and a model configured to return valid JSON.
        var queuedJob = createQueuedJob(VALID_TICKET_INPUT);
        var jobId = queuedJob.getId();

        // When: execute the analysis.
        var completedJob = analysisService.execute(caller, jobId);

        // Then: the validated result is saved on the completed job.
        var savedOutput = completedJob.getOutputPayload();
        assertThat(completedJob.getStatus()).isEqualTo(AiJobStatus.SUCCEEDED);
        assertThat(savedOutput.path("category").asText()).isEqualTo("ACCOUNT");
        assertThat(completedJob.getModelCallCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("A job records the prompt version, checksum and model used for its result")
    void savesPromptAndModelSnapshot() throws Exception {
        // Given
        var queuedJob = createQueuedJob(VALID_TICKET_INPUT);
        var jobId = queuedJob.getId();

        // When
        var completedJob = analysisService.execute(caller, jobId);

        // Then
        assertThat(completedJob.getPromptVersion()).isEqualTo("ticket-analysis/1.0.0");
        assertThat(completedJob.getPromptChecksum()).matches("[0-9a-f]{64}");
        assertThat(completedJob.getModel()).isEqualTo("test-model-v1");
    }

    @Test
    @DisplayName("Executing a completed job again reuses its result without another model call")
    void reusesResultWhenCompletedJobIsExecutedAgain() throws Exception {
        // Given: the first execution has already completed.
        var queuedJob = createQueuedJob(VALID_TICKET_INPUT);
        var jobId = queuedJob.getId();
        var firstCompletion = analysisService.execute(caller, jobId);
        var originalOutput = firstCompletion.getOutputPayload();

        // When: the caller retries the same job.
        var replayedJob = analysisService.execute(caller, jobId);

        // Then: neither the model work nor the result event is duplicated.
        assertThat(replayedJob.getStatus()).isEqualTo(AiJobStatus.SUCCEEDED);
        assertThat(replayedJob.getOutputPayload()).isEqualTo(originalOutput);
        assertThat(eventRepository.count()).isEqualTo(1);
        verify(languageModel, times(1)).generate(any());
    }

    @Test
    @DisplayName("Invalid output can be repaired once and then complete successfully")
    void succeedsAfterRepairingInvalidOutput() throws Exception {
        // Given: the first response is invalid; the repair response is valid.
        var queuedJob = createQueuedJob(VALID_TICKET_INPUT);
        var jobId = queuedJob.getId();
        when(languageModel.generate(any()))
                .thenReturn(modelResult("bad output"), modelResult(VALID_MODEL_OUTPUT));

        // When
        var completedJob = analysisService.execute(caller, jobId);

        // Then: one initial call plus one repair call.
        assertThat(completedJob.getStatus()).isEqualTo(AiJobStatus.SUCCEEDED);
        assertThat(completedJob.getModelCallCount()).isEqualTo(2);
        verify(languageModel, times(2)).generate(any());
    }

    @Test
    @DisplayName("Repair uses the original prompt and schema, not a newly selected prompt")
    void repairKeepsOriginalPromptAndSchema() throws Exception {
        // Given
        var queuedJob = createQueuedJob(VALID_TICKET_INPUT);
        var jobId = queuedJob.getId();
        when(languageModel.generate(any()))
                .thenReturn(modelResult("bad output"), modelResult(VALID_MODEL_OUTPUT));

        // When
        analysisService.execute(caller, jobId);

        // Then: capture the two requests so their prompt snapshots can be compared.
        var requestCaptor = ArgumentCaptor.forClass(LanguageModelPort.GenerationRequest.class);
        verify(languageModel, times(2)).generate(requestCaptor.capture());
        var capturedRequests = requestCaptor.getAllValues();
        var initialRequest = capturedRequests.get(0);
        var repairRequest = capturedRequests.get(1);

        assertThat(initialRequest.repairRequested()).isFalse();
        assertThat(repairRequest.repairRequested()).isTrue();
        assertThat(repairRequest.systemPrompt()).isEqualTo(initialRequest.systemPrompt());
        assertThat(repairRequest.outputSchema()).isEqualTo(initialRequest.outputSchema());
        assertThat(repairRequest.userPrompt()).contains("Cannot sign in");
    }

    @Test
    @DisplayName("Two invalid responses fail the job; there is no third model call")
    void failsWhenRepairOutputIsStillInvalid() throws Exception {
        // Given: both the initial response and any repair response are invalid.
        var queuedJob = createQueuedJob(VALID_TICKET_INPUT);
        var jobId = queuedJob.getId();
        when(languageModel.generate(any())).thenReturn(modelResult("secret invalid content"));

        // When
        var failedJob = analysisService.execute(caller, jobId);

        // Then: only a safe failure is saved, not the invalid model text.
        var failureEvent = loadOnlyResultEvent();
        var eventJson = failureEvent.getPayload().toString();
        assertThat(failedJob.getStatus()).isEqualTo(AiJobStatus.FAILED);
        assertThat(failedJob.getErrorCode()).isEqualTo("AI_OUTPUT_INVALID");
        assertThat(failedJob.getOutputPayload()).isNull();
        assertThat(failedJob.getModelCallCount()).isEqualTo(2);
        assertThat(eventJson).doesNotContain("secret invalid content");
        verify(languageModel, times(2)).generate(any());
    }

    @Test
    @DisplayName("Provider errors fail safely and do not trigger a schema-repair call")
    void failsWithoutRepairWhenProviderThrowsException() throws Exception {
        // Given
        var queuedJob = createQueuedJob(VALID_TICKET_INPUT);
        var jobId = queuedJob.getId();
        when(languageModel.generate(any()))
                .thenThrow(new IllegalArgumentException("api-key-secret"));

        // When
        var failedJob = analysisService.execute(caller, jobId);

        // Then: provider details are not copied into the result event.
        var failureEvent = loadOnlyResultEvent();
        var eventJson = failureEvent.getPayload().toString();
        assertThat(failedJob.getErrorCode()).isEqualTo("AI_MODEL_UNAVAILABLE");
        assertThat(failedJob.getModelCallCount()).isEqualTo(1);
        assertThat(eventJson).doesNotContain("api-key-secret");
        verify(languageModel, times(1)).generate(any());
    }

    @Test
    @DisplayName("Missing ticket input fails before any model call")
    void rejectsIncompleteInputBeforeCallingModel() throws Exception {
        // Given: description and contentVersion are missing.
        var incompleteInput =
                """
                {"subject": "Login"}
                """;
        var queuedJob = createQueuedJob(incompleteInput);
        var jobId = queuedJob.getId();

        // When
        var failedJob = analysisService.execute(caller, jobId);

        // Then
        assertThat(failedJob.getErrorCode()).isEqualTo("AI_INPUT_INVALID");
        assertThat(failedJob.getModelCallCount()).isZero();
        verify(languageModel, never()).generate(any());
    }

    @Test
    @DisplayName("A different delegated user cannot execute the job")
    void rejectsExecutionByAnotherUser() throws Exception {
        // Given
        var queuedJob = createQueuedJob(VALID_TICKET_INPUT);
        var jobId = queuedJob.getId();
        var anotherUser = new ServicePrincipal(caller.tenantId(), UUID.randomUUID());

        // When / Then
        assertThatThrownBy(() -> analysisService.execute(anotherUser, jobId))
                .isInstanceOf(AiJobException.class)
                .hasMessage("AI job was not found");

        var unchangedJob = jobRepository.findById(jobId).orElseThrow();
        assertThat(unchangedJob.getStatus()).isEqualTo(AiJobStatus.QUEUED);
        verify(languageModel, never()).generate(any());
    }

    // Prompt lifecycle and result delivery: read after the basic flow.

    @Test
    @DisplayName("A tenant-specific active prompt takes precedence over the default prompt")
    void usesTenantPromptInsteadOfGlobalDefault() throws Exception {
        // Given
        insertTenantPromptVersionTwo();
        var queuedJob = createQueuedJob(VALID_TICKET_INPUT);
        var jobId = queuedJob.getId();

        // When
        var completedJob = analysisService.execute(caller, jobId);

        // Then
        assertThat(completedJob.getPromptVersion()).isEqualTo("ticket-analysis/2.0.0");
    }

    @Test
    @DisplayName("Retiring a prompt during generation does not remove the job's pinned snapshot")
    void keepsPromptSnapshotWhenPromptIsRetired() throws Exception {
        // Given: retire the selected tenant prompt while the model is generating.
        var promptId = insertTenantPromptVersionTwo();
        var queuedJob = createQueuedJob(VALID_TICKET_INPUT);
        var jobId = queuedJob.getId();
        when(languageModel.generate(any()))
                .thenAnswer(
                        invocation -> {
                            retirePrompt(promptId);
                            return modelResult(VALID_MODEL_OUTPUT);
                        });

        // When
        var completedJob = analysisService.execute(caller, jobId);

        // Then: the job still records the exact prompt/schema it started with.
        var pinnedSchema = completedJob.getOutputSchema();
        assertThat(completedJob.getPromptVersion()).isEqualTo("ticket-analysis/2.0.0");
        assertThat(completedJob.getSystemPrompt()).isNotBlank();
        assertThat(pinnedSchema.path("additionalProperties").booleanValue()).isFalse();
    }

    @Test
    @DisplayName("Published prompt content cannot be edited in place")
    void rejectsEditingPublishedPrompt() {
        // Given
        var changePublishedPrompt =
                """
                UPDATE ai.prompt_template SET system_template = 'changed' WHERE status = 'ACTIVE'
                """;

        // When / Then: the database trigger rejects the edit.
        assertThatThrownBy(() -> executeSqlInTransaction(changePublishedPrompt))
                .isInstanceOf(RuntimeException.class);
    }

    @Test
    @DisplayName(
            "The publisher sends the saved successful result and marks it published after confirmation")
    void publishesCompletedAnalysisToRabbit() throws Exception {
        // Given: execution has committed one result event to the outbox.
        var queuedJob = createQueuedJob(VALID_TICKET_INPUT);
        var jobId = queuedJob.getId();
        analysisService.execute(caller, jobId);
        assertThat(eventRepository.count()).isEqualTo(1);

        // When: send the next pending event.
        resultPublisher.publishNext();

        // Then: the real broker received the expected payload.
        var deliveredMessage = rabbitTemplate.receive(RESULT_QUEUE, 5000);
        assertThat(deliveredMessage).isNotNull();
        var eventEnvelope = objectMapper.readTree(deliveredMessage.getBody());
        var eventData = eventEnvelope.path("data");
        var publishedEvent = loadOnlyResultEvent();

        assertThat(eventData.path("inputContentVersion").longValue()).isEqualTo(2);
        assertThat(eventData.path("suggestedCategory").asText()).isEqualTo("ACCOUNT");
        assertThat(publishedEvent.getStatus()).isEqualTo("PUBLISHED");
    }

    @Test
    @DisplayName("Failed analysis results are also delivered to RabbitMQ")
    void publishesFailedAnalysisToRabbit() throws Exception {
        // Given
        var queuedJob = createQueuedJob(VALID_TICKET_INPUT);
        var jobId = queuedJob.getId();
        when(languageModel.generate(any())).thenReturn(modelResult("invalid output"));
        analysisService.execute(caller, jobId);

        // When
        resultPublisher.publishNext();

        // Then
        var deliveredMessage = rabbitTemplate.receive(RESULT_QUEUE, 5000);
        assertThat(deliveredMessage).isNotNull();
        var eventEnvelope = objectMapper.readTree(deliveredMessage.getBody());
        var eventData = eventEnvelope.path("data");
        assertThat(eventEnvelope.path("eventType").asText()).isEqualTo("ai.analysis.failed.v1");
        assertThat(eventData.path("errorCode").asText()).isEqualTo("AI_OUTPUT_INVALID");
    }

    @Test
    @DisplayName("An unrouted result remains pending and is scheduled for retry")
    void retriesResultWhenNoQueueIsBound() throws Exception {
        // Given: a result exists, but its destination queue no longer exists.
        var queuedJob = createQueuedJob(VALID_TICKET_INPUT);
        var jobId = queuedJob.getId();
        analysisService.execute(caller, jobId);
        rabbitAdmin.deleteQueue(RESULT_QUEUE);

        // When
        resultPublisher.publishNext();

        // Then: a broker acknowledgement without a route is not considered delivered.
        var pendingEvent = loadOnlyResultEvent();
        assertThat(pendingEvent.getStatus()).isEqualTo("PENDING");
        assertThat(pendingEvent.getAttemptCount()).isEqualTo(1);
        assertThat(pendingEvent.getNextAttemptAt()).isAfter(Instant.now());
    }

    // Advanced safety cases: transaction boundaries, concurrent execution and publisher leases.

    @Test
    @DisplayName("Model generation does not hold a database transaction open")
    void callsModelOutsideDatabaseTransaction() throws Exception {
        // Given: inspect the transaction state at the moment the model is called.
        var queuedJob = createQueuedJob(VALID_TICKET_INPUT);
        var jobId = queuedJob.getId();
        when(languageModel.generate(any()))
                .thenAnswer(
                        invocation -> {
                            boolean transactionIsOpen =
                                    TransactionSynchronizationManager.isActualTransactionActive();
                            assertThat(transactionIsOpen).isFalse();
                            return modelResult(VALID_MODEL_OUTPUT);
                        });

        // When
        var completedJob = analysisService.execute(caller, jobId);

        // Then
        assertThat(completedJob.getStatus()).isEqualTo(AiJobStatus.SUCCEEDED);
        verify(languageModel, times(1)).generate(any());
    }

    @Test
    @DisplayName("A failed outbox insert rolls back the successful job completion too")
    void rollsBackCompletionWhenOutboxCannotBeSaved() throws Exception {
        // Given: model output is valid, but the database will reject the outbox insert.
        var queuedJob = createQueuedJob(VALID_TICKET_INPUT);
        var jobId = queuedJob.getId();
        rejectOutboxInserts();

        try {
            // When / Then: completion fails as one atomic database operation.
            assertThatThrownBy(() -> analysisService.execute(caller, jobId))
                    .isInstanceOf(RuntimeException.class);

            var savedJob = jobRepository.findById(jobId).orElseThrow();
            assertThat(savedJob.getStatus()).isEqualTo(AiJobStatus.RUNNING);
            assertThat(eventRepository.count()).isZero();
            Integer durableUsageRecords =
                    database.queryForObject(
                            "SELECT count(*) FROM ai.model_usage WHERE ai_job_id = ? AND status = 'SUCCEEDED'",
                            Integer.class,
                            jobId);
            assertThat(durableUsageRecords).isEqualTo(1);
        } finally {
            // Always remove the test-only failure trigger.
            executeSqlInTransaction("DROP TRIGGER IF EXISTS reject_test_outbox ON ai.outbox_event");
        }
    }

    @Test
    @DisplayName("Two concurrent execute requests only run the model once")
    void concurrentExecutionCallsModelOnce() throws Exception {
        // Given: hold the first request inside the model call.
        var queuedJob = createQueuedJob(VALID_TICKET_INPUT);
        var jobId = queuedJob.getId();
        var modelCallStarted = new CountDownLatch(1);
        var allowModelToFinish = new CountDownLatch(1);
        when(languageModel.generate(any()))
                .thenAnswer(
                        invocation -> {
                            modelCallStarted.countDown();
                            boolean allowedToFinish =
                                    allowModelToFinish.await(10, TimeUnit.SECONDS);
                            assertThat(allowedToFinish).isTrue();
                            return modelResult(VALID_MODEL_OUTPUT);
                        });

        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var firstRequest = executor.submit(() -> analysisService.execute(caller, jobId));
            try {
                boolean firstRequestReachedModel = modelCallStarted.await(10, TimeUnit.SECONDS);
                assertThat(firstRequestReachedModel).isTrue();

                // When: a second request arrives while the first is still generating.
                var secondResponse = analysisService.execute(caller, jobId);

                // Then: it sees RUNNING; it does not claim the same work.
                assertThat(secondResponse.getStatus()).isEqualTo(AiJobStatus.RUNNING);
                assertThat(eventRepository.count()).isZero();
            } finally {
                allowModelToFinish.countDown();
            }
            var firstResponse = firstRequest.get(10, TimeUnit.SECONDS);
            assertThat(firstResponse.getStatus()).isEqualTo(AiJobStatus.SUCCEEDED);
        }
        verify(languageModel, times(1)).generate(any());
        assertThat(eventRepository.count()).isEqualTo(1);
    }

    @Test
    @DisplayName(
            "An expired publisher lease can be reclaimed; the old owner cannot mark it published")
    void expiredLeaseRejectsCompletionByPreviousPublisher() throws Exception {
        // Given: the first publisher owns the event for 30 seconds.
        var queuedJob = createQueuedJob(VALID_TICKET_INPUT);
        var jobId = queuedJob.getId();
        analysisService.execute(caller, jobId);
        var databaseTransaction = new TransactionTemplate(transactionManager);
        var now = Instant.now();
        var leaseExpiresAt = now.plusSeconds(30);
        var firstPublisherToken = UUID.randomUUID();
        var secondPublisherToken = UUID.randomUUID();
        var firstClaim =
                databaseTransaction.execute(
                        status -> eventRepository.claim(now, leaseExpiresAt, firstPublisherToken));
        assertThat(firstClaim).hasSize(1);
        var eventId = firstClaim.getFirst().getId();

        // When: another publisher tries to claim before expiry.
        var blockedClaim =
                databaseTransaction.execute(
                        status -> eventRepository.claim(now, leaseExpiresAt, secondPublisherToken));

        // Then: it cannot take work that still belongs to the first publisher.
        assertThat(blockedClaim).isEmpty();

        // When: the lease expires and the second publisher claims the abandoned work.
        var afterExpiry = now.plusSeconds(31);
        var newLeaseExpiresAt = afterExpiry.plusSeconds(30);
        var reclaimedEvents =
                databaseTransaction.execute(
                        status ->
                                eventRepository.claim(
                                        afterExpiry, newLeaseExpiresAt, secondPublisherToken));

        // Then: only the current token can finish publishing.
        assertThat(reclaimedEvents).hasSize(1);
        int rejectedUpdates =
                databaseTransaction.execute(
                        status ->
                                eventRepository.markPublished(
                                        eventId, firstPublisherToken, afterExpiry));
        int acceptedUpdates =
                databaseTransaction.execute(
                        status ->
                                eventRepository.markPublished(
                                        eventId, secondPublisherToken, afterExpiry));
        assertThat(rejectedUpdates).isZero();
        assertThat(acceptedUpdates).isEqualTo(1);
    }

    // Test fixtures and infrastructure. You can read the business tests without starting here.

    @BeforeEach
    void resetDatabaseModelAndResultQueue() {
        eventRepository.deleteAll();
        database.update("DELETE FROM ai.model_usage");
        jobRepository.deleteAll();
        when(languageModel.modelId()).thenReturn("test-model-v1");
        when(languageModel.generate(any())).thenReturn(modelResult(VALID_MODEL_OUTPUT));

        rabbitAdmin.deleteQueue(RESULT_QUEUE);
        rabbitAdmin.declareQueue(new Queue(RESULT_QUEUE, false));
        var resultBinding =
                new Binding(
                        RESULT_QUEUE,
                        Binding.DestinationType.QUEUE,
                        "platform.domain.x",
                        "ai.analysis.*.v1",
                        null);
        rabbitAdmin.declareBinding(resultBinding);
    }

    private AiJob createQueuedJob(String ticketInputJson) throws Exception {
        var ticketInput = objectMapper.readTree(ticketInputJson);
        var request =
                new CreateAiJobRequest(
                        UUID.randomUUID(),
                        caller.tenantId(),
                        AiJobType.ANALYZE_TICKET,
                        "TICKET",
                        UUID.randomUUID(),
                        ticketInput,
                        caller.requestedBy(),
                        "analysis-test");
        return jobService.create(caller, request);
    }

    private AiResultEvent loadOnlyResultEvent() {
        var savedEvents = eventRepository.findAll();
        assertThat(savedEvents).hasSize(1);
        return savedEvents.getFirst();
    }

    private void executeSqlInTransaction(String sql) {
        var databaseTransaction = new TransactionTemplate(transactionManager);
        databaseTransaction.executeWithoutResult(
                status -> {
                    var query = entityManager.createNativeQuery(sql);
                    query.executeUpdate();
                });
    }

    private void rejectOutboxInserts() {
        executeSqlInTransaction(
                """
                CREATE OR REPLACE FUNCTION ai.reject_test_result() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN RAISE EXCEPTION 'Simulated write failure'; END $$
                """);
        executeSqlInTransaction(
                """
                CREATE TRIGGER reject_test_outbox BEFORE INSERT ON ai.outbox_event
                FOR EACH ROW EXECUTE FUNCTION ai.reject_test_result()
                """);
    }

    private UUID insertTenantPromptVersionTwo() {
        var promptId = UUID.randomUUID();
        var databaseTransaction = new TransactionTemplate(transactionManager);
        databaseTransaction.executeWithoutResult(
                status -> {
                    var insertPrompt =
                            entityManager.createNativeQuery(
                                    """
                    INSERT INTO ai.prompt_template
                        (id, tenant_id, job_type, name, semantic_version, system_template, user_template,
                         output_schema, checksum, status)
                    SELECT :id, :tenant, job_type, name, '2.0.0', system_template, user_template,
                        output_schema, checksum, 'ACTIVE' FROM ai.prompt_template
                        WHERE tenant_id IS NULL AND job_type = 'ANALYZE_TICKET'
                    """);
                    insertPrompt.setParameter("id", promptId);
                    insertPrompt.setParameter("tenant", caller.tenantId());
                    insertPrompt.executeUpdate();
                });
        return promptId;
    }

    private void retirePrompt(UUID promptId) {
        var databaseTransaction = new TransactionTemplate(transactionManager);
        databaseTransaction.executeWithoutResult(
                status -> {
                    var updatePrompt =
                            entityManager.createNativeQuery(
                                    "UPDATE ai.prompt_template SET status = 'RETIRED' WHERE id = :id");
                    updatePrompt.setParameter("id", promptId);
                    updatePrompt.executeUpdate();
                });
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
