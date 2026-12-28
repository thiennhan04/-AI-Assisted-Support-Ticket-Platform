package com.portfolio.ai.application;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.portfolio.ai.infrastructure.persistence.*;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.PlatformTransactionManager;

@ExtendWith(MockitoExtension.class)
class DraftOutputValidationTest {
    @Mock AiJobSpringDataRepository jobs;
    @Mock AnalysisPromptRepository prompts;
    @Mock AiResultEventRepository events;
    @Mock KnowledgeSearchPort knowledge;
    @Mock LanguageModelPort model;
    @Mock ModelCallService modelCalls;
    @Mock Clock clock;
    @Mock MeterRegistry metrics;
    @Mock PlatformTransactionManager transactions;
    private final ObjectMapper mapper = new ObjectMapper();
    private DraftReplyService service;
    private static final String OUTPUT =
            """
            {"reply":"Review the guide", "citations":[], "needsHumanReview":true, "riskFlags":[]}
            """;

    @BeforeEach
    void createValidator() {
        service =
                new DraftReplyService(
                        jobs,
                        prompts,
                        events,
                        knowledge,
                        model,
                        modelCalls,
                        mapper,
                        clock,
                        metrics,
                        transactions);
    }

    @Test
    @DisplayName("A draft with evidence must cite at least one retrieved source")
    void rejectsMissingCitations() {
        assertThatThrownBy(() -> service.validateOutput(OUTPUT, List.of()))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("JSON after the output object is rejected")
    void rejectsTrailingJson() {
        String output = OUTPUT + "{}";
        assertThatThrownBy(() -> service.validateOutput(output, List.of()))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("Duplicate JSON keys are rejected")
    void rejectsDuplicateFields() {
        String output = OUTPUT.replace("\"reply\":", "\"reply\":\"hidden\",\"reply\":");
        assertThatThrownBy(() -> service.validateOutput(output, List.of()))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("Model output cannot introduce fields outside the draft schema")
    void rejectsUnknownFields() {
        String output = OUTPUT.replace("\"reply\":", "\"secret\":true,\"reply\":");
        assertThatThrownBy(() -> service.validateOutput(output, List.of()))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("Risk flags must belong to the supported vocabulary")
    void rejectsUnknownRiskFlags() {
        String output = OUTPUT.replace("\"riskFlags\":[]", "\"riskFlags\":[\"AUTOMATIC_SEND\"]");
        assertThatThrownBy(() -> service.validateOutput(output, List.of()))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("Oversized model output is rejected before JSON parsing")
    void rejectsOversizedOutput() {
        String output = "x".repeat(24001);
        assertThatThrownBy(() -> service.validateOutput(output, List.of()))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
