package com.portfolio.ai.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.portfolio.ai.api.dto.CreateAiJobRequest;
import com.portfolio.ai.domain.AiJobException;
import com.portfolio.ai.domain.AiJobType;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class AiJobInputHasherTest {
    private static final UUID TENANT = UUID.randomUUID();
    private static final UUID TICKET = UUID.randomUUID();
    private static final UUID USER = UUID.randomUUID();
    private final ObjectMapper mapper =
            new ObjectMapper().enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
    private final AiJobInputHasher hasher = new AiJobInputHasher(mapper);

    @Test
    void objectFieldOrderWhitespaceAndEquivalentNumbersDoNotChangeHash() throws Exception {
        var first = request("{\"nested\":{\"b\":2,\"a\":1},\"amount\":10.0}");
        var reordered = request("{ \"amount\":1e1, \"nested\": {\"a\":1, \"b\":2} }");
        assertThat(hasher.hash(first)).hasSize(64).isEqualTo(hasher.hash(reordered));
    }

    @Test
    void arrayOrderAndStringWhitespaceAreMeaningful() throws Exception {
        assertThat(hasher.hash(request("{\"values\":[1,2]}")))
                .isNotEqualTo(hasher.hash(request("{\"values\":[2,1]}")));
        assertThat(hasher.hash(request("{\"subject\":\"hello\"}")))
                .isNotEqualTo(hasher.hash(request("{\"subject\":\" hello \"}")));
    }

    @Test
    void jobIdAndCorrelationIdDoNotChangeLogicalInput() throws Exception {
        var first = request("{\"subject\":\"hello\"}");
        var retry =
                new CreateAiJobRequest(
                        UUID.randomUUID(),
                        TENANT,
                        first.jobType(),
                        "TICKET",
                        TICKET,
                        first.input(),
                        USER,
                        "another-correlation");
        assertThat(hasher.hash(first)).isEqualTo(hasher.hash(retry));
    }

    @Test
    void differentOperationOrDelegatedUserChangesHash() throws Exception {
        var first = request("{\"subject\":\"hello\"}");
        var draft =
                new CreateAiJobRequest(
                        first.jobId(),
                        TENANT,
                        AiJobType.DRAFT_REPLY,
                        "TICKET",
                        TICKET,
                        first.input(),
                        USER,
                        first.correlationId());
        var otherUser =
                new CreateAiJobRequest(
                        first.jobId(),
                        TENANT,
                        first.jobType(),
                        "TICKET",
                        TICKET,
                        first.input(),
                        UUID.randomUUID(),
                        first.correlationId());
        assertThat(hasher.hash(first))
                .isNotEqualTo(hasher.hash(draft))
                .isNotEqualTo(hasher.hash(otherUser));
    }

    @Test
    void requestStringDoesNotExposeSensitiveInput() throws Exception {
        assertThat(request("{\"description\":\"private customer detail\"}").toString())
                .doesNotContain("private customer detail")
                .contains("REDACTED");
    }

    @Test
    void rejectsEmptyScalarAndOversizedInput() throws Exception {
        assertThatThrownBy(() -> hasher.hash(request("{}"))).isInstanceOf(AiJobException.class);
        assertThatThrownBy(() -> hasher.hash(request("[]"))).isInstanceOf(AiJobException.class);
        var oversized = "{\"text\":\"" + "a".repeat(65537) + "\"}";
        assertThatThrownBy(() -> hasher.hash(request(oversized)))
                .isInstanceOf(AiJobException.class);
    }

    private CreateAiJobRequest request(String json) throws Exception {
        return new CreateAiJobRequest(
                UUID.randomUUID(),
                TENANT,
                AiJobType.ANALYZE_TICKET,
                "TICKET",
                TICKET,
                mapper.readTree(json),
                USER,
                "test");
    }
}
