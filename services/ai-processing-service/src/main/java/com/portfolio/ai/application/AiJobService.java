package com.portfolio.ai.application;

import com.fasterxml.jackson.databind.JsonNode;
import com.portfolio.ai.api.dto.CreateAiJobRequest;
import com.portfolio.ai.domain.AiJob;
import com.portfolio.ai.domain.AiJobException;
import com.portfolio.ai.domain.AiJobStatus;
import com.portfolio.ai.domain.AiJobType;
import com.portfolio.ai.infrastructure.persistence.AiJobSpringDataRepository;
import java.sql.SQLException;
import java.time.Clock;
import java.util.Optional;
import java.util.UUID;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class AiJobService {
    private final AiJobSpringDataRepository jobs;
    private final AiJobInputHasher hasher;
    private final Clock clock;
    private final TransactionTemplate creation;

    public AiJobService(
            AiJobSpringDataRepository jobs,
            AiJobInputHasher hasher,
            Clock clock,
            PlatformTransactionManager transactions) {
        this.jobs = jobs;
        this.hasher = hasher;
        this.clock = clock;
        this.creation = new TransactionTemplate(transactions);
        this.creation.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public AiJob create(ServicePrincipal caller, CreateAiJobRequest request) {
        if (!caller.tenantId().equals(request.tenantId())
                || !caller.requestedBy().equals(request.requestedBy())) {
            throw new AiJobException(
                    "AI_JOB_FORBIDDEN", 403, "Request does not match signed delegation");
        }
        requireDraftPermission(caller, request.jobType());
        var hash = hasher.hash(request);
        var candidate =
                AiJob.create(
                        request.jobId(),
                        caller.tenantId(),
                        request.jobType(),
                        request.subjectId(),
                        hash,
                        request.input(),
                        caller.requestedBy(),
                        request.correlationId(),
                        clock.instant());
        try {
            return creation.execute(transaction -> createOrReplay(candidate));
        } catch (DataIntegrityViolationException exception) {
            if (!isUniqueViolation(exception)) {
                throw exception;
            }
            // A failed insert aborts its transaction. Read the winner in a fresh transaction.
            return creation.execute(
                    transaction ->
                            findExisting(candidate)
                                    .orElseThrow(
                                            () ->
                                                    new AiJobException(
                                                            "AI_JOB_ID_CONFLICT",
                                                            409,
                                                            "Job ID cannot be used")));
        }
    }

    @Transactional(readOnly = true)
    public AiJob get(ServicePrincipal caller, UUID jobId) {
        var job = jobs.findByTenantIdAndId(caller.tenantId(), jobId).orElseThrow(this::notFound);
        if (!job.getRequestedBy().equals(caller.requestedBy())) {
            throw notFound();
        }
        requireDraftPermission(caller, job.getJobType());
        return job;
    }

    private void requireDraftPermission(ServicePrincipal caller, AiJobType type) {
        if (type == AiJobType.DRAFT_REPLY && !caller.canRequestDraft()) {
            throw new AiJobException(
                    "AI_DRAFT_FORBIDDEN", 403, "Only support staff can request a draft");
        }
    }

    // Low-level lifecycle for other pipelines. Ticket analysis must use AnalysisService.execute
    // so prompt snapshots and result outbox are included. Public clients cannot set job state.
    @Transactional
    public Optional<AiJob> tryStart(UUID tenantId, UUID jobId) {
        var job = lockedJob(tenantId, jobId);
        if (job.getStatus() != AiJobStatus.QUEUED) {
            return Optional.empty();
        }
        job.start(clock.instant());
        jobs.saveAndFlush(job);
        return Optional.of(job);
    }

    @Transactional
    public AiJob succeed(UUID tenantId, UUID jobId, JsonNode output) {
        var job = lockedJob(tenantId, jobId);
        job.succeed(output, clock.instant());
        return jobs.saveAndFlush(job);
    }

    @Transactional
    public AiJob fail(UUID tenantId, UUID jobId, String errorCode) {
        var job = lockedJob(tenantId, jobId);
        job.fail(errorCode, clock.instant());
        return jobs.saveAndFlush(job);
    }

    private AiJob createOrReplay(AiJob candidate) {
        var existing = findExisting(candidate);
        if (existing.isPresent()) {
            return existing.get();
        }
        return jobs.saveAndFlush(candidate);
    }

    private Optional<AiJob> findExisting(AiJob candidate) {
        var sameId = jobs.findByTenantIdAndId(candidate.getTenantId(), candidate.getId());
        if (sameId.isPresent()) {
            var existing = sameId.get();
            if (!existing.getInputHash().equals(candidate.getInputHash())) {
                throw new AiJobException(
                        "AI_JOB_INPUT_CONFLICT",
                        409,
                        "Job ID already belongs to a different request");
            }
            return sameId;
        }
        return jobs.findByTenantIdAndJobTypeAndSubjectIdAndInputHash(
                candidate.getTenantId(),
                candidate.getJobType(),
                candidate.getSubjectId(),
                candidate.getInputHash());
    }

    private AiJob lockedJob(UUID tenantId, UUID jobId) {
        return jobs.findForUpdate(tenantId, jobId).orElseThrow(this::notFound);
    }

    private boolean isUniqueViolation(Throwable failure) {
        for (var cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof SQLException sql && "23505".equals(sql.getSQLState())) {
                return true;
            }
        }
        return false;
    }

    private AiJobException notFound() {
        return new AiJobException("AI_JOB_NOT_FOUND", 404, "AI job was not found");
    }
}
