package com.portfolio.ai.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.portfolio.ai.api.dto.CreateAiJobRequest;
import com.portfolio.ai.domain.AiJob;
import com.portfolio.ai.domain.AiJobException;
import com.portfolio.ai.domain.AiJobStatus;
import com.portfolio.ai.domain.AiJobType;
import com.portfolio.ai.infrastructure.persistence.AiJobSpringDataRepository;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;

class AiJobServiceTest {
    private final AiJobSpringDataRepository jobs = mock(AiJobSpringDataRepository.class);
    private final PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
    private final ObjectMapper mapper = new ObjectMapper();
    private final Instant now = Instant.parse("2026-12-01T03:00:00Z");
    private final AiJobService service =
            new AiJobService(
                    jobs,
                    new AiJobInputHasher(mapper),
                    Clock.fixed(now, ZoneOffset.UTC),
                    transactions);
    private final ServicePrincipal caller =
            new ServicePrincipal(UUID.randomUUID(), UUID.randomUUID());

    @Test
    void newJobStartsQueuedWithImmutableInputAndServerTimestamp() {
        when(jobs.saveAndFlush(any())).thenAnswer(invocation -> invocation.getArgument(0));
        var job = service.create(caller, request(caller));
        assertThat(job.getStatus()).isEqualTo(AiJobStatus.QUEUED);
        assertThat(job.getCreatedAt()).isEqualTo(now);
        assertThat(job.getAttemptCount()).isZero();
    }

    @Test
    void cannotChooseAnotherTenantOrUserInBody() {
        var wrongTenant = new ServicePrincipal(UUID.randomUUID(), caller.requestedBy());
        var wrongUser = new ServicePrincipal(caller.tenantId(), UUID.randomUUID());
        assertThatThrownBy(() -> service.create(caller, request(wrongTenant)))
                .isInstanceOf(AiJobException.class);
        assertThatThrownBy(() -> service.create(caller, request(wrongUser)))
                .isInstanceOf(AiJobException.class);
        verifyNoInteractions(jobs);
    }

    @Test
    void jobLookupRequiresBothTenantAndDelegatedUser() {
        var request = request(caller);
        var anotherUserJob =
                AiJob.create(
                        request.jobId(),
                        caller.tenantId(),
                        request.jobType(),
                        request.subjectId(),
                        "a".repeat(64),
                        request.input(),
                        UUID.randomUUID(),
                        "test",
                        now);
        when(jobs.findByTenantIdAndId(caller.tenantId(), request.jobId()))
                .thenReturn(Optional.of(anotherUserJob));
        assertThatThrownBy(() -> service.get(caller, request.jobId()))
                .isInstanceOf(AiJobException.class);
    }

    private CreateAiJobRequest request(ServicePrincipal principal) {
        return new CreateAiJobRequest(
                UUID.randomUUID(),
                principal.tenantId(),
                AiJobType.ANALYZE_TICKET,
                "TICKET",
                UUID.randomUUID(),
                mapper.createObjectNode().put("subject", "Cannot sign in"),
                principal.requestedBy(),
                "test");
    }
}
