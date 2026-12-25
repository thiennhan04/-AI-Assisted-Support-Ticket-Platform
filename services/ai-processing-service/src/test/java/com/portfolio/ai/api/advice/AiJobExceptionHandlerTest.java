package com.portfolio.ai.api.advice;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.transaction.CannotCreateTransactionException;

class AiJobExceptionHandlerTest {
    @Test
    void transactionConnectionFailureReturnsRetryableProblemWithoutInternalDetails() {
        var failure = new CannotCreateTransactionException("internal connection secret");
        var request = new MockHttpServletRequest("POST", "/internal/v1/ai-jobs");
        var problem = new AiJobExceptionHandler().persistenceError(failure, request);
        assertThat(problem.getStatus()).isEqualTo(503);
        assertThat(problem.getProperties()).containsEntry("code", "AI_JOB_PERSISTENCE_UNAVAILABLE");
        assertThat(problem.getDetail()).doesNotContain("secret", "connection");
    }
}
