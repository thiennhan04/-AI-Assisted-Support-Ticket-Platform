package com.portfolio.ai.application;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.portfolio.ai.domain.AiJob;
import com.portfolio.ai.domain.AiJobException;
import com.portfolio.ai.domain.AiJobStatus;
import com.portfolio.ai.domain.AiJobType;
import com.portfolio.ai.infrastructure.persistence.AiJobSpringDataRepository;
import com.portfolio.ai.infrastructure.persistence.AiResultEvent;
import com.portfolio.ai.infrastructure.persistence.AiResultEventRepository;
import com.portfolio.ai.infrastructure.persistence.AnalysisPromptRepository;
import com.portfolio.ai.util.JsonUtil;
import com.portfolio.contracts.AiAnalysisCompletedV1;
import com.portfolio.contracts.AiJobFailedV1;
import com.portfolio.contracts.EventEnvelope;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class AnalysisService {
    private final AiJobSpringDataRepository jobs;
    private final AnalysisPromptRepository prompts;
    private final AiResultEventRepository events;
    private final LanguageModelPort model;
    private final ModelCallService modelCalls;
    private final ObjectMapper mapper;
    private final Clock clock;
    private final MeterRegistry metrics;
    private final TransactionTemplate transaction;

    public AnalysisService(
            AiJobSpringDataRepository jobs,
            AnalysisPromptRepository prompts,
            AiResultEventRepository events,
            LanguageModelPort model,
            ModelCallService modelCalls,
            ObjectMapper mapper,
            Clock clock,
            MeterRegistry metrics,
            PlatformTransactionManager transactions) {
        this.jobs = jobs;
        this.prompts = prompts;
        this.events = events;
        this.model = model;
        this.modelCalls = modelCalls;
        this.mapper = mapper;
        this.clock = clock;
        this.metrics = metrics;
        this.transaction = new TransactionTemplate(transactions);
    }

    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public AiJob execute(ServicePrincipal caller, UUID jobId) {
        var claimed = transaction.execute(status -> claim(caller, jobId));
        if (!claimed.started()) {
            return claimed.job();
        }
        var job = claimed.job();
        var outcome = generateAnalysis(job);
        metrics.timer("ai.analysis.duration")
                .record(outcome.latencyMs(), java.util.concurrent.TimeUnit.MILLISECONDS);
        // Model I/O has finished. Job state and delivery intent now commit together.
        var completed = transaction.execute(status -> finish(job, outcome));
        metrics.counter("ai.analysis.finished", "status", completed.getStatus().name()).increment();
        return completed;
    }

    private AnalysisOutcome generateAnalysis(AiJob job) {
        long started = System.nanoTime();
        JsonNode input;
        try {
            input = analysisInput(job.getInputPayload());
        } catch (IllegalArgumentException invalidInput) {
            return outcome(null, null, "AI_INPUT_INVALID", 0, started);
        }
        long contentVersion = input.get("contentVersion").longValue();
        for (int callNumber = 1; callNumber <= 2; callNumber++) {
            boolean repair = callNumber == 2;
            var request = modelRequest(job, input, repair);
            String output;
            try {
                output = modelCalls.generate(job, request);
            } catch (ModelProviderException failure) {
                int completedCalls = callNumber;
                if (!failure.providerCalled()) {
                    completedCalls = callNumber - 1;
                }
                return outcome(null, contentVersion, failure.code(), completedCalls, started);
            } catch (Exception providerFailure) {
                // Provider messages may contain ticket content or secrets; never persist them.
                return outcome(null, contentVersion, "AI_MODEL_UNAVAILABLE", callNumber, started);
            }
            try {
                var result = TicketAnalysisResult.parse(output, mapper);
                return outcome(result, contentVersion, null, callNumber, started);
            } catch (IllegalArgumentException invalidOutput) {
                metrics.counter("ai.analysis.validation.failures").increment();
                if (repair) {
                    return outcome(null, contentVersion, "AI_OUTPUT_INVALID", callNumber, started);
                }
                metrics.counter("ai.analysis.repairs").increment();
            }
        }
        throw new IllegalStateException("Analysis call limit was not enforced");
    }

    private LanguageModelPort.GenerationRequest modelRequest(
            AiJob job, JsonNode input, boolean repair) {
        var userPrompt = job.getUserPromptTemplate().replace("{{input}}", input.toString());
        if (repair) {
            userPrompt +=
                    "\nPrevious output was invalid. Return only the exact required JSON schema.";
        }
        return new LanguageModelPort.GenerationRequest(
                job.getSystemPrompt(), userPrompt, job.getOutputSchema(), input, repair);
    }

    private AnalysisOutcome outcome(
            TicketAnalysisResult result, Long version, String errorCode, int calls, long started) {
        long latencyMs = Math.max(0, (System.nanoTime() - started) / 1_000_000);
        return new AnalysisOutcome(result, version, errorCode, calls, latencyMs);
    }

    private Claim claim(ServicePrincipal caller, UUID jobId) {
        var job =
                jobs.findForUpdate(caller.tenantId(), jobId)
                        .orElseThrow(
                                () ->
                                        new AiJobException(
                                                "AI_JOB_NOT_FOUND", 404, "AI job was not found"));
        if (!job.getRequestedBy().equals(caller.requestedBy())) {
            throw new AiJobException("AI_JOB_NOT_FOUND", 404, "AI job was not found");
        }
        if (job.getJobType() != AiJobType.ANALYZE_TICKET) {
            throw new AiJobException(
                    "AI_JOB_TYPE_UNSUPPORTED", 409, "Only ticket analysis can run here");
        }
        if (job.getStatus() != AiJobStatus.QUEUED) {
            return new Claim(job, false);
        }
        var activePrompt =
                prompts.findByTenantIdAndJobTypeAndStatus(
                        caller.tenantId(), AiJobType.ANALYZE_TICKET.name(), "ACTIVE");
        if (activePrompt.isEmpty()) {
            activePrompt =
                    prompts.findByTenantIdAndJobTypeAndStatus(
                            null, AiJobType.ANALYZE_TICKET.name(), "ACTIVE");
        }
        if (activePrompt.isEmpty()) {
            throw new AiJobException("AI_PROMPT_UNAVAILABLE", 503, "No active analysis prompt");
        }
        var prompt = activePrompt.get();
        job.startWithPrompt(prompt, model.modelId(), clock.instant());
        jobs.saveAndFlush(job);
        return new Claim(job, true);
    }

    private JsonNode analysisInput(JsonNode input) {
        var subject = JsonUtil.requiredText(input, "subject", 300);
        var description = JsonUtil.requiredText(input, "description", 20000);
        var version = input.get("contentVersion");
        if (version == null
                || !version.isIntegralNumber()
                || !version.canConvertToLong()
                || version.longValue() < 0) {
            throw new IllegalArgumentException("Invalid content version");
        }
        var sanitized = mapper.createObjectNode();
        sanitized.put("subject", subject);
        sanitized.put("description", description);
        sanitized.put("contentVersion", version.longValue());
        return sanitized;
    }

    private AiJob finish(AiJob claimed, AnalysisOutcome outcome) {
        var result = outcome.result();
        var version = outcome.contentVersion();
        var errorCode = outcome.errorCode();
        var job = jobs.findForUpdate(claimed.getTenantId(), claimed.getId()).orElseThrow();
        modelCalls.recordJobUsage(job, outcome.calls());
        var now = clock.instant();
        Object data;
        String type;
        if (result != null) {
            job.succeed(mapper.valueToTree(result), now);
            type = AiAnalysisCompletedV1.EVENT_TYPE;
            data =
                    new AiAnalysisCompletedV1(
                            job.getId(),
                            job.getSubjectId(),
                            version,
                            result.summary(),
                            result.category(),
                            result.priority(),
                            result.rationale(),
                            job.getPromptVersion(),
                            job.getModel(),
                            now);
        } else {
            job.fail(errorCode, now);
            type = AiJobFailedV1.ANALYSIS_EVENT_TYPE;
            data =
                    new AiJobFailedV1(
                            job.getId(),
                            job.getSubjectId(),
                            version,
                            errorCode,
                            ModelProviderException.isRetryableCode(errorCode),
                            job.getAttemptCount(),
                            now);
        }
        var eventId = UUID.randomUUID();
        var envelope =
                new EventEnvelope<>(
                        eventId,
                        type,
                        now,
                        "ai-processing-service",
                        job.getCorrelationId(),
                        null,
                        job.getTenantId(),
                        job.getSubjectId(),
                        1,
                        data);
        var payload = mapper.valueToTree(envelope);
        var event =
                AiResultEvent.pending(eventId, job.getId(), job.getTenantId(), type, payload, now);
        events.save(event);
        jobs.saveAndFlush(job);
        return job;
    }

    private record AnalysisOutcome(
            TicketAnalysisResult result,
            Long contentVersion,
            String errorCode,
            int calls,
            long latencyMs) {}

    private record Claim(AiJob job, boolean started) {}
}
