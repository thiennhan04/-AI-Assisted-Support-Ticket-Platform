package com.portfolio.ai.infrastructure.provider;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.portfolio.ai.application.LanguageModelPort;
import com.portfolio.ai.application.ModelProviderException;
import com.portfolio.ai.infrastructure.config.ModelProviderProperties;
import java.io.InputStream;
import java.net.ConnectException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/** Provider-neutral gateway contract, not a vendor-specific API or an implicit SDK adapter. */
@Component
@ConditionalOnProperty(name = "ai.model.provider", havingValue = "http")
public class HttpLanguageModelAdapter implements LanguageModelPort {
    private final ModelProviderProperties settings;
    private final ObjectMapper mapper;
    private final HttpClient client;

    public HttpLanguageModelAdapter(ModelProviderProperties settings, ObjectMapper mapper) {
        this.settings = settings;
        this.mapper = mapper;
        client =
                HttpClient.newBuilder()
                        .connectTimeout(Duration.ofSeconds(3))
                        .followRedirects(HttpClient.Redirect.NEVER)
                        .build();
    }

    @Override
    public String modelId() {
        return settings.getModelId();
    }

    @Override
    public boolean supportsIdempotency() {
        return settings.isIdempotencySupported();
    }

    @Override
    public GenerationResult generate(GenerationRequest request) {
        try {
            var body = mapper.createObjectNode();
            body.put("model", settings.getModelId());
            body.put("systemPrompt", request.systemPrompt());
            body.put("userPrompt", request.userPrompt());
            body.set("outputSchema", request.outputSchema());
            body.put("maxOutputTokens", request.maxOutputTokens());
            var builder =
                    HttpRequest.newBuilder(URI.create(settings.getUrl()))
                            .timeout(settings.getRequestTimeout())
                            .header("Content-Type", "application/json")
                            .header("Authorization", "Bearer " + settings.getApiKey())
                            .header("Idempotency-Key", request.requestId())
                            .header("X-Correlation-ID", request.correlationId());
            if (request.traceparent() != null) {
                builder.header("traceparent", request.traceparent());
            }
            HttpRequest httpRequest =
                    builder.POST(HttpRequest.BodyPublishers.ofString(body.toString())).build();
            HttpResponse<InputStream> response =
                    client.send(httpRequest, HttpResponse.BodyHandlers.ofInputStream());
            try (InputStream stream = response.body()) {
                int status = response.statusCode();
                if (status == 429) {
                    throw new ModelProviderException("AI_MODEL_RATE_LIMITED", true, true, true);
                }
                if (status >= 500) {
                    throw new ModelProviderException("AI_MODEL_UNAVAILABLE", true, true, true);
                }
                if (status < 200 || status >= 300) {
                    throw new ModelProviderException(
                            "AI_MODEL_REQUEST_REJECTED", false, true, true);
                }
                byte[] bytes = stream.readNBytes(131073);
                if (bytes.length > 131072) {
                    throw invalidResponse();
                }
                var reader =
                        mapper.reader()
                                .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                                .with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);
                JsonNode json = reader.readTree(bytes);
                if (json == null || !json.isObject() || !json.path("output").isTextual()) {
                    throw invalidResponse();
                }
                int inputTokens = tokenCount(json, "inputTokens");
                int outputTokens = tokenCount(json, "outputTokens");
                int cachedTokens = tokenCount(json, "cachedInputTokens");
                return new GenerationResult(
                        json.path("output").asText(),
                        inputTokens,
                        outputTokens,
                        cachedTokens,
                        false);
            }
        } catch (ModelProviderException safeFailure) {
            throw safeFailure;
        } catch (JsonProcessingException invalidJson) {
            throw invalidResponse();
        } catch (ConnectException notConnected) {
            throw new ModelProviderException("AI_MODEL_UNAVAILABLE", true, false, true);
        } catch (HttpTimeoutException timeout) {
            throw new ModelProviderException("AI_MODEL_TIMEOUT", true, true, true);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new ModelProviderException("AI_MODEL_INTERRUPTED", false, true, true);
        } catch (Exception invalidOrUnavailable) {
            // An I/O failure after sending is ambiguous; only an idempotent gateway may retry it.
            throw new ModelProviderException("AI_MODEL_UNAVAILABLE", true, true, true);
        }
    }

    private int tokenCount(JsonNode json, String name) {
        JsonNode value = json.path(name);
        if (!value.isIntegralNumber() || !value.canConvertToInt() || value.intValue() < 0) {
            throw invalidResponse();
        }
        return value.intValue();
    }

    private ModelProviderException invalidResponse() {
        return new ModelProviderException("AI_MODEL_INVALID_RESPONSE", false, true, true);
    }
}
