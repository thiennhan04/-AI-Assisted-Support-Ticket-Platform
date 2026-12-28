package com.portfolio.ai.application;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.portfolio.ai.domain.AiJob;
import com.portfolio.ai.domain.AiJobException;
import com.portfolio.ai.domain.AiJobStatus;
import com.portfolio.ai.domain.AiJobType;
import com.portfolio.ai.infrastructure.persistence.AiJobSpringDataRepository;
import com.portfolio.ai.infrastructure.persistence.AiResultEvent;
import com.portfolio.ai.infrastructure.persistence.AiResultEventRepository;
import com.portfolio.ai.infrastructure.persistence.AnalysisPromptRepository;
import com.portfolio.ai.util.JsonUtil;
import com.portfolio.contracts.AiDraftCompletedV1;
import com.portfolio.contracts.AiDraftCompletedV1.Citation;
import com.portfolio.contracts.AiJobFailedV1;
import com.portfolio.contracts.EventEnvelope;
import io.micrometer.core.instrument.MeterRegistry;
import java.text.Normalizer;
import java.time.Clock;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/** Read top to bottom: claim, retrieve, generate/validate, then commit result and outbox. */
@Service
public class DraftReplyService {
    private static final double MIN_SOURCE_SCORE = 0.2;
    private static final int MAX_SOURCES = 8;
    private static final Set<String> OUTPUT_FIELDS =
            Set.of("reply", "citations", "needsHumanReview", "riskFlags");
    private static final Set<String> RISK_FLAGS =
            Set.of("NO_KNOWLEDGE", "SENSITIVE_DATA", "UNCERTAIN");
    private final AiJobSpringDataRepository jobs;
    private final AnalysisPromptRepository prompts;
    private final AiResultEventRepository events;
    private final KnowledgeSearchPort knowledge;
    private final LanguageModelPort model;
    private final ModelCallService modelCalls;
    private final ObjectMapper mapper;
    private final Clock clock;
    private final MeterRegistry metrics;
    private final TransactionTemplate transaction;

    public DraftReplyService(
            AiJobSpringDataRepository jobs,
            AnalysisPromptRepository prompts,
            AiResultEventRepository events,
            KnowledgeSearchPort knowledge,
            LanguageModelPort model,
            ModelCallService modelCalls,
            ObjectMapper mapper,
            Clock clock,
            MeterRegistry metrics,
            PlatformTransactionManager transactions) {
        this.jobs = jobs;
        this.prompts = prompts;
        this.events = events;
        this.knowledge = knowledge;
        this.model = model;
        this.modelCalls = modelCalls;
        this.mapper = mapper;
        this.clock = clock;
        this.metrics = metrics;
        transaction = new TransactionTemplate(transactions);
    }

    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public AiJob execute(ServicePrincipal caller, UUID jobId) {
        if (!caller.canRequestDraft()) {
            throw new AiJobException(
                    "AI_DRAFT_FORBIDDEN", 403, "Only support staff can request a draft");
        }
        var claimed = transaction.execute(status -> claim(caller, jobId));
        if (!claimed.started()) {
            return claimed.job();
        }
        var job = claimed.job();
        // Network calls happen without a database transaction or row lock.
        var outcome = generateDraft(job, caller);
        var completed = transaction.execute(status -> finish(job, outcome));
        metrics.timer("ai.draft.duration").record(outcome.latencyMs(), TimeUnit.MILLISECONDS);
        metrics.counter("ai.draft.finished", "status", completed.getStatus().name()).increment();
        return completed;
    }

    private Claim claim(ServicePrincipal caller, UUID jobId) {
        var job = jobs.findForUpdate(caller.tenantId(), jobId).orElseThrow(this::notFound);
        if (!job.getRequestedBy().equals(caller.requestedBy())) {
            throw notFound();
        }
        if (job.getJobType() != AiJobType.DRAFT_REPLY) {
            throw new AiJobException(
                    "AI_JOB_TYPE_UNSUPPORTED", 409, "Only draft jobs can run here");
        }
        if (job.getStatus() != AiJobStatus.QUEUED) {
            return new Claim(job, false);
        }
        var activePrompt =
                prompts.findByTenantIdAndJobTypeAndStatus(
                        caller.tenantId(), "DRAFT_REPLY", "ACTIVE");
        if (activePrompt.isEmpty()) {
            activePrompt = prompts.findByTenantIdAndJobTypeAndStatus(null, "DRAFT_REPLY", "ACTIVE");
        }
        if (activePrompt.isEmpty()) {
            throw new AiJobException("AI_PROMPT_UNAVAILABLE", 503, "No active draft prompt");
        }
        var prompt = activePrompt.get();
        String modelId = model.modelId();
        var startedAt = clock.instant();
        job.startWithPrompt(prompt, modelId, startedAt);
        jobs.saveAndFlush(job);
        return new Claim(job, true);
    }

    private Outcome generateDraft(AiJob job, ServicePrincipal caller) {
        long started = System.nanoTime();
        ObjectNode input;
        try {
            input = draftInput(job.getInputPayload());
        } catch (IllegalArgumentException invalidInput) {
            return outcome(null, null, "AI_INPUT_INVALID", 0, started);
        }
        long version = input.path("contentVersion").longValue();
        List<KnowledgeSearchPort.Source> sources;
        try {
            String query = retrievalQuery(input);
            var matches = knowledge.search(caller, query, job.getCorrelationId());
            sources = new ArrayList<>();
            for (var match : matches) {
                if (match.score() >= MIN_SOURCE_SCORE && sources.size() < MAX_SOURCES) {
                    sources.add(match);
                }
            }
        } catch (Exception unavailable) {
            return outcome(null, version, "AI_KNOWLEDGE_UNAVAILABLE", 0, started);
        }
        if (sources.isEmpty()) {
            String reply =
                    "I do not have enough verified information to suggest a solution. A support agent needs to review your request.";
            if ("vi".equals(input.path("locale").asText())) {
                reply =
                        "Chưa có đủ tài liệu xác thực để đề xuất cách giải quyết. Nhân viên hỗ trợ cần xem xét yêu cầu của bạn.";
            }
            var draft = new Draft(reply, List.of(), true, List.of("NO_KNOWLEDGE"));
            return outcome(draft, version, null, 0, started);
        }
        // The context is generated here, not copied from caller-provided job fields.
        var modelInput = input.deepCopy();
        var context = mapper.createArrayNode();
        for (var source : sources) {
            var item = context.addObject();
            item.put("chunkId", source.chunkId().toString());
            item.put("documentId", source.documentId().toString());
            item.put("label", source.title());
            String excerpt = source.excerpt();
            item.put("excerpt", excerpt.substring(0, Math.min(excerpt.length(), 1500)));
        }
        modelInput.set("knowledge", context);
        for (int call = 1; call <= 2; call++) {
            boolean repair = call == 2;
            String userPrompt =
                    job.getUserPromptTemplate().replace("{{input}}", modelInput.toString());
            if (repair) {
                userPrompt +=
                        "\nInvalid schema or citation. Return only the required JSON and cite only supplied chunk/document pairs.";
            }
            var request =
                    new LanguageModelPort.GenerationRequest(
                            job.getSystemPrompt(),
                            userPrompt,
                            job.getOutputSchema(),
                            modelInput,
                            repair);
            String output;
            try {
                output = modelCalls.generate(job, request);
            } catch (ModelProviderException failure) {
                int completedCalls = call;
                if (!failure.providerCalled()) {
                    completedCalls = call - 1;
                }
                return outcome(null, version, failure.code(), completedCalls, started);
            } catch (Exception unavailable) {
                return outcome(null, version, "AI_MODEL_UNAVAILABLE", call, started);
            }
            try {
                var draft = validateOutput(output, sources);
                return outcome(draft, version, null, call, started);
            } catch (IllegalArgumentException invalid) {
                metrics.counter("ai.draft.validation.failures").increment();
                if (repair) {
                    return outcome(null, version, "AI_OUTPUT_INVALID", call, started);
                }
                metrics.counter("ai.draft.repairs").increment();
            }
        }
        throw new IllegalStateException("Draft call limit was not enforced");
    }

    private ObjectNode draftInput(JsonNode input) {
        var sanitized = mapper.createObjectNode();
        sanitized.put("subject", JsonUtil.requiredText(input, "subject", 300));
        sanitized.put("description", JsonUtil.requiredText(input, "description", 20000));
        var version = input.path("contentVersion");
        if (!version.isIntegralNumber() || !version.canConvertToLong() || version.longValue() < 0) {
            throw new IllegalArgumentException("Invalid content version");
        }
        sanitized.put("contentVersion", version.longValue());
        String tone = input.has("tone") ? JsonUtil.requiredText(input, "tone", 30) : "PROFESSIONAL";
        String locale = input.has("locale") ? JsonUtil.requiredText(input, "locale", 10) : "en";
        if (!Set.of("PROFESSIONAL", "FRIENDLY").contains(tone)
                || !Set.of("en", "vi").contains(locale)) {
            throw new IllegalArgumentException("Invalid tone or locale");
        }
        sanitized.put("tone", tone);
        sanitized.put("locale", locale);
        var comments = sanitized.putArray("latestComments");
        if (input.has("latestComments")) {
            var supplied = input.get("latestComments");
            if (!supplied.isArray() || supplied.size() > 10) {
                throw new IllegalArgumentException("Invalid comments");
            }
            for (var comment : supplied) {
                String authorType = JsonUtil.requiredText(comment, "authorType", 20);
                if (!Set.of("CUSTOMER", "AGENT", "ADMIN").contains(authorType)) {
                    throw new IllegalArgumentException("Invalid comment author");
                }
                var item = comments.addObject();
                item.put("authorType", authorType);
                item.put("body", JsonUtil.requiredText(comment, "body", 2000));
            }
        }
        return sanitized;
    }

    private String retrievalQuery(JsonNode input) {
        String latestCustomerComment = "";
        for (var comment : input.path("latestComments")) {
            if ("CUSTOMER".equals(comment.path("authorType").asText())) {
                latestCustomerComment = comment.path("body").asText();
            }
        }
        // Reserve room for the latest customer comment as well as the subject and description.
        String description = input.path("description").asText();
        description = description.substring(0, Math.min(description.length(), 1000));
        latestCustomerComment =
                latestCustomerComment.substring(0, Math.min(latestCustomerComment.length(), 600));
        String query =
                input.path("subject").asText() + " " + description + " " + latestCustomerComment;
        return Normalizer.normalize(query, Normalizer.Form.NFC).replaceAll("\\s+", " ").strip();
    }

    Draft validateOutput(String output, List<KnowledgeSearchPort.Source> sources) {
        try {
            if (output == null || output.length() > 24000) {
                throw new IllegalArgumentException("Invalid draft output");
            }
            var reader =
                    mapper.reader()
                            .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                            .with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);
            JsonNode json = reader.readTree(output);
            if (json == null || !json.isObject() || json.size() != OUTPUT_FIELDS.size()) {
                throw new IllegalArgumentException("Invalid draft output");
            }
            for (String field : OUTPUT_FIELDS) {
                if (!json.has(field)) {
                    throw new IllegalArgumentException("Invalid draft output");
                }
            }
            String reply = JsonUtil.requiredText(json, "reply", 10000);
            if (!json.path("needsHumanReview").isBoolean()) {
                throw new IllegalArgumentException("Invalid review flag");
            }
            var flags = json.path("riskFlags");
            if (!flags.isArray() || flags.size() > 3) {
                throw new IllegalArgumentException("Invalid risk flags");
            }
            var riskFlags = new HashSet<String>();
            for (var flag : flags) {
                if (!flag.isTextual()
                        || !RISK_FLAGS.contains(flag.textValue())
                        || !riskFlags.add(flag.textValue())) {
                    throw new IllegalArgumentException("Invalid risk flags");
                }
            }
            var citations = json.path("citations");
            if (!citations.isArray() || citations.isEmpty() || citations.size() > sources.size()) {
                throw new IllegalArgumentException("A grounded draft requires citations");
            }
            var verified = new ArrayList<Citation>();
            var seen = new HashSet<UUID>();
            for (var citation : citations) {
                if (!citation.isObject() || citation.size() != 3) {
                    throw new IllegalArgumentException("Invalid citation");
                }
                UUID chunkId = UUID.fromString(JsonUtil.requiredText(citation, "chunkId", 36));
                UUID documentId =
                        UUID.fromString(JsonUtil.requiredText(citation, "documentId", 36));
                JsonUtil.requiredText(citation, "label", 300);
                KnowledgeSearchPort.Source matched = null;
                for (var source : sources) {
                    if (source.chunkId().equals(chunkId)
                            && source.documentId().equals(documentId)) {
                        matched = source;
                        break;
                    }
                }
                if (matched == null || !seen.add(chunkId)) {
                    throw new IllegalArgumentException("Unknown citation");
                }
                // Never trust model-generated titles/excerpts: derive them from retrieved metadata.
                String label = matched.title();
                if (matched.pageNumber() != null) {
                    label += ", page " + matched.pageNumber();
                }
                String excerpt = matched.excerpt();
                excerpt = excerpt.substring(0, Math.min(excerpt.length(), 300));
                verified.add(new Citation(chunkId, documentId, label, excerpt));
            }
            return new Draft(
                    reply, List.copyOf(verified), true, riskFlags.stream().sorted().toList());
        } catch (Exception invalid) {
            throw new IllegalArgumentException(
                    "Draft output does not match schema or retrieved sources");
        }
    }

    private AiJob finish(AiJob claimed, Outcome outcome) {
        var job =
                jobs.findForUpdate(claimed.getTenantId(), claimed.getId())
                        .orElseThrow(this::notFound);
        modelCalls.recordJobUsage(job, outcome.calls());
        var now = clock.instant();
        String type;
        Object data;
        if (outcome.draft() != null) {
            var draft = outcome.draft();
            job.succeed(mapper.valueToTree(draft), now);
            type = AiDraftCompletedV1.EVENT_TYPE;
            data =
                    new AiDraftCompletedV1(
                            job.getId(),
                            job.getSubjectId(),
                            outcome.version(),
                            draft.reply(),
                            draft.citations(),
                            true,
                            draft.riskFlags(),
                            job.getPromptVersion(),
                            job.getModel(),
                            now);
        } else {
            job.fail(outcome.error(), now);
            type = AiJobFailedV1.DRAFT_EVENT_TYPE;
            boolean retryable =
                    "AI_KNOWLEDGE_UNAVAILABLE".equals(outcome.error())
                            || ModelProviderException.isRetryableCode(outcome.error());
            data =
                    new AiJobFailedV1(
                            job.getId(),
                            job.getSubjectId(),
                            outcome.version(),
                            outcome.error(),
                            retryable,
                            job.getAttemptCount(),
                            now);
        }
        UUID eventId = UUID.randomUUID();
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
        return jobs.saveAndFlush(job);
    }

    private Outcome outcome(Draft draft, Long version, String error, int calls, long started) {
        long latency = Math.max(0, (System.nanoTime() - started) / 1_000_000);
        return new Outcome(draft, version, error, calls, latency);
    }

    private AiJobException notFound() {
        return new AiJobException("AI_JOB_NOT_FOUND", 404, "AI job was not found");
    }

    record Draft(
            String reply,
            List<Citation> citations,
            boolean needsHumanReview,
            List<String> riskFlags) {}

    private record Claim(AiJob job, boolean started) {}

    private record Outcome(Draft draft, Long version, String error, int calls, long latencyMs) {}
}
