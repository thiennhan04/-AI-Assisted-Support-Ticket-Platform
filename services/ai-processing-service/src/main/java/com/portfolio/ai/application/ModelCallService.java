package com.portfolio.ai.application;

import com.portfolio.ai.application.LanguageModelPort.GenerationRequest;
import com.portfolio.ai.application.LanguageModelPort.GenerationResult;
import com.portfolio.ai.domain.AiJob;
import com.portfolio.ai.infrastructure.config.ModelProviderProperties;
import com.portfolio.ai.infrastructure.persistence.ModelUsageService;
import com.portfolio.ai.infrastructure.persistence.ModelUsageService.Reservation;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.springframework.stereotype.Service;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/** One place to read the provider policy: limits -> circuit -> budget -> call -> accounting. */
@Service
public class ModelCallService {
    private final LanguageModelPort provider;
    private final ModelProviderProperties settings;
    private final ModelUsageService usage;
    private final MeterRegistry metrics;
    private final Clock clock;
    private final ThreadPoolExecutor executor;
    private int consecutiveFailures;
    private Instant circuitOpenUntil;
    private boolean recoveryProbeRunning;
    private long circuitGeneration;

    public ModelCallService(
            LanguageModelPort provider,
            ModelProviderProperties settings,
            ModelUsageService usage,
            MeterRegistry metrics,
            Clock clock) {
        this.provider = provider;
        this.settings = settings;
        this.usage = usage;
        this.metrics = metrics;
        this.clock = clock;
        int workerCount = settings.getMaxConcurrentCalls();
        executor =
                new ThreadPoolExecutor(
                        workerCount,
                        workerCount,
                        0,
                        TimeUnit.MILLISECONDS,
                        new SynchronousQueue<>(),
                        task -> {
                            Thread worker = new Thread(task, "ai-model-call");
                            worker.setDaemon(true);
                            return worker;
                        },
                        new ThreadPoolExecutor.AbortPolicy());
    }

    public String generate(AiJob job, GenerationRequest request) {
        // 1. Reject oversized input before reserving money or starting network work.
        int inputTokenBound = estimateInputBound(request);
        if (inputTokenBound > settings.getMaxInputTokens()) {
            throw ModelProviderException.blocked("AI_INPUT_TOO_LARGE");
        }
        String phase = "initial";
        if (request.repairRequested()) {
            phase = "repair";
        }
        String requestId = job.getId() + ":" + phase;
        GenerationRequest providerRequest =
                request.forProvider(
                        requestId,
                        job.getCorrelationId(),
                        incomingTraceparent(),
                        settings.getMaxOutputTokens());
        boolean calledBeforeRetry = false;
        // 2. A transport retry repeats the same logical request, not a schema repair.
        int maximumAttempts = 1 + settings.getMaxRetries();
        for (int attempt = 1; attempt <= maximumAttempts; attempt++) {
            try {
                return attempt(job, providerRequest, inputTokenBound, attempt);
            } catch (ModelProviderException failure) {
                calledBeforeRetry = calledBeforeRetry || failure.providerCalled();
                boolean safeToRetry =
                        !failure.requestMayHaveBeenSent() || provider.supportsIdempotency();
                boolean retriesRemain = attempt < maximumAttempts;
                if (!failure.retryable() || !safeToRetry || !retriesRemain) {
                    throw new ModelProviderException(
                            failure.code(),
                            failure.retryable(),
                            failure.requestMayHaveBeenSent(),
                            calledBeforeRetry);
                }
                metrics.counter("ai.model.retries").increment();
                pauseBeforeRetry(calledBeforeRetry);
            }
        }
        throw new IllegalStateException("Model attempt limit was not enforced");
    }

    private String attempt(
            AiJob job, GenerationRequest request, int inputTokenBound, int attemptNumber) {
        // 3. An open circuit or exhausted budget stops the call before it reaches the provider.
        CircuitPermit permit = acquireCircuit();
        Reservation reservation;
        try {
            reservation = usage.reserve(job, request.requestId(), attemptNumber, inputTokenBound);
        } catch (RuntimeException rejected) {
            releaseUnusedProbe(permit);
            throw rejected;
        }
        FutureTask<GenerationResult> task = new FutureTask<>(() -> provider.generate(request));
        long started = System.nanoTime();
        try {
            // No queue: timed-out providers which ignore interruption still occupy their worker.
            executor.execute(task);
        } catch (RejectedExecutionException busy) {
            releaseUnusedProbe(permit);
            usage.settle(reservation, "NOT_SENT", null, "AI_MODEL_BUSY", false, false, 0);
            throw ModelProviderException.blocked("AI_MODEL_BUSY");
        }
        metrics.counter("ai.model.calls", "jobType", job.getJobType().name()).increment();
        GenerationResult result;
        try {
            // 4. Wait only for the configured duration, without holding a DB transaction.
            result = task.get(settings.getRequestTimeout().toMillis(), TimeUnit.MILLISECONDS);
            validateResult(result, inputTokenBound);
        } catch (TimeoutException timeout) {
            task.cancel(true);
            // Cancellation can race with task startup. Once accepted, assume it may have sent.
            boolean sent = true;
            recordFailure(permit);
            usage.settle(
                    reservation,
                    "TIMED_OUT",
                    null,
                    "AI_MODEL_TIMEOUT",
                    sent,
                    sent,
                    elapsed(started));
            metrics.counter("ai.model.timeouts").increment();
            throw new ModelProviderException("AI_MODEL_TIMEOUT", true, sent, sent);
        } catch (InterruptedException interrupted) {
            task.cancel(true);
            boolean sent = true;
            releaseUnusedProbe(permit);
            usage.settle(
                    reservation,
                    "FAILED",
                    null,
                    "AI_MODEL_INTERRUPTED",
                    sent,
                    sent,
                    elapsed(started));
            Thread.currentThread().interrupt();
            throw new ModelProviderException("AI_MODEL_INTERRUPTED", false, sent, sent);
        } catch (ExecutionException failed) {
            ModelProviderException failure = safeFailure(failed.getCause());
            recordFailure(permit);
            usage.settle(
                    reservation,
                    "FAILED",
                    null,
                    failure.code(),
                    failure.requestMayHaveBeenSent(),
                    true,
                    elapsed(started));
            throw failure;
        } catch (ModelProviderException invalidResponse) {
            recordFailure(permit);
            usage.settle(
                    reservation,
                    "FAILED",
                    null,
                    invalidResponse.code(),
                    true,
                    true,
                    elapsed(started));
            throw invalidResponse;
        }
        recordSuccess(permit);
        // 5. Persist actual usage and release the unused part of the reservation.
        usage.settle(reservation, "SUCCEEDED", result, null, false, true, elapsed(started));
        metrics.counter("ai.model.attempts", "result", "success").increment();
        return result.output();
    }

    private ModelProviderException safeFailure(Throwable failure) {
        if (failure instanceof ModelProviderException providerFailure) {
            return providerFailure;
        }
        // Unknown failures are not automatically retried: execution/billing may be ambiguous.
        return new ModelProviderException("AI_MODEL_UNAVAILABLE", false, true, true);
    }

    private void validateResult(GenerationResult result, int inputTokenBound) {
        if (result == null
                || result.output() == null
                || result.output().length() > 24000
                || result.inputTokens() < 0
                || result.inputTokens() > inputTokenBound
                || result.outputTokens() < 0
                || result.outputTokens() > settings.getMaxOutputTokens()
                || result.cachedInputTokens() < 0
                || result.cachedInputTokens() > result.inputTokens()) {
            throw new ModelProviderException("AI_MODEL_INVALID_RESPONSE", false, true, true);
        }
    }

    private int estimateInputBound(GenerationRequest request) {
        // Conservative UTF-8 byte bound for the gateway's byte-level tokenizer, plus
        // framing/schema.
        int systemBytes = request.systemPrompt().getBytes(StandardCharsets.UTF_8).length;
        int userBytes = request.userPrompt().getBytes(StandardCharsets.UTF_8).length;
        int schemaBytes = request.outputSchema().toString().getBytes(StandardCharsets.UTF_8).length;
        return Math.addExact(
                512, Math.addExact(systemBytes, Math.addExact(userBytes, schemaBytes)));
    }

    private synchronized CircuitPermit acquireCircuit() {
        if (circuitOpenUntil != null) {
            if (clock.instant().isBefore(circuitOpenUntil) || recoveryProbeRunning) {
                throw ModelProviderException.blocked("AI_MODEL_CIRCUIT_OPEN");
            }
            recoveryProbeRunning = true;
            return new CircuitPermit(circuitGeneration, true);
        }
        return new CircuitPermit(circuitGeneration, false);
    }

    private synchronized void recordFailure(CircuitPermit permit) {
        if (permit.generation() != circuitGeneration) {
            return;
        }
        consecutiveFailures++;
        if (permit.probe() || consecutiveFailures >= settings.getFailureThreshold()) {
            circuitOpenUntil = clock.instant().plus(settings.getCircuitOpenDuration());
            recoveryProbeRunning = false;
            circuitGeneration++;
            metrics.counter("ai.model.circuit.opened").increment();
        }
    }

    private synchronized void recordSuccess(CircuitPermit permit) {
        if (permit.generation() != circuitGeneration) {
            return;
        }
        consecutiveFailures = 0;
        if (permit.probe()) {
            circuitOpenUntil = null;
            recoveryProbeRunning = false;
            circuitGeneration++;
        }
    }

    private synchronized void releaseUnusedProbe(CircuitPermit permit) {
        if (permit.probe() && permit.generation() == circuitGeneration) {
            recoveryProbeRunning = false;
        }
    }

    private void pauseBeforeRetry(boolean providerCalled) {
        try {
            Thread.sleep(settings.getRetryDelay().toMillis());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new ModelProviderException(
                    "AI_MODEL_INTERRUPTED", false, providerCalled, providerCalled);
        }
    }

    private long elapsed(long started) {
        return Math.max(0, (System.nanoTime() - started) / 1000000);
    }

    private String incomingTraceparent() {
        if (RequestContextHolder.getRequestAttributes()
                instanceof ServletRequestAttributes attributes) {
            String traceparent = attributes.getRequest().getHeader("traceparent");
            if (traceparent != null
                    && traceparent.matches("[0-9a-f]{2}-[0-9a-f]{32}-[0-9a-f]{16}-[0-9a-f]{2}")) {
                return traceparent;
            }
        }
        return null;
    }

    public void recordJobUsage(AiJob job, int logicalCalls) {
        usage.recordJobTotals(job, logicalCalls);
    }

    @PreDestroy
    public void stop() {
        executor.shutdownNow();
    }

    private record CircuitPermit(long generation, boolean probe) {}
}
