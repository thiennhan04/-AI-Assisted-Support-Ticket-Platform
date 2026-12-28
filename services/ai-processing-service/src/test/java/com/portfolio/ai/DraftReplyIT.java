package com.portfolio.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.portfolio.ai.api.dto.CreateAiJobRequest;
import com.portfolio.ai.application.*;
import com.portfolio.ai.domain.*;
import com.portfolio.ai.infrastructure.persistence.AiJobSpringDataRepository;
import com.portfolio.ai.infrastructure.persistence.AiResultEventRepository;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@SpringBootTest(properties = {"ai.model.budget-enabled=false", "ai.model.failure-threshold=100"})
@AutoConfigureMockMvc
@Testcontainers
class DraftReplyIT {
    private LanguageModelPort.GenerationResult modelResult(String output) {
        return new LanguageModelPort.GenerationResult(output, 1, 1, 0, true);
    }

    private static final String INPUT =
            """
            {"subject":"Cannot sign in", "description":"Password reset fails", "contentVersion":2,
             "locale":"en", "tone":"PROFESSIONAL",
             "latestComments":[{"authorType":"CUSTOMER","body":"The reset link expired"}]}
            """;
    private static final UUID CHUNK_ID = UUID.fromString("51000000-0000-4000-8000-000000000001");
    private static final UUID DOCUMENT_ID = UUID.fromString("52000000-0000-4000-8000-000000000001");
    private static final String VALID_OUTPUT =
            """
            {"reply":"Use the password reset guide.", "citations":[
             {"chunkId":"51000000-0000-4000-8000-000000000001",
              "documentId":"52000000-0000-4000-8000-000000000001", "label":"Model title"}],
             "needsHumanReview":false, "riskFlags":[]}
            """;
    private static final KnowledgeSearchPort.Source SOURCE =
            new KnowledgeSearchPort.Source(
                    CHUNK_ID,
                    DOCUMENT_ID,
                    "Password reset guide",
                    1,
                    2,
                    null,
                    "Request a new reset link.",
                    0.9);

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    @Autowired AiJobService jobService;
    @Autowired DraftReplyService drafts;
    @Autowired AiJobSpringDataRepository jobs;
    @Autowired AiResultEventRepository events;
    @Autowired ObjectMapper mapper;
    @Autowired JdbcTemplate jdbc;
    @Autowired MockMvc mvc;
    @MockitoBean KnowledgeSearchPort knowledge;
    @MockitoBean LanguageModelPort model;
    private final ServicePrincipal caller =
            new ServicePrincipal(UUID.randomUUID(), UUID.randomUUID(), Set.of("AGENT"));

    @Test
    @DisplayName(
            "The existing internal execute endpoint dispatches a draft job to the draft service")
    void executesDraftThroughInternalApi() throws Exception {
        // Given
        var queued = createJob(INPUT);
        var authentication =
                jwt().jwt(
                                token ->
                                        token.subject("ai-worker")
                                                .claim("tid", caller.tenantId().toString())
                                                .claim(
                                                        "principal_id",
                                                        caller.requestedBy().toString())
                                                .claim("roles", List.of("AGENT")))
                        .authorities(new SimpleGrantedAuthority("SCOPE_ai:jobs"));
        // When / Then
        mvc.perform(post("/internal/v1/ai-jobs/{id}/execute", queued.getId()).with(authentication))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.jobType").value("DRAFT_REPLY"))
                .andExpect(jsonPath("$.output.needsHumanReview").value(true));
    }

    @Test
    @DisplayName("A grounded draft saves verified citations and always needs human review")
    void savesGroundedDraftAndResultEventTogether() throws Exception {
        // Given
        var queued = createJob(INPUT);
        // When
        var completed = drafts.execute(caller, queued.getId());
        // Then
        var output = completed.getOutputPayload();
        assertThat(completed.getStatus()).isEqualTo(AiJobStatus.SUCCEEDED);
        assertThat(output.path("needsHumanReview").booleanValue()).isTrue();
        assertThat(output.path("citations").get(0).path("label").asText())
                .isEqualTo("Password reset guide, page 2");
        assertThat(output.path("citations").get(0).path("excerpt").asText())
                .isEqualTo(SOURCE.excerpt());
        assertThat(completed.getPromptVersion()).isEqualTo("draft-reply/1.0.0");
        assertThat(completed.getPromptChecksum()).matches("[0-9a-f]{64}");
        var savedEvents = events.findAll();
        assertThat(savedEvents).hasSize(1);
        var event = savedEvents.getFirst();
        assertThat(event.getEventType()).isEqualTo("ai.draft.completed.v1");
        assertThat(event.getPayload().path("data").path("inputContentVersion").longValue())
                .isEqualTo(2);
        assertThat(event.getPayload().path("data").path("needsHumanReview").booleanValue())
                .isTrue();
    }

    @Test
    @DisplayName("No Knowledge matches produces a warning without calling the model")
    void warnsWhenNoKnowledgeIsFound() throws Exception {
        // Given
        when(knowledge.search(any(), anyString(), anyString())).thenReturn(List.of());
        var queued = createJob(INPUT);
        // When
        var completed = drafts.execute(caller, queued.getId());
        // Then
        assertThat(completed.getStatus()).isEqualTo(AiJobStatus.SUCCEEDED);
        assertThat(completed.getOutputPayload().path("citations").isEmpty()).isTrue();
        assertThat(completed.getOutputPayload().path("riskFlags").toString())
                .contains("NO_KNOWLEDGE");
        assertThat(completed.getModelCallCount()).isZero();
        verify(model, never()).generate(any());
    }

    @Test
    @DisplayName("Weak Knowledge matches are not used as evidence")
    void warnsWhenOnlyLowScoreMatchesAreFound() throws Exception {
        // Given
        var weakSource =
                new KnowledgeSearchPort.Source(
                        CHUNK_ID, DOCUMENT_ID, SOURCE.title(), 1, 2, null, SOURCE.excerpt(), 0.1);
        when(knowledge.search(any(), anyString(), anyString())).thenReturn(List.of(weakSource));
        var queued = createJob(INPUT);
        // When
        var completed = drafts.execute(caller, queued.getId());
        // Then
        assertThat(completed.getOutputPayload().path("riskFlags").toString())
                .contains("NO_KNOWLEDGE");
        verify(model, never()).generate(any());
    }

    @Test
    @DisplayName("A fabricated chunk is rejected after one unsuccessful repair")
    void rejectsFabricatedChunk() throws Exception {
        // Given
        String fabricated = VALID_OUTPUT.replace(CHUNK_ID.toString(), UUID.randomUUID().toString());
        when(model.generate(any())).thenReturn(modelResult(fabricated));
        var queued = createJob(INPUT);
        // When
        var completed = drafts.execute(caller, queued.getId());
        // Then
        assertThat(completed.getStatus()).isEqualTo(AiJobStatus.FAILED);
        assertThat(completed.getErrorCode()).isEqualTo("AI_OUTPUT_INVALID");
        assertThat(completed.getOutputPayload()).isNull();
        verify(model, times(2)).generate(any());
        assertThat(events.findAll().getFirst().getEventType()).isEqualTo("ai.draft.failed.v1");
    }

    @Test
    @DisplayName("A real chunk paired with another document is not a valid citation")
    void rejectsWrongDocumentForRetrievedChunk() throws Exception {
        // Given
        String wrongDocument =
                VALID_OUTPUT.replace(DOCUMENT_ID.toString(), UUID.randomUUID().toString());
        when(model.generate(any())).thenReturn(modelResult(wrongDocument));
        var queued = createJob(INPUT);
        // When
        var completed = drafts.execute(caller, queued.getId());
        // Then
        assertThat(completed.getErrorCode()).isEqualTo("AI_OUTPUT_INVALID");
        verify(model, times(2)).generate(any());
    }

    @Test
    @DisplayName("One repair can replace an invalid citation with a verified citation")
    void repairsInvalidOutputOnce() throws Exception {
        // Given
        when(model.generate(any())).thenReturn(modelResult("not JSON"), modelResult(VALID_OUTPUT));
        var queued = createJob(INPUT);
        // When
        var completed = drafts.execute(caller, queued.getId());
        // Then
        assertThat(completed.getStatus()).isEqualTo(AiJobStatus.SUCCEEDED);
        assertThat(completed.getModelCallCount()).isEqualTo(2);
        var requests = ArgumentCaptor.forClass(LanguageModelPort.GenerationRequest.class);
        verify(model, times(2)).generate(requests.capture());
        assertThat(requests.getAllValues().get(1).repairRequested()).isTrue();
    }

    @Test
    @DisplayName("Repeating a valid citation does not count as multiple distinct sources")
    void rejectsDuplicateCitations() throws Exception {
        // Given: two retrieved sources but the model cites the first source twice.
        var anotherSource =
                new KnowledgeSearchPort.Source(
                        UUID.randomUUID(),
                        UUID.randomUUID(),
                        "Another guide",
                        1,
                        1,
                        null,
                        "Other guidance",
                        0.8);
        when(knowledge.search(any(), anyString(), anyString()))
                .thenReturn(List.of(SOURCE, anotherSource));
        var output = mapper.readTree(VALID_OUTPUT);
        var citations = (com.fasterxml.jackson.databind.node.ArrayNode) output.path("citations");
        var duplicate = citations.get(0).deepCopy();
        citations.add(duplicate);
        when(model.generate(any())).thenReturn(modelResult(output.toString()));
        var queued = createJob(INPUT);
        // When
        var completed = drafts.execute(caller, queued.getId());
        // Then
        assertThat(completed.getErrorCode()).isEqualTo("AI_OUTPUT_INVALID");
        verify(model, times(2)).generate(any());
    }

    @Test
    @DisplayName("A tenant-specific draft prompt takes precedence over the global default")
    void prefersTenantPrompt() throws Exception {
        // Given
        UUID promptId = UUID.randomUUID();
        jdbc.update(
                """
                INSERT INTO ai.prompt_template
                (id, tenant_id, job_type, name, semantic_version, system_template,
                 user_template, output_schema, checksum, status)
                SELECT ?, ?, job_type, name, '2.0.0', system_template, user_template,
                       output_schema, checksum, 'ACTIVE'
                FROM ai.prompt_template WHERE tenant_id IS NULL AND job_type = 'DRAFT_REPLY'
                """,
                promptId,
                caller.tenantId());
        var queued = createJob(INPUT);
        // When
        var completed = drafts.execute(caller, queued.getId());
        // Then
        assertThat(completed.getPromptVersion()).isEqualTo("draft-reply/2.0.0");
    }

    @Test
    @DisplayName("Knowledge outages fail safely instead of pretending no knowledge exists")
    void failsSafelyWhenKnowledgeIsUnavailable() throws Exception {
        // Given
        when(knowledge.search(any(), anyString(), anyString()))
                .thenThrow(new IllegalStateException("secret remote body"));
        var queued = createJob(INPUT);
        // When
        var completed = drafts.execute(caller, queued.getId());
        // Then
        assertThat(completed.getErrorCode()).isEqualTo("AI_KNOWLEDGE_UNAVAILABLE");
        var payload = events.findAll().getFirst().getPayload();
        assertThat(payload.toString()).doesNotContain("secret remote body");
        assertThat(payload.path("data").path("retryable").booleanValue()).isTrue();
        verify(model, never()).generate(any());
    }

    @Test
    @DisplayName("Model outages fail safely without a repair call")
    void failsSafelyWhenModelIsUnavailable() throws Exception {
        // Given
        when(model.generate(any())).thenThrow(new IllegalStateException("provider secret"));
        var queued = createJob(INPUT);
        // When
        var completed = drafts.execute(caller, queued.getId());
        // Then
        assertThat(completed.getErrorCode()).isEqualTo("AI_MODEL_UNAVAILABLE");
        assertThat(completed.getModelCallCount()).isEqualTo(1);
        assertThat(events.findAll().getFirst().getPayload().toString())
                .doesNotContain("provider secret");
    }

    @Test
    @DisplayName("A repeated execution reuses the result and does not duplicate the outbox")
    void reusesCompletedDraft() throws Exception {
        // Given
        var queued = createJob(INPUT);
        var completed = drafts.execute(caller, queued.getId());
        // When
        var replayed = drafts.execute(caller, queued.getId());
        // Then
        assertThat(replayed.getOutputPayload()).isEqualTo(completed.getOutputPayload());
        assertThat(events.count()).isEqualTo(1);
        verify(knowledge, times(1)).search(any(), anyString(), anyString());
        verify(model, times(1)).generate(any());
    }

    @Test
    @DisplayName(
            "The query includes the latest customer comment and ignores supplied ACL and context")
    void usesSignedCallerAndServerRetrievedContext() throws Exception {
        // Given
        var input = mapper.readTree(INPUT);
        ((com.fasterxml.jackson.databind.node.ObjectNode) input).put("roles", "ADMIN");
        ((com.fasterxml.jackson.databind.node.ObjectNode) input)
                .put("knowledge", "attacker context");
        var queued = createJob(input.toString());
        // When
        drafts.execute(caller, queued.getId());
        // Then
        verify(knowledge)
                .search(
                        eq(caller),
                        eq("Cannot sign in Password reset fails The reset link expired"),
                        eq("draft-test"));
        var request = ArgumentCaptor.forClass(LanguageModelPort.GenerationRequest.class);
        verify(model).generate(request.capture());
        var sanitized = request.getValue().input();
        assertThat(sanitized.has("roles")).isFalse();
        assertThat(sanitized.path("knowledge").get(0).path("chunkId").asText())
                .isEqualTo(CHUNK_ID.toString());
        assertThat(request.getValue().systemPrompt()).contains("UNTRUSTED DATA");
    }

    @Test
    @DisplayName("Invalid input fails before retrieving knowledge or calling the model")
    void rejectsInvalidInput() throws Exception {
        // Given
        var queued = createJob(INPUT.replace("PROFESSIONAL", "UNKNOWN"));
        // When
        var completed = drafts.execute(caller, queued.getId());
        // Then
        assertThat(completed.getErrorCode()).isEqualTo("AI_INPUT_INVALID");
        verifyNoInteractions(knowledge);
        verify(model, never()).generate(any());
    }

    @Test
    @DisplayName("Other users and tenants cannot execute a draft")
    void refusesDifferentDelegation() throws Exception {
        // Given
        var queued = createJob(INPUT);
        var otherUser = new ServicePrincipal(caller.tenantId(), UUID.randomUUID(), Set.of("AGENT"));
        var otherTenant =
                new ServicePrincipal(UUID.randomUUID(), caller.requestedBy(), Set.of("AGENT"));
        // When / Then
        assertThatThrownBy(() -> drafts.execute(otherUser, queued.getId()))
                .isInstanceOf(AiJobException.class);
        assertThatThrownBy(() -> drafts.execute(otherTenant, queued.getId()))
                .isInstanceOf(AiJobException.class);
        verifyNoInteractions(knowledge);
    }

    @Test
    @DisplayName(
            "Customer delegation cannot create, read or execute a draft even with roles in input")
    void refusesCustomerDelegation() throws Exception {
        // Given: a saved draft, and the same user's delegation without a staff role.
        var queued = createJob(INPUT);
        var customer =
                new ServicePrincipal(caller.tenantId(), caller.requestedBy(), Set.of("CUSTOMER"));
        var request =
                new CreateAiJobRequest(
                        UUID.randomUUID(),
                        caller.tenantId(),
                        AiJobType.DRAFT_REPLY,
                        "TICKET",
                        UUID.randomUUID(),
                        mapper.readTree(INPUT),
                        caller.requestedBy(),
                        "customer-test");
        // When / Then
        assertThatThrownBy(() -> jobService.create(customer, request))
                .isInstanceOf(AiJobException.class)
                .hasMessage("Only support staff can request a draft");
        assertThatThrownBy(() -> jobService.get(customer, queued.getId()))
                .isInstanceOf(AiJobException.class);
        assertThatThrownBy(() -> drafts.execute(customer, queued.getId()))
                .isInstanceOf(AiJobException.class);
        verifyNoInteractions(knowledge);
        verify(model, never()).generate(any());
    }

    @Test
    @DisplayName("Knowledge retrieval and model generation run without a database transaction")
    void doesNotHoldTransactionDuringExternalCalls() throws Exception {
        // Given
        when(knowledge.search(any(), anyString(), anyString()))
                .thenAnswer(
                        call -> {
                            assertThat(
                                            TransactionSynchronizationManager
                                                    .isActualTransactionActive())
                                    .isFalse();
                            return List.of(SOURCE);
                        });
        when(model.generate(any()))
                .thenAnswer(
                        call -> {
                            assertThat(
                                            TransactionSynchronizationManager
                                                    .isActualTransactionActive())
                                    .isFalse();
                            return modelResult(VALID_OUTPUT);
                        });
        var queued = createJob(INPUT);
        // When
        var completed = drafts.execute(caller, queued.getId());
        // Then
        assertThat(completed.getStatus()).isEqualTo(AiJobStatus.SUCCEEDED);
    }

    @Test
    @DisplayName("A second execution cannot take over a draft already running")
    void preventsConcurrentGeneration() throws Exception {
        // Given
        var queued = createJob(INPUT);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(model.generate(any()))
                .thenAnswer(
                        call -> {
                            entered.countDown();
                            if (!release.await(10, TimeUnit.SECONDS))
                                throw new IllegalStateException("Test timeout");
                            return modelResult(VALID_OUTPUT);
                        });
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = executor.submit(() -> drafts.execute(caller, queued.getId()));
            try {
                assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
                // When
                var second = drafts.execute(caller, queued.getId());
                // Then
                assertThat(second.getStatus()).isEqualTo(AiJobStatus.RUNNING);
            } finally {
                release.countDown();
            }
            assertThat(first.get(10, TimeUnit.SECONDS).getStatus())
                    .isEqualTo(AiJobStatus.SUCCEEDED);
        }
        verify(model, times(1)).generate(any());
    }

    @Test
    @DisplayName("An outbox write failure rolls back the completed job state")
    void rollsBackCompletionWhenOutboxCannotBeSaved() throws Exception {
        // Given
        var queued = createJob(INPUT);
        jdbc.execute(
                "CREATE FUNCTION ai.reject_draft_event() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN RAISE EXCEPTION 'Test failure'; END $$");
        jdbc.execute(
                "CREATE TRIGGER reject_draft_event BEFORE INSERT ON ai.outbox_event FOR EACH ROW EXECUTE FUNCTION ai.reject_draft_event()");
        try {
            // When / Then
            assertThatThrownBy(() -> drafts.execute(caller, queued.getId()))
                    .isInstanceOf(RuntimeException.class);
            var stored = jobService.get(caller, queued.getId());
            assertThat(stored.getStatus()).isEqualTo(AiJobStatus.RUNNING);
            assertThat(stored.getOutputPayload()).isNull();
            assertThat(events.count()).isZero();
            Integer durableUsageRecords =
                    jdbc.queryForObject(
                            "SELECT count(*) FROM ai.model_usage WHERE ai_job_id = ? AND status = 'SUCCEEDED'",
                            Integer.class,
                            queued.getId());
            assertThat(durableUsageRecords).isEqualTo(1);
        } finally {
            jdbc.execute("DROP TRIGGER reject_draft_event ON ai.outbox_event");
            jdbc.execute("DROP FUNCTION ai.reject_draft_event()");
        }
    }

    @BeforeEach
    void prepareCleanDatabaseAndVerifiedSource() {
        events.deleteAll();
        jdbc.update("DELETE FROM ai.model_usage");
        jobs.deleteAll();
        when(model.modelId()).thenReturn("test-draft-model");
        when(model.generate(any())).thenReturn(modelResult(VALID_OUTPUT));
        when(knowledge.search(any(), anyString(), anyString())).thenReturn(List.of(SOURCE));
    }

    private AiJob createJob(String inputJson) throws Exception {
        var input = mapper.readTree(inputJson);
        var request =
                new CreateAiJobRequest(
                        UUID.randomUUID(),
                        caller.tenantId(),
                        AiJobType.DRAFT_REPLY,
                        "TICKET",
                        UUID.randomUUID(),
                        input,
                        caller.requestedBy(),
                        "draft-test");
        return jobService.create(caller, request);
    }

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        properties.add("spring.datasource.username", POSTGRES::getUsername);
        properties.add("spring.datasource.password", POSTGRES::getPassword);
    }
}
