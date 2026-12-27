package com.portfolio.ai.infrastructure.knowledge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.portfolio.ai.application.ServicePrincipal;
import com.portfolio.ai.domain.AiJobException;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

class KnowledgeRestClientTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private final ServicePrincipal caller =
            new ServicePrincipal(UUID.randomUUID(), UUID.randomUUID());
    private HttpServer server;
    private KnowledgeRestClient client;
    private String tokenResponse =
            """
            {"accessToken":"delegated-token", "tokenType":"Bearer", "expiresIn":300, "roles":["AGENT"]}
            """;
    private String searchResponse = "[]";
    private String tokenAuthorization;
    private String searchAuthorization;
    private String searchBody;
    private String delegationBody;
    private int searchStatus = 200;
    private String identityTraceparent;
    private String knowledgeTraceparent;
    private String knowledgeCorrelation;

    @Test
    @DisplayName("Correlation and W3C trace context continue through Identity and Knowledge calls")
    void forwardsTraceContext() {
        // Given
        String traceparent = "00-12345678901234567890123456789012-1234567890123456-01";
        var incoming = new MockHttpServletRequest();
        incoming.addHeader("traceparent", traceparent);
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(incoming));
        // When
        client.search(caller, "question", "draft-correlation");
        // Then
        assertThat(identityTraceparent).isEqualTo(traceparent);
        assertThat(knowledgeTraceparent).isEqualTo(traceparent);
        assertThat(knowledgeCorrelation).isEqualTo("draft-correlation");
    }

    @Test
    @DisplayName("Knowledge requests use Identity-derived roles and the original tenant and user")
    void sendsVerifiedDelegationToKnowledge() throws Exception {
        // Given
        searchResponse =
                """
                [{"chunkId":"51000000-0000-4000-8000-000000000001",
                  "documentId":"52000000-0000-4000-8000-000000000001", "title":"Guide",
                  "version":1,"pageNumber":2,"heading":null,"excerpt":"Reset password", "score":0.9}]
                """;
        // When
        var matches = client.search(caller, "Cannot sign in", "test-correlation");
        // Then
        assertThat(matches).hasSize(1);
        assertThat(tokenAuthorization).startsWith("Basic ");
        assertThat(searchAuthorization).isEqualTo("Bearer delegated-token");
        var delegation = mapper.readTree(delegationBody);
        assertThat(delegation.path("requestedBy").asText())
                .isEqualTo(caller.requestedBy().toString());
        var body = mapper.readTree(searchBody);
        assertThat(body.path("tenantId").asText()).isEqualTo(caller.tenantId().toString());
        assertThat(body.path("principalId").asText()).isEqualTo(caller.requestedBy().toString());
        assertThat(body.path("roles").toString()).isEqualTo("[\"AGENT\"]");
        assertThat(body.path("topK").intValue()).isEqualTo(8);
    }

    @Test
    @DisplayName("Empty search results are distinct from an unavailable dependency")
    void returnsEmptyMatches() {
        var matches = client.search(caller, "question", "correlation");
        assertThat(matches).isEmpty();
    }

    @Test
    @DisplayName("Knowledge authorization failures are sanitized and never become empty results")
    void rejectsForbiddenSearch() {
        searchStatus = 403;
        searchResponse = "secret remote body";
        assertThatThrownBy(() -> client.search(caller, "question", "correlation"))
                .isInstanceOf(AiJobException.class)
                .hasMessage("Knowledge search is unavailable");
    }

    @Test
    @DisplayName("Missing roles from Identity prevent the Knowledge request")
    void rejectsMissingDelegatedRoles() {
        tokenResponse = "{\"accessToken\":\"token\"}";
        assertThatThrownBy(() -> client.search(caller, "question", "correlation"))
                .isInstanceOf(AiJobException.class);
        assertThat(searchBody).isNull();
    }

    @Test
    @DisplayName("Oversized responses are rejected with a safe error")
    void boundsRemoteResponseSize() {
        searchResponse = "x".repeat(131073);
        assertThatThrownBy(() -> client.search(caller, "question", "correlation"))
                .isInstanceOf(AiJobException.class);
    }

    @Test
    @DisplayName("Missing client credentials do not trigger a network request")
    void requiresClientCredentials() {
        String url = "http://localhost:" + server.getAddress().getPort();
        var unconfigured = new KnowledgeRestClient(mapper, url, url, "");
        assertThatThrownBy(() -> unconfigured.search(caller, "question", "correlation"))
                .isInstanceOf(AiJobException.class);
        assertThat(delegationBody).isNull();
    }

    @BeforeEach
    void startLocalIdentityAndKnowledgeStub() throws Exception {
        server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        server.createContext(
                "/internal/v1/service-tokens",
                exchange -> {
                    tokenAuthorization = exchange.getRequestHeaders().getFirst("Authorization");
                    identityTraceparent = exchange.getRequestHeaders().getFirst("traceparent");
                    delegationBody =
                            new String(
                                    exchange.getRequestBody().readAllBytes(),
                                    StandardCharsets.UTF_8);
                    byte[] bytes = tokenResponse.getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, bytes.length);
                    try (var stream = exchange.getResponseBody()) {
                        stream.write(bytes);
                    }
                });
        server.createContext(
                "/internal/v1/knowledge/search",
                exchange -> {
                    searchAuthorization = exchange.getRequestHeaders().getFirst("Authorization");
                    knowledgeTraceparent = exchange.getRequestHeaders().getFirst("traceparent");
                    knowledgeCorrelation =
                            exchange.getRequestHeaders().getFirst("X-Correlation-ID");
                    searchBody =
                            new String(
                                    exchange.getRequestBody().readAllBytes(),
                                    StandardCharsets.UTF_8);
                    byte[] bytes = searchResponse.getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    exchange.sendResponseHeaders(searchStatus, bytes.length);
                    try (var stream = exchange.getResponseBody()) {
                        stream.write(bytes);
                    }
                });
        server.start();
        String url = "http://localhost:" + server.getAddress().getPort();
        client = new KnowledgeRestClient(mapper, url, url, "test-secret");
    }

    @AfterEach
    void stopServer() {
        RequestContextHolder.resetRequestAttributes();
        server.stop(0);
    }
}
