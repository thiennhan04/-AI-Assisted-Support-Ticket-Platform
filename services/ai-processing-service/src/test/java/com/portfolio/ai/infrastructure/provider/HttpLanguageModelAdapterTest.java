package com.portfolio.ai.infrastructure.provider;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.portfolio.ai.application.LanguageModelPort;
import com.portfolio.ai.application.ModelProviderException;
import com.portfolio.ai.infrastructure.config.ModelProviderProperties;
import com.sun.net.httpserver.HttpServer;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class HttpLanguageModelAdapterTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private final ModelProviderProperties settings = new ModelProviderProperties();
    private HttpServer gateway;
    private HttpLanguageModelAdapter adapter;
    private String receivedBody;
    private String receivedAuthorization;
    private String receivedIdempotencyKey;
    private String receivedTrace;
    private int responseStatus = 200;
    private String responseBody =
            """
            {"output":"answer", "inputTokens":20, "outputTokens":5, "cachedInputTokens":10}
            """;

    @Test
    @DisplayName("The gateway receives bounded generation parameters and returns token usage")
    void sendsRequestAndReadsUsage() {
        // Given
        var request = request();
        // When
        var result = adapter.generate(request);
        // Then
        assertThat(result.output()).isEqualTo("answer");
        assertThat(result.cachedInputTokens()).isEqualTo(10);
        assertThat(result.usageEstimated()).isFalse();
        assertThat(receivedBody).contains("\"maxOutputTokens\":100");
        assertThat(receivedAuthorization).isEqualTo("Bearer test-secret");
        assertThat(receivedIdempotencyKey).isEqualTo("job:initial");
        assertThat(receivedTrace).isEqualTo(request.traceparent());
    }

    @Test
    @DisplayName("Rate limits become safe typed errors without leaking the remote response")
    void sanitizesRateLimitFailure() {
        // Given
        responseStatus = 429;
        responseBody = "secret provider response";
        // When / Then
        assertThatThrownBy(() -> adapter.generate(request()))
                .isInstanceOf(ModelProviderException.class)
                .hasMessage("AI_MODEL_RATE_LIMITED");
    }

    @Test
    @DisplayName("Authentication failures must not trigger a transport retry")
    void rejectsNonRetryableHttpFailure() {
        // Given
        responseStatus = 401;
        // When / Then
        try {
            adapter.generate(request());
            throw new AssertionError("Expected rejection");
        } catch (ModelProviderException failure) {
            assertThat(failure.code()).isEqualTo("AI_MODEL_REQUEST_REJECTED");
            assertThat(failure.retryable()).isFalse();
        }
    }

    @Test
    @DisplayName("A response without usage cannot be reported as a free successful call")
    void requiresUsageMetadata() {
        // Given
        responseBody =
                """
                {"output":"answer"}
                """;
        // When / Then
        assertThatThrownBy(() -> adapter.generate(request()))
                .hasMessage("AI_MODEL_INVALID_RESPONSE");
    }

    @Test
    @DisplayName("Malformed gateway JSON is not retried as a network outage")
    void rejectsMalformedResponse() {
        // Given
        responseBody = "not JSON";
        // When / Then
        assertThatThrownBy(() -> adapter.generate(request()))
                .hasMessage("AI_MODEL_INVALID_RESPONSE");
    }

    @Test
    @DisplayName("HTTP mode requires configured prices, credentials and budget protection")
    void rejectsUnsafeConfiguration() {
        // Given
        settings.setProvider("http");
        // When / Then
        assertThatThrownBy(settings::validate).isInstanceOf(IllegalArgumentException.class);
        settings.setInputUsdPerMillion(BigDecimal.ONE);
        settings.setOutputUsdPerMillion(BigDecimal.ONE);
        settings.validate();
        settings.setBudgetEnabled(false);
        assertThatThrownBy(settings::validate).isInstanceOf(IllegalArgumentException.class);
    }

    @BeforeEach
    void startLocalGateway() throws Exception {
        gateway = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        gateway.createContext(
                "/generate",
                exchange -> {
                    receivedBody =
                            new String(
                                    exchange.getRequestBody().readAllBytes(),
                                    StandardCharsets.UTF_8);
                    receivedAuthorization = exchange.getRequestHeaders().getFirst("Authorization");
                    receivedIdempotencyKey =
                            exchange.getRequestHeaders().getFirst("Idempotency-Key");
                    receivedTrace = exchange.getRequestHeaders().getFirst("traceparent");
                    byte[] bytes = responseBody.getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(responseStatus, bytes.length);
                    try (var body = exchange.getResponseBody()) {
                        body.write(bytes);
                    }
                });
        gateway.start();
        settings.setUrl("http://127.0.0.1:" + gateway.getAddress().getPort() + "/generate");
        settings.setApiKey("test-secret");
        adapter = new HttpLanguageModelAdapter(settings, mapper);
    }

    @AfterEach
    void stopLocalGateway() {
        gateway.stop(0);
    }

    private LanguageModelPort.GenerationRequest request() {
        return new LanguageModelPort.GenerationRequest(
                "system",
                "user",
                mapper.createObjectNode(),
                mapper.createObjectNode(),
                false,
                "job:initial",
                "correlation",
                "00-12345678901234567890123456789012-1234567890123456-01",
                100);
    }
}
