package com.portfolio.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.portfolio.ai.api.dto.CreateAiJobRequest;
import com.portfolio.ai.application.*;
import com.portfolio.ai.domain.*;
import com.portfolio.ai.infrastructure.config.ModelProviderProperties;
import com.portfolio.ai.infrastructure.persistence.ModelUsageService;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@SpringBootTest(properties = {"ai.model.budget-enabled=true", "ai.model.failure-threshold=100"})
@Testcontainers
class ModelBudgetIT {
    private static final String VALID_OUTPUT =
            """
            {"summary":"Cannot sign in", "category":"ACCOUNT", "priority":"HIGH", "rationale":"Login problem"}
            """;

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    @Container
    static final GenericContainer<?> REDIS =
            new GenericContainer<>("redis:8.2.1-alpine").withExposedPorts(6379);

    @Autowired AiJobService jobs;
    @Autowired AnalysisService analysis;
    @Autowired DraftReplyService drafts;
    @Autowired ModelUsageService usage;
    @Autowired com.portfolio.ai.infrastructure.persistence.AiJobSpringDataRepository jobRepository;
    @Autowired com.portfolio.ai.infrastructure.persistence.AnalysisPromptRepository prompts;
    @Autowired ModelProviderProperties settings;
    @Autowired ObjectMapper mapper;
    @Autowired JdbcTemplate database;
    @Autowired StringRedisTemplate redis;
    @Autowired PlatformTransactionManager transactions;
    @Autowired Clock clock;
    @MockitoBean LanguageModelPort provider;
    @MockitoBean KnowledgeSearchPort knowledge;
    private ServicePrincipal caller;

    @Test
    @DisplayName("An exhausted budget fails the job safely without calling the provider")
    void failsBeforeProviderWhenBudgetIsZero() throws Exception {
        // Given
        settings.setDailyBudgetUsd(BigDecimal.ZERO);
        AiJob queued = createJob(AiJobType.ANALYZE_TICKET);
        // When
        AiJob completed = analysis.execute(caller, queued.getId());
        // Then
        assertThat(completed.getStatus()).isEqualTo(AiJobStatus.FAILED);
        assertThat(completed.getErrorCode()).isEqualTo("BUDGET_EXCEEDED");
        assertThat(completed.getProviderAttemptCount()).isZero();
        verify(provider, never()).generate(any());
    }

    @Test
    @DisplayName(
            "Successful analysis records tokens, cached tokens, latency and estimated dollar cost")
    void savesUsageAndReleasesUnusedReservation() throws Exception {
        // Given: 10 regular input + 10 cached input + 5 output tokens cost 22.5 micro-USD.
        AiJob queued = createJob(AiJobType.ANALYZE_TICKET);
        // When
        AiJob completed = analysis.execute(caller, queued.getId());
        // Then: accounting rounds upwards to 23 micro-USD, never floating-point dollars.
        assertThat(completed.getStatus()).isEqualTo(AiJobStatus.SUCCEEDED);
        assertThat(completed.getInputTokens()).isEqualTo(20);
        assertThat(completed.getCachedInputTokens()).isEqualTo(10);
        assertThat(completed.getOutputTokens()).isEqualTo(5);
        assertThat(completed.getEstimatedCostUsd()).isEqualByComparingTo("0.000023");
        assertThat(completed.getProviderAttemptCount()).isEqualTo(1);
        assertThat(completed.isUsageEstimated()).isFalse();
        Long reserved =
                database.queryForObject(
                        "SELECT reserved_micro_usd FROM ai.daily_model_budget WHERE tenant_id = ?",
                        Long.class,
                        caller.tenantId());
        assertThat(reserved).isZero();
    }

    @Test
    @DisplayName("A schema repair and its initial response are charged as two physical calls")
    void accountsForBothInitialAndRepairCalls() throws Exception {
        // Given
        var invalid = new LanguageModelPort.GenerationResult("not JSON", 20, 5, 10, false);
        var valid = new LanguageModelPort.GenerationResult(VALID_OUTPUT, 20, 5, 10, false);
        when(provider.generate(any())).thenReturn(invalid, valid);
        AiJob queued = createJob(AiJobType.ANALYZE_TICKET);
        // When
        AiJob completed = analysis.execute(caller, queued.getId());
        // Then
        assertThat(completed.getStatus()).isEqualTo(AiJobStatus.SUCCEEDED);
        assertThat(completed.getModelCallCount()).isEqualTo(2);
        assertThat(completed.getProviderAttemptCount()).isEqualTo(2);
        assertThat(completed.getEstimatedCostUsd()).isEqualByComparingTo("0.000046");
    }

    @Test
    @DisplayName("A safe transport retry is a second physical attempt, not a schema repair")
    void accountsForRetrySeparatelyFromRepair() throws Exception {
        // Given
        when(provider.generate(any()))
                .thenThrow(new ModelProviderException("AI_MODEL_UNAVAILABLE", true, false, true))
                .thenReturn(new LanguageModelPort.GenerationResult(VALID_OUTPUT, 20, 5, 10, false));
        AiJob queued = createJob(AiJobType.ANALYZE_TICKET);
        // When
        AiJob completed = analysis.execute(caller, queued.getId());
        // Then
        assertThat(completed.getModelCallCount()).isEqualTo(1);
        assertThat(completed.getProviderAttemptCount()).isEqualTo(2);
        assertThat(completed.getEstimatedCostUsd()).isEqualByComparingTo("0.000023");
    }

    @Test
    @DisplayName("A Redis failure blocks new model work instead of bypassing the budget")
    void failsClosedWhenRedisCannotReadBudget() throws Exception {
        // Given: the wrong Redis type simulates an unavailable budget operation.
        LocalDate day = clock.instant().atZone(ZoneOffset.UTC).toLocalDate();
        String key = "ai:model-budget:{" + caller.tenantId() + ":" + day + "}";
        redis.opsForValue().set(key, "wrong-type");
        AiJob queued = createJob(AiJobType.ANALYZE_TICKET);
        // When
        AiJob completed = analysis.execute(caller, queued.getId());
        // Then
        assertThat(completed.getErrorCode()).isEqualTo("AI_BUDGET_UNAVAILABLE");
        verify(provider, never()).generate(any());
    }

    @Test
    @DisplayName("A draft without knowledge costs no tokens and does not require model budget")
    void noKnowledgeFallbackDoesNotSpendBudget() throws Exception {
        // Given
        settings.setDailyBudgetUsd(BigDecimal.ZERO);
        when(knowledge.search(any(), anyString(), anyString())).thenReturn(List.of());
        AiJob queued = createJob(AiJobType.DRAFT_REPLY);
        // When
        AiJob completed = drafts.execute(caller, queued.getId());
        // Then
        assertThat(completed.getStatus()).isEqualTo(AiJobStatus.SUCCEEDED);
        assertThat(completed.getEstimatedCostUsd()).isZero();
        assertThat(completed.getInputTokens()).isZero();
        verify(provider, never()).generate(any());
    }

    @Test
    @DisplayName("Two concurrent requests cannot reserve more than one remaining budget allowance")
    void atomicallyReservesBudgetAcrossConcurrentJobs() throws Exception {
        // Given: reserve 100 input + 10 output * 2 = 120 micro-USD per request.
        settings.setMaxOutputTokens(10);
        settings.setDailyBudgetUsd(new BigDecimal("0.000120"));
        AiJob firstJob = createRunningJob();
        AiJob secondJob = createRunningJob();
        var startTogether = new CountDownLatch(1);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            // When
            var first = executor.submit(() -> reserveAfterSignal(firstJob, startTogether));
            var second = executor.submit(() -> reserveAfterSignal(secondJob, startTogether));
            startTogether.countDown();
            List<String> outcomes =
                    List.of(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS));
            // Then
            assertThat(outcomes).containsExactlyInAnyOrder("RESERVED", "BUDGET_EXCEEDED");
            Long reserved =
                    database.queryForObject(
                            "SELECT reserved_micro_usd FROM ai.daily_model_budget WHERE tenant_id = ?",
                            Long.class,
                            caller.tenantId());
            assertThat(reserved).isEqualTo(120);
        }
    }

    @Test
    @DisplayName("Deleting the Redis cache cannot restore already spent or reserved money")
    void rebuildsRedisFromDurableBudget() throws Exception {
        // Given
        settings.setMaxOutputTokens(10);
        settings.setDailyBudgetUsd(new BigDecimal("0.000120"));
        AiJob runningJob = createRunningJob();
        usage.reserve(runningJob, "first", 1, 100);
        LocalDate day = clock.instant().atZone(ZoneOffset.UTC).toLocalDate();
        redis.delete("ai:model-budget:{" + caller.tenantId() + ":" + day + "}");
        // When / Then: PostgreSQL remains authoritative even when the Redis key disappeared.
        assertThatThrownBy(() -> usage.reserve(runningJob, "second", 1, 100))
                .hasMessage("BUDGET_EXCEEDED");
        var snapshot = usage.reconcile(caller.tenantId(), day);
        assertThat(snapshot.used()).isEqualTo(120);
    }

    @Test
    @DisplayName("A timeout keeps the worst-case charge and settling it twice cannot refund it")
    void keepsUnknownCostConservativelyAndSettlesOnce() throws Exception {
        // Given
        settings.setMaxOutputTokens(10);
        AiJob runningJob = createRunningJob();
        var reservation = usage.reserve(runningJob, "first", 1, 100);
        // When
        usage.settle(reservation, "TIMED_OUT", null, "AI_MODEL_TIMEOUT", true, true, 100);
        var lateResult = new LanguageModelPort.GenerationResult(VALID_OUTPUT, 20, 5, 10, false);
        usage.settle(reservation, "SUCCEEDED", lateResult, null, false, true, 200);
        // Then
        Long spent =
                database.queryForObject(
                        "SELECT spent_micro_usd FROM ai.daily_model_budget WHERE tenant_id = ?",
                        Long.class,
                        caller.tenantId());
        assertThat(spent).isEqualTo(120);
    }

    @Test
    @DisplayName("Daily limits reset at UTC midnight without losing yesterday's accounting")
    void separatesBudgetByUtcDay() throws Exception {
        // Given
        settings.setMaxOutputTokens(10);
        settings.setDailyBudgetUsd(new BigDecimal("0.000120"));
        AiJob runningJob = createRunningJob();
        Clock yesterday = Clock.fixed(Instant.parse("2026-12-26T23:59:59Z"), ZoneOffset.UTC);
        Clock today = Clock.fixed(Instant.parse("2026-12-27T00:00:00Z"), ZoneOffset.UTC);
        var yesterdayUsage =
                new ModelUsageService(database, redis, settings, yesterday, transactions);
        var todayUsage = new ModelUsageService(database, redis, settings, today, transactions);
        // When
        yesterdayUsage.reserve(runningJob, "yesterday", 1, 100);
        todayUsage.reserve(runningJob, "today", 1, 100);
        // Then
        Integer days =
                database.queryForObject(
                        "SELECT count(*) FROM ai.daily_model_budget WHERE tenant_id = ?",
                        Integer.class,
                        caller.tenantId());
        assertThat(days).isEqualTo(2);
    }

    @Test
    @DisplayName("A grounded draft obeys the same budget protection as ticket analysis")
    void blocksGroundedDraftBeforeModelWhenBudgetIsExhausted() throws Exception {
        // Given: knowledge exists, so the pipeline would normally call the model.
        settings.setDailyBudgetUsd(BigDecimal.ZERO);
        var source =
                new KnowledgeSearchPort.Source(
                        UUID.randomUUID(),
                        UUID.randomUUID(),
                        "Reset guide",
                        1,
                        1,
                        null,
                        "Request a new reset link.",
                        0.9);
        when(knowledge.search(any(), anyString(), anyString())).thenReturn(List.of(source));
        AiJob queued = createJob(AiJobType.DRAFT_REPLY);
        // When
        AiJob completed = drafts.execute(caller, queued.getId());
        // Then
        assertThat(completed.getErrorCode()).isEqualTo("BUDGET_EXCEEDED");
        assertThat(completed.getProviderAttemptCount()).isZero();
        verify(provider, never()).generate(any());
    }

    @Test
    @DisplayName("Spending one tenant's allowance cannot consume another tenant's budget")
    void isolatesTenantAllowances() throws Exception {
        // Given
        settings.setMaxOutputTokens(10);
        settings.setDailyBudgetUsd(new BigDecimal("0.000120"));
        AiJob firstTenantJob = createRunningJob();
        usage.reserve(firstTenantJob, "first-tenant", 1, 100);
        caller = new ServicePrincipal(UUID.randomUUID(), UUID.randomUUID(), Set.of("AGENT"));
        AiJob secondTenantJob = createRunningJob();
        // When
        var secondReservation = usage.reserve(secondTenantJob, "second-tenant", 1, 100);
        // Then
        assertThat(secondReservation.tenantId()).isEqualTo(secondTenantJob.getTenantId());
        assertThat(secondReservation.maximumCost()).isEqualTo(120);
    }

    @BeforeEach
    void prepareIndependentTenantAndPrices() {
        caller = new ServicePrincipal(UUID.randomUUID(), UUID.randomUUID(), Set.of("AGENT"));
        settings.setDailyBudgetUsd(new BigDecimal("5.00"));
        settings.setInputUsdPerMillion(BigDecimal.ONE);
        settings.setOutputUsdPerMillion(new BigDecimal("2"));
        settings.setCachedInputUsdPerMillion(new BigDecimal("0.25"));
        settings.setMaxOutputTokens(1500);
        when(provider.modelId()).thenReturn("test-model");
        when(provider.generate(any()))
                .thenReturn(new LanguageModelPort.GenerationResult(VALID_OUTPUT, 20, 5, 10, false));
    }

    private AiJob createJob(AiJobType type) throws Exception {
        var input =
                mapper.readTree(
                        """
                {"subject":"Cannot sign in", "description":"Password reset fails", "contentVersion":1}
                """);
        var request =
                new CreateAiJobRequest(
                        UUID.randomUUID(),
                        caller.tenantId(),
                        type,
                        "TICKET",
                        UUID.randomUUID(),
                        input,
                        caller.requestedBy(),
                        "budget-test");
        return jobs.create(caller, request);
    }

    private AiJob createRunningJob() throws Exception {
        AiJob job = createJob(AiJobType.ANALYZE_TICKET);
        var prompt =
                prompts.findByTenantIdAndJobTypeAndStatus(null, "ANALYZE_TICKET", "ACTIVE")
                        .orElseThrow();
        job.startWithPrompt(prompt, "test-model", clock.instant());
        return jobRepository.saveAndFlush(job);
    }

    private String reserveAfterSignal(AiJob job, CountDownLatch startTogether) throws Exception {
        startTogether.await();
        try {
            usage.reserve(job, job.getId() + ":initial", 1, 100);
            return "RESERVED";
        } catch (ModelProviderException rejected) {
            return rejected.code();
        }
    }

    @DynamicPropertySource
    static void connectIsolatedDatabases(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        properties.add("spring.datasource.username", POSTGRES::getUsername);
        properties.add("spring.datasource.password", POSTGRES::getPassword);
        properties.add("spring.data.redis.host", REDIS::getHost);
        properties.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
    }
}
