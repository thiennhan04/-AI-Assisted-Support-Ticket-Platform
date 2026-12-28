package com.portfolio.ai.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.portfolio.ai.infrastructure.provider.FakeLanguageModelAdapter;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** Read the valid-output test first, then the individual invalid-output cases. */
class TicketAnalysisResultTest {
    private static final String VALID_ANALYSIS_JSON =
            """
            {
              "summary": "Cannot log in",
              "category": "ACCOUNT",
              "priority": "MEDIUM",
              "rationale": "Access problem"
            }
            """;

    private final ObjectMapper objectMapper =
            new ObjectMapper().enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);

    @Test
    @DisplayName("Valid model JSON becomes a typed analysis result")
    void parsesValidAnalysisOutput() {
        // Given: the model returned all four required fields.
        var modelOutput = VALID_ANALYSIS_JSON;

        // When: parse and validate the output.
        var analysisResult = TicketAnalysisResult.parse(modelOutput, objectMapper);

        // Then: each field keeps its expected value.
        assertThat(analysisResult.summary()).isEqualTo("Cannot log in");
        assertThat(analysisResult.category()).isEqualTo("ACCOUNT");
        assertThat(analysisResult.priority()).isEqualTo("MEDIUM");
        assertThat(analysisResult.rationale()).isEqualTo("Access problem");
    }

    @Test
    @DisplayName("A missing model response is invalid")
    void rejectsNullResponse() {
        // Given: the provider returned no response.
        String modelOutput = null;

        // When / Then: parsing rejects the missing response.
        assertThatThrownBy(() -> TicketAnalysisResult.parse(modelOutput, objectMapper))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("JSON null is not an analysis object")
    void rejectsJsonNull() {
        // Given
        var modelOutput = "null";

        // When / Then
        assertThatThrownBy(() -> TicketAnalysisResult.parse(modelOutput, objectMapper))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("An array is not an analysis object")
    void rejectsJsonArray() {
        // Given
        var modelOutput = "[]";

        // When / Then
        assertThatThrownBy(() -> TicketAnalysisResult.parse(modelOutput, objectMapper))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("An empty object is missing the required analysis fields")
    void rejectsEmptyObject() {
        // Given
        var modelOutput = "{}";

        // When / Then
        assertThatThrownBy(() -> TicketAnalysisResult.parse(modelOutput, objectMapper))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("Markdown around JSON is not accepted")
    void rejectsMarkdownCodeFence() {
        // Given: the model wrapped otherwise valid JSON in a code fence.
        var modelOutput = "```json\n" + VALID_ANALYSIS_JSON + "\n```";

        // When / Then
        assertThatThrownBy(() -> TicketAnalysisResult.parse(modelOutput, objectMapper))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("Summary must be text, not a number")
    void rejectsNumericSummary() throws Exception {
        // Given
        ObjectNode outputFields = objectMapper.readValue(VALID_ANALYSIS_JSON, ObjectNode.class);
        outputFields.put("summary", 123);
        var modelOutput = outputFields.toString();

        // When / Then
        assertThatThrownBy(() -> TicketAnalysisResult.parse(modelOutput, objectMapper))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("Category must be one of the supported categories")
    void rejectsUnknownCategory() throws Exception {
        // Given
        ObjectNode outputFields = objectMapper.readValue(VALID_ANALYSIS_JSON, ObjectNode.class);
        outputFields.put("category", "UNKNOWN");
        var modelOutput = outputFields.toString();

        // When / Then
        assertThatThrownBy(() -> TicketAnalysisResult.parse(modelOutput, objectMapper))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("Priority must be one of the supported priorities")
    void rejectsUnknownPriority() throws Exception {
        // Given
        ObjectNode outputFields = objectMapper.readValue(VALID_ANALYSIS_JSON, ObjectNode.class);
        outputFields.put("priority", "UNKNOWN");
        var modelOutput = outputFields.toString();

        // When / Then
        assertThatThrownBy(() -> TicketAnalysisResult.parse(modelOutput, objectMapper))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("Unexpected fields are rejected")
    void rejectsAdditionalField() throws Exception {
        // Given
        ObjectNode outputFields = objectMapper.readValue(VALID_ANALYSIS_JSON, ObjectNode.class);
        outputFields.put("extra", true);
        var modelOutput = outputFields.toString();

        // When / Then
        assertThatThrownBy(() -> TicketAnalysisResult.parse(modelOutput, objectMapper))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("A required field cannot be omitted")
    void rejectsMissingRationale() throws Exception {
        // Given
        ObjectNode outputFields = objectMapper.readValue(VALID_ANALYSIS_JSON, ObjectNode.class);
        outputFields.remove("rationale");
        var modelOutput = outputFields.toString();

        // When / Then
        assertThatThrownBy(() -> TicketAnalysisResult.parse(modelOutput, objectMapper))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("Repeated JSON field names are rejected")
    void rejectsDuplicateSummaryField() {
        // Given: summary appears twice in the same JSON object.
        var modelOutput =
                """
                {
                  "summary": "First summary",
                  "summary": "Second summary",
                  "category": "ACCOUNT",
                  "priority": "MEDIUM",
                  "rationale": "Access problem"
                }
                """;

        // When / Then
        assertThatThrownBy(() -> TicketAnalysisResult.parse(modelOutput, objectMapper))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("A second JSON document after the result is rejected")
    void rejectsTrailingJson() {
        // Given
        var modelOutput = VALID_ANALYSIS_JSON + "{}";

        // When / Then
        assertThatThrownBy(() -> TicketAnalysisResult.parse(modelOutput, objectMapper))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("Summary cannot exceed 1000 characters")
    void rejectsOversizedSummary() throws Exception {
        // Given
        ObjectNode outputFields = objectMapper.readValue(VALID_ANALYSIS_JSON, ObjectNode.class);
        outputFields.put("summary", "x".repeat(1001));
        var modelOutput = outputFields.toString();

        // When / Then
        assertThatThrownBy(() -> TicketAnalysisResult.parse(modelOutput, objectMapper))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("The fake model returns the same valid suggestion for the same ticket")
    void fakeModelProducesDeterministicAnalysis() throws Exception {
        // Given: a payment ticket affecting all users.
        var fakeModel = new FakeLanguageModelAdapter(objectMapper);
        var ticketInput =
                objectMapper.readTree(
                        """
                {
                  "subject": "Payment refund",
                  "description": "All users affected"
                }
                """);
        var outputSchema = objectMapper.createObjectNode();
        var modelRequest =
                new LanguageModelPort.GenerationRequest(
                        "system", "user", outputSchema, ticketInput, false);

        // When: send exactly the same request twice.
        var firstOutput = fakeModel.generate(modelRequest).output();
        var secondOutput = fakeModel.generate(modelRequest).output();
        var analysisResult = TicketAnalysisResult.parse(firstOutput, objectMapper);

        // Then: the fake result is repeatable and follows the expected schema.
        assertThat(secondOutput).isEqualTo(firstOutput);
        assertThat(analysisResult.category()).isEqualTo("PAYMENT");
        assertThat(analysisResult.priority()).isEqualTo("URGENT");
    }

    @Test
    @DisplayName("Logging a model request must not reveal ticket text or prompts")
    void modelRequestToStringRedactsContent() throws Exception {
        // Given
        var ticketInput =
                objectMapper.readTree(
                        """
                {"subject": "Payment refund", "description": "All users affected"}
                """);
        var outputSchema = objectMapper.createObjectNode();
        var modelRequest =
                new LanguageModelPort.GenerationRequest(
                        "private system prompt",
                        "private user prompt",
                        outputSchema,
                        ticketInput,
                        false);

        // When
        var printableRequest = modelRequest.toString();

        // Then
        assertThat(printableRequest)
                .doesNotContain(
                        "Payment", "All users", "private system prompt", "private user prompt");
    }
}
