package com.portfolio.ai.infrastructure.knowledge;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.portfolio.ai.application.KnowledgeSearchPort;
import com.portfolio.ai.application.ServicePrincipal;
import com.portfolio.ai.domain.AiJobException;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/** Identity derives roles from its database; never trust roles supplied inside job input. */
@Component
public class KnowledgeRestClient implements KnowledgeSearchPort {
    private static final Set<String> KNOWN_ROLES = Set.of("ADMIN", "AGENT", "CUSTOMER");
    private static final int MAX_RESPONSE_BYTES = 131072;
    private final RestClient identity;
    private final RestClient knowledge;
    private final ObjectMapper mapper;
    private final String secret;

    public KnowledgeRestClient(
            ObjectMapper mapper,
            @Value("${ai.knowledge.identity-url:http://localhost:8081}") String identityUrl,
            @Value("${ai.knowledge.url:http://localhost:8084}") String knowledgeUrl,
            @Value("${ai.knowledge.client-secret:}") String secret) {
        var factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(3));
        factory.setReadTimeout(Duration.ofSeconds(15));
        identity = RestClient.builder().baseUrl(identityUrl).requestFactory(factory).build();
        knowledge = RestClient.builder().baseUrl(knowledgeUrl).requestFactory(factory).build();
        this.mapper = mapper;
        this.secret = secret;
    }

    @Override
    public List<Source> search(ServicePrincipal caller, String query, String correlationId) {
        try {
            if (secret.isBlank()) {
                throw new IllegalStateException("Knowledge client credentials are required");
            }
            var delegation = mapper.createObjectNode();
            delegation.put("tenantId", caller.tenantId().toString());
            delegation.put("requestedBy", caller.requestedBy().toString());
            var token =
                    identity.post()
                            .uri("/internal/v1/service-tokens")
                            .headers(
                                    headers -> {
                                        headers.setBasicAuth("ai-processing-service", secret);
                                        headers.set("X-Correlation-ID", correlationId);
                                        forwardTraceContext(headers);
                                    })
                            .body(delegation)
                            .exchange((request, response) -> readResponse(response));
            String accessToken = token.path("accessToken").asText();
            var roles = token.path("roles");
            if (accessToken.isBlank() || !roles.isArray() || roles.isEmpty() || roles.size() > 3) {
                throw new IllegalStateException("Invalid delegation");
            }
            for (var role : roles) {
                if (!role.isTextual() || !KNOWN_ROLES.contains(role.textValue())) {
                    throw new IllegalStateException("Invalid delegation");
                }
            }
            var body = mapper.createObjectNode();
            body.put("tenantId", caller.tenantId().toString());
            body.put("principalId", caller.requestedBy().toString());
            body.set("roles", roles);
            body.put("query", query);
            body.put("topK", 8);
            var matches =
                    knowledge
                            .post()
                            .uri("/internal/v1/knowledge/search")
                            .headers(
                                    headers -> {
                                        headers.setBearerAuth(accessToken);
                                        headers.set("X-Correlation-ID", correlationId);
                                        forwardTraceContext(headers);
                                    })
                            .body(body)
                            .exchange((request, response) -> readResponse(response));
            if (!matches.isArray() || matches.size() > 8) {
                throw new IllegalStateException("Invalid search response");
            }
            var sources = new ArrayList<Source>();
            var seen = new HashSet<UUID>();
            for (var match : matches) {
                var source = mapper.treeToValue(match, Source.class);
                if (source.chunkId() == null
                        || source.documentId() == null
                        || source.title() == null
                        || source.title().isBlank()
                        || source.title().length() > 300
                        || source.excerpt() == null
                        || source.excerpt().isBlank()
                        || source.excerpt().length() > 4000
                        || source.version() < 1
                        || (source.pageNumber() != null && source.pageNumber() < 1)
                        || !Double.isFinite(source.score())
                        || !seen.add(source.chunkId())) {
                    throw new IllegalStateException("Invalid search source");
                }
                sources.add(source);
            }
            return List.copyOf(sources);
        } catch (Exception failure) {
            // Do not expose remote bodies, credentials or retrieved content in errors.
            throw new AiJobException(
                    "AI_KNOWLEDGE_UNAVAILABLE", 503, "Knowledge search is unavailable");
        }
    }

    private void forwardTraceContext(HttpHeaders headers) {
        var attributes = RequestContextHolder.getRequestAttributes();
        if (attributes instanceof ServletRequestAttributes requestAttributes) {
            var request = requestAttributes.getRequest();
            String traceparent = request.getHeader("traceparent");
            if (traceparent != null
                    && traceparent.matches("[0-9a-f]{2}-[0-9a-f]{32}-[0-9a-f]{16}-[0-9a-f]{2}")) {
                headers.set("traceparent", traceparent);
                String tracestate = request.getHeader("tracestate");
                if (tracestate != null && tracestate.length() <= 512) {
                    headers.set("tracestate", tracestate);
                }
            }
        }
    }

    private JsonNode readResponse(ClientHttpResponse response) throws IOException {
        if (!response.getStatusCode().is2xxSuccessful()) {
            throw new IllegalStateException("Remote request failed");
        }
        var bytes = response.getBody().readNBytes(MAX_RESPONSE_BYTES + 1);
        if (bytes.length > MAX_RESPONSE_BYTES) {
            throw new IllegalStateException("Remote response exceeds limit");
        }
        var reader =
                mapper.reader()
                        .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                        .with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);
        return reader.readTree(bytes);
    }
}
