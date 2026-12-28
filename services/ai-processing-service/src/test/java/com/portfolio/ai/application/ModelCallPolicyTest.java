package com.portfolio.ai.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.portfolio.ai.domain.AiJob;
import com.portfolio.ai.domain.AiJobType;
import com.portfolio.ai.infrastructure.config.ModelProviderProperties;
import com.portfolio.ai.infrastructure.persistence.ModelUsageService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class ModelCallPolicyTest {
    private final LanguageModelPort provider = mock(LanguageModelPort.class);
    private final ModelUsageService usage = mock(ModelUsageService.class);
    private final ModelProviderProperties settings = new ModelProviderProperties();
    private final Clock clock = mock(Clock.class);
    private final ObjectMapper mapper = new ObjectMapper();
    private ModelCallService modelCalls;
    private AiJob job;
    private LanguageModelPort.GenerationRequest request;
    private final LanguageModelPort.GenerationResult answer =
            new LanguageModelPort.GenerationResult("answer", 10, 5, 2, false);

    @Test
    @DisplayName("A valid response is returned and its usage is settled")
    void returnsOutputAfterRecordingUsage() {
        // Given
        when(provider.generate(any())).thenReturn(answer);
        // When
        String output = modelCalls.generate(job, request);
        // Then
        assertThat(output).isEqualTo("answer");
        verify(usage)
                .settle(
                        any(),
                        eq("SUCCEEDED"),
                        eq(answer),
                        isNull(),
                        eq(false),
                        eq(true),
                        anyLong());
    }

    @Test
    @DisplayName("A connection failure before sending may be retried once")
    void retriesSafeConnectionFailure() {
        // Given
        var connectionFailure =
                new ModelProviderException("AI_MODEL_UNAVAILABLE", true, false, true);
        when(provider.generate(any())).thenThrow(connectionFailure).thenReturn(answer);
        // When
        String output = modelCalls.generate(job, request);
        // Then
        assertThat(output).isEqualTo("answer");
        var requests = ArgumentCaptor.forClass(LanguageModelPort.GenerationRequest.class);
        verify(provider, times(2)).generate(requests.capture());
        String firstKey = requests.getAllValues().get(0).requestId();
        String retryKey = requests.getAllValues().get(1).requestId();
        assertThat(retryKey).isEqualTo(firstKey).endsWith(":initial");
    }

    @Test
    @DisplayName("An ambiguous failure is not retried without a provider idempotency guarantee")
    void doesNotRepeatPossiblyBilledRequest() {
        // Given
        when(provider.generate(any()))
                .thenThrow(new ModelProviderException("AI_MODEL_UNAVAILABLE", true, true, true));
        // When / Then
        assertThatThrownBy(() -> modelCalls.generate(job, request))
                .hasMessage("AI_MODEL_UNAVAILABLE");
        verify(provider, times(1)).generate(any());
        verify(usage)
                .settle(any(), eq("FAILED"), isNull(), anyString(), eq(true), eq(true), anyLong());
    }

    @Test
    @DisplayName("An idempotent provider still cannot exceed the configured retry count")
    void limitsIdempotentRetries() {
        // Given
        when(provider.supportsIdempotency()).thenReturn(true);
        when(provider.generate(any()))
                .thenThrow(new ModelProviderException("AI_MODEL_RATE_LIMITED", true, true, true));
        // When / Then
        assertThatThrownBy(() -> modelCalls.generate(job, request))
                .hasMessage("AI_MODEL_RATE_LIMITED");
        verify(provider, times(2)).generate(any());
    }

    @Test
    @DisplayName("A schema repair uses a different idempotency key from the initial call")
    void separatesRepairFromTransportRetry() {
        // Given
        when(provider.generate(any())).thenReturn(answer);
        var repairRequest =
                new LanguageModelPort.GenerationRequest(
                        "system",
                        "repair",
                        mapper.createObjectNode(),
                        mapper.createObjectNode(),
                        true);
        // When
        modelCalls.generate(job, request);
        modelCalls.generate(job, repairRequest);
        // Then
        var requests = ArgumentCaptor.forClass(LanguageModelPort.GenerationRequest.class);
        verify(provider, times(2)).generate(requests.capture());
        assertThat(requests.getAllValues().get(0).requestId()).endsWith(":initial");
        assertThat(requests.getAllValues().get(1).requestId()).endsWith(":repair");
    }

    @Test
    @DisplayName("An exhausted budget prevents the provider call")
    void doesNotCallProviderWhenBudgetRejects() {
        // Given
        when(usage.reserve(any(), anyString(), anyInt(), anyInt()))
                .thenThrow(ModelProviderException.blocked("BUDGET_EXCEEDED"));
        // When / Then
        assertThatThrownBy(() -> modelCalls.generate(job, request)).hasMessage("BUDGET_EXCEEDED");
        verify(provider, never()).generate(any());
    }

    @Test
    @DisplayName("An oversized input is rejected before reserving money")
    void rejectsInputBeforeBudgetAndProvider() {
        // Given
        settings.setMaxInputTokens(1);
        // When / Then
        assertThatThrownBy(() -> modelCalls.generate(job, request))
                .hasMessage("AI_INPUT_TOO_LARGE");
        verifyNoInteractions(usage);
        verify(provider, never()).generate(any());
    }

    @Test
    @DisplayName("Repeated failures open the circuit; a successful recovery probe closes it")
    void temporarilyStopsCallingFailingProvider() {
        // Given
        settings.setMaxRetries(0);
        settings.setFailureThreshold(2);
        when(provider.generate(any()))
                .thenThrow(new IllegalStateException("secret provider detail"));
        // When: two calls fail, then the circuit rejects another call locally.
        assertThatThrownBy(() -> modelCalls.generate(job, request))
                .hasMessage("AI_MODEL_UNAVAILABLE");
        assertThatThrownBy(() -> modelCalls.generate(job, request))
                .hasMessage("AI_MODEL_UNAVAILABLE");
        assertThatThrownBy(() -> modelCalls.generate(job, request))
                .hasMessage("AI_MODEL_CIRCUIT_OPEN");
        verify(provider, times(2)).generate(any());
        // Then: after the cooldown, one successful probe restores normal calls.
        when(clock.instant()).thenReturn(Instant.parse("2026-12-27T00:01:00Z"));
        doReturn(answer).when(provider).generate(any());
        assertThat(modelCalls.generate(job, request)).isEqualTo("answer");
        assertThat(modelCalls.generate(job, request)).isEqualTo("answer");
    }

    @Test
    @DisplayName(
            "Timeout returns promptly and an uninterruptible provider cannot create an unbounded queue")
    void boundsWaitingAndConcurrentWork() throws Exception {
        // Given: the provider keeps running even after cancellation.
        modelCalls.stop();
        settings.setRequestTimeout(Duration.ofMillis(150));
        settings.setMaxConcurrentCalls(1);
        settings.setMaxRetries(0);
        modelCalls =
                new ModelCallService(provider, settings, usage, new SimpleMeterRegistry(), clock);
        var providerEntered = new CountDownLatch(1);
        var releaseProvider = new CountDownLatch(1);
        var providerFinished = new CountDownLatch(1);
        when(provider.generate(any()))
                .thenAnswer(
                        invocation -> {
                            providerEntered.countDown();
                            boolean released = false;
                            while (!released) {
                                try {
                                    released = releaseProvider.await(2, TimeUnit.SECONDS);
                                } catch (InterruptedException ignored) {
                                    // Deliberately simulate a broken remote client which ignores
                                    // cancellation.
                                }
                            }
                            providerFinished.countDown();
                            return answer;
                        });
        try {
            // When
            assertThatThrownBy(() -> modelCalls.generate(job, request))
                    .hasMessage("AI_MODEL_TIMEOUT");
            assertThat(providerEntered.await(1, TimeUnit.SECONDS)).isTrue();
            assertThatThrownBy(() -> modelCalls.generate(job, request)).hasMessage("AI_MODEL_BUSY");
            // Then: only the first request reached the provider; timeout cost remains unknown.
            verify(provider, times(1)).generate(any());
            verify(usage)
                    .settle(
                            any(),
                            eq("TIMED_OUT"),
                            isNull(),
                            eq("AI_MODEL_TIMEOUT"),
                            eq(true),
                            eq(true),
                            anyLong());
        } finally {
            releaseProvider.countDown();
            assertThat(providerFinished.await(2, TimeUnit.SECONDS)).isTrue();
        }
        verify(usage, never())
                .settle(
                        any(),
                        eq("SUCCEEDED"),
                        any(),
                        any(),
                        anyBoolean(),
                        anyBoolean(),
                        anyLong());
    }

    @Test
    @DisplayName("Usage outside the reserved bounds is rejected without another provider call")
    void rejectsUntrustedUsageCounts() {
        // Given
        var invalidUsage = new LanguageModelPort.GenerationResult("answer", 1, 20000, 0, false);
        when(provider.generate(any())).thenReturn(invalidUsage);
        // When / Then
        assertThatThrownBy(() -> modelCalls.generate(job, request))
                .hasMessage("AI_MODEL_INVALID_RESPONSE");
        verify(provider, times(1)).generate(any());
    }

    @Test
    @DisplayName("Only one recovery probe may call the provider after the cooldown")
    void admitsOnlyOneRecoveryProbe() throws Exception {
        // Given: one failure opens the circuit.
        settings.setMaxRetries(0);
        settings.setFailureThreshold(1);
        when(provider.generate(any())).thenThrow(new IllegalStateException("unavailable"));
        assertThatThrownBy(() -> modelCalls.generate(job, request))
                .hasMessage("AI_MODEL_UNAVAILABLE");
        when(clock.instant()).thenReturn(Instant.parse("2026-12-27T00:01:00Z"));
        var probeEntered = new CountDownLatch(1);
        var releaseProbe = new CountDownLatch(1);
        doAnswer(
                        invocation -> {
                            probeEntered.countDown();
                            if (!releaseProbe.await(2, TimeUnit.SECONDS)) {
                                throw new IllegalStateException("Test probe was not released");
                            }
                            return answer;
                        })
                .when(provider)
                .generate(any());
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var probe = executor.submit(() -> modelCalls.generate(job, request));
            try {
                assertThat(probeEntered.await(2, TimeUnit.SECONDS)).isTrue();
                // When / Then: a concurrent request cannot join the probe.
                assertThatThrownBy(() -> modelCalls.generate(job, request))
                        .hasMessage("AI_MODEL_CIRCUIT_OPEN");
            } finally {
                releaseProbe.countDown();
            }
            assertThat(probe.get(2, TimeUnit.SECONDS)).isEqualTo("answer");
        }
        verify(provider, times(2)).generate(any());
    }

    @Test
    @DisplayName("An old in-flight success cannot close a circuit opened by a newer failure")
    void ignoresOldSuccessAfterCircuitOpened() throws Exception {
        // Given: an older request remains in flight.
        settings.setMaxRetries(0);
        settings.setFailureThreshold(1);
        var olderCallEntered = new CountDownLatch(1);
        var releaseOlderCall = new CountDownLatch(1);
        when(provider.generate(any()))
                .thenAnswer(
                        invocation -> {
                            olderCallEntered.countDown();
                            if (!releaseOlderCall.await(2, TimeUnit.SECONDS)) {
                                throw new IllegalStateException("Test call was not released");
                            }
                            return answer;
                        })
                .thenThrow(new IllegalStateException("unavailable"));
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var olderCall = executor.submit(() -> modelCalls.generate(job, request));
            try {
                assertThat(olderCallEntered.await(2, TimeUnit.SECONDS)).isTrue();
                // When: another request fails and opens the circuit.
                assertThatThrownBy(() -> modelCalls.generate(job, request))
                        .hasMessage("AI_MODEL_UNAVAILABLE");
            } finally {
                releaseOlderCall.countDown();
            }
            assertThat(olderCall.get(2, TimeUnit.SECONDS)).isEqualTo("answer");
        }
        // Then: the older success must not erase the newer failure.
        assertThatThrownBy(() -> modelCalls.generate(job, request))
                .hasMessage("AI_MODEL_CIRCUIT_OPEN");
    }

    @BeforeEach
    void prepareModelAndBudget() {
        Instant now = Instant.parse("2026-12-27T00:00:00Z");
        when(clock.instant()).thenReturn(now);
        settings.setRetryDelay(Duration.ZERO);
        job =
                AiJob.create(
                        UUID.randomUUID(),
                        UUID.randomUUID(),
                        AiJobType.ANALYZE_TICKET,
                        UUID.randomUUID(),
                        "test-hash",
                        mapper.createObjectNode(),
                        UUID.randomUUID(),
                        "test-correlation",
                        now);
        request =
                new LanguageModelPort.GenerationRequest(
                        "system",
                        "user",
                        mapper.createObjectNode(),
                        mapper.createObjectNode(),
                        false);
        var reservation =
                new ModelUsageService.Reservation(
                        UUID.randomUUID(),
                        job.getTenantId(),
                        LocalDate.of(2026, 12, 27),
                        1000,
                        null);
        when(usage.reserve(any(), anyString(), anyInt(), anyInt())).thenReturn(reservation);
        modelCalls =
                new ModelCallService(provider, settings, usage, new SimpleMeterRegistry(), clock);
    }

    @AfterEach
    void stopModelThreads() {
        modelCalls.stop();
    }
}
