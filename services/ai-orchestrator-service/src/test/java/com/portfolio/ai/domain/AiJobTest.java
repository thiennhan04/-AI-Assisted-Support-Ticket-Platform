package com.portfolio.ai.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class AiJobTest {
    private static final Instant NOW = Instant.parse("2026-12-01T03:00:00Z");
    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void runsQueuedJobAndStoresSuccessfulOutput() {
        var job = queued();
        job.start(NOW);
        assertThat(job.getStatus()).isEqualTo(AiJobStatus.RUNNING);
        assertThat(job.getAttemptCount()).isEqualTo(1);
        var result = mapper.createObjectNode().put("summary", "Cannot sign in");
        job.succeed(result, NOW.plusSeconds(2));
        assertThat(job.getStatus()).isEqualTo(AiJobStatus.SUCCEEDED);
        assertThat(job.getOutputPayload()).isEqualTo(result);
        assertThat(job.getCompletedAt()).isEqualTo(NOW.plusSeconds(2));
    }

    @Test
    void repeatedSuccessfulCompletionIsIdempotentButCannotOverwriteOutput() {
        var result = mapper.createObjectNode().put("summary", "Original");
        var completed = queued();
        completed.start(NOW);
        completed.succeed(result, NOW.plusSeconds(2));
        completed.succeed(result, NOW.plusSeconds(5));
        assertThat(completed.getCompletedAt()).isEqualTo(NOW.plusSeconds(2));
        var changed = mapper.createObjectNode().put("summary", "Changed");
        assertThatThrownBy(() -> completed.succeed(changed, NOW))
                .isInstanceOf(AiJobException.class);
        assertThatThrownBy(() -> completed.fail("TIMEOUT", NOW)).isInstanceOf(AiJobException.class);
    }

    @Test
    void failureIsTerminalAndStoresOnlySafeErrorCode() {
        var failed = queued();
        failed.start(NOW);
        failed.fail("PROVIDER_TIMEOUT", NOW.plusSeconds(3));
        assertThat(failed.getStatus()).isEqualTo(AiJobStatus.FAILED);
        assertThat(failed.getOutputPayload()).isNull();
        failed.fail("PROVIDER_TIMEOUT", NOW.plusSeconds(10));
        assertThat(failed.getCompletedAt()).isEqualTo(NOW.plusSeconds(3));
        assertThatThrownBy(() -> failed.start(NOW)).isInstanceOf(AiJobException.class);
        assertThatThrownBy(() -> failed.fail("OTHER_ERROR", NOW))
                .isInstanceOf(AiJobException.class);
    }

    @Test
    void cannotCompleteQueuedJobOrStartRunningJobAgain() {
        var queued = queued();
        var result = mapper.createObjectNode().put("summary", "Result");
        assertThatThrownBy(() -> queued.succeed(result, NOW)).isInstanceOf(AiJobException.class);
        assertThatThrownBy(() -> queued.fail("TIMEOUT", NOW)).isInstanceOf(AiJobException.class);
        queued.start(NOW);
        assertThatThrownBy(() -> queued.start(NOW)).isInstanceOf(AiJobException.class);
    }

    @Test
    void rejectsEmptyOutputAndUnsafeErrorMessages() {
        var running = queued();
        running.start(NOW);
        assertThatThrownBy(() -> running.succeed(mapper.createObjectNode(), NOW))
                .isInstanceOf(AiJobException.class);
        assertThatThrownBy(() -> running.succeed(null, NOW)).isInstanceOf(AiJobException.class);
        assertThatThrownBy(() -> running.fail("secret provider response", NOW))
                .isInstanceOf(AiJobException.class);
    }

    @Test
    void inputAndOutputCannotBeChangedThroughReturnedJsonObjects() {
        var original = queued();
        var input = (com.fasterxml.jackson.databind.node.ObjectNode) original.getInputPayload();
        input.put("subject", "Changed");
        assertThat(original.getInputPayload().get("subject").asText()).isEqualTo("Cannot sign in");
        var output = mapper.createObjectNode().put("summary", "Original");
        original.start(NOW);
        original.succeed(output, NOW);
        output.put("summary", "Changed");
        assertThat(original.getOutputPayload().get("summary").asText()).isEqualTo("Original");
    }

    private AiJob queued() {
        var input = mapper.createObjectNode().put("subject", "Cannot sign in");
        return AiJob.create(
                UUID.randomUUID(),
                UUID.randomUUID(),
                AiJobType.ANALYZE_TICKET,
                UUID.randomUUID(),
                "a".repeat(64),
                input,
                UUID.randomUUID(),
                "test-correlation",
                NOW);
    }
}
