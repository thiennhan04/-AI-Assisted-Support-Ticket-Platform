package com.portfolio.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.source.ImmutableJWKSet;
import com.nimbusds.jose.proc.SecurityContext;
import com.portfolio.ai.application.AiJobService;
import com.portfolio.ai.domain.AiJobException;
import com.sun.net.httpserver.HttpServer;
import jakarta.persistence.EntityManager;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

@SpringBootTest(properties = "ai.model.budget-enabled=false")
@AutoConfigureMockMvc
@Testcontainers
class AiJobIT {
    private static final String BASE = "/internal/v1/ai-jobs";
    private static final String ISSUER = "http://identity.test";
    private static final UUID TENANT = UUID.randomUUID();
    private static final UUID OTHER_TENANT = UUID.randomUUID();
    private static final UUID USER = UUID.randomUUID();
    private static final UUID TICKET = UUID.randomUUID();
    private static final RSAKey KEY = key();
    private static final HttpServer JWKS = jwksServer();
    private static final NimbusJwtEncoder ENCODER =
            new NimbusJwtEncoder(new ImmutableJWKSet<SecurityContext>(new JWKSet(KEY)));

    @Container
    static final PostgreSQLContainer<?> POSTGRES =
            new PostgreSQLContainer<>(
                    DockerImageName.parse("pgvector/pgvector:0.8.1-pg16")
                            .asCompatibleSubstituteFor("postgres"));

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("security.service-jwt.issuer", () -> ISSUER);
        registry.add(
                "security.service-jwt.jwk-set-uri",
                () -> "http://localhost:" + JWKS.getAddress().getPort() + "/jwks");
    }

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper mapper;
    @Autowired AiJobService service;
    @Autowired EntityManager entities;
    @Autowired PlatformTransactionManager transactions;

    @BeforeEach
    void cleanJobs() {
        new TransactionTemplate(transactions)
                .executeWithoutResult(
                        transaction -> {
                            entities.createQuery("delete from AiResultEvent").executeUpdate();
                            entities.createNativeQuery("DELETE FROM ai.model_usage")
                                    .executeUpdate();
                            entities.createQuery("delete from AiJob").executeUpdate();
                        });
    }

    @AfterAll
    static void stopJwks() {
        JWKS.stop(0);
    }

    @Test
    void createsAndReadsQueuedJobWithNoInputLeakInResponse() throws Exception {
        var id = UUID.randomUUID();
        create(id, "{\"subject\":\"Cannot sign in\"}")
                .andExpect(status().isAccepted())
                .andExpect(header().string("Location", BASE + "/" + id))
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.status").value("QUEUED"))
                .andExpect(jsonPath("$.attemptCount").value(0))
                .andExpect(jsonPath("$.input").doesNotExist());
        mvc.perform(get(BASE + "/" + id).header("Authorization", bearer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.jobId").value(id.toString()));
        assertThat(count()).isEqualTo(1);
    }

    @Test
    void reorderedInputAndDifferentCorrelationReplayOriginalJob() throws Exception {
        var id = UUID.randomUUID();
        create(id, "{\"subject\":\"Login\",\"nested\":{\"b\":2,\"a\":1}}")
                .andExpect(status().isAccepted());
        var replay =
                body(id, "{\"nested\":{\"a\":1,\"b\":2},\"subject\":\"Login\"}")
                        .replace("test-correlation", "retry-correlation");
        postBody(replay, bearer())
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.correlationId").value("test-correlation"));
        assertThat(count()).isEqualTo(1);
    }

    @Test
    void differentJobIdsWithIdenticalLogicalInputReturnCanonicalJob() throws Exception {
        var first = UUID.randomUUID();
        create(first, "{\"subject\":\"Login\"}").andExpect(status().isAccepted());
        create(UUID.randomUUID(), "{\"subject\":\"Login\"}")
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.jobId").value(first.toString()));
        assertThat(count()).isEqualTo(1);
    }

    @Test
    void sameIdWithChangedInputOperationOrSubjectReturnsConflict() throws Exception {
        var id = UUID.randomUUID();
        var input = "{\"subject\":\"Login\"}";
        create(id, input).andExpect(status().isAccepted());
        create(id, "{\"subject\":\"Payment\"}")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("AI_JOB_INPUT_CONFLICT"));
        postBody(body(id, input).replace("ANALYZE_TICKET", "DRAFT_REPLY"), bearer())
                .andExpect(status().isConflict());
        postBody(body(id, input).replace(TICKET.toString(), UUID.randomUUID().toString()), bearer())
                .andExpect(status().isConflict());
        assertThat(count()).isEqualTo(1);
    }

    @Test
    void terminalReplayReturns200AndCompletionCannotOverwriteResult() throws Exception {
        var id = UUID.randomUUID();
        var input = "{\"subject\":\"Login\"}";
        create(id, input).andExpect(status().isAccepted());
        assertThat(service.tryStart(TENANT, id)).isPresent();
        assertThat(service.tryStart(TENANT, id)).isEmpty();
        create(id, input)
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.status").value("RUNNING"));
        var output = mapper.readTree("{\"summary\":\"Cannot sign in\"}");
        var completed = service.succeed(TENANT, id, output);
        var replayed = service.succeed(TENANT, id, output);
        assertThat(replayed.getOutputPayload()).isEqualTo(completed.getOutputPayload());
        assertThat(replayed.getCompletedAt()).isEqualTo(completed.getCompletedAt());
        assertThatThrownBy(() -> service.fail(TENANT, id, "TIMEOUT"))
                .isInstanceOf(AiJobException.class);
        create(id, input)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCEEDED"))
                .andExpect(jsonPath("$.output.summary").value("Cannot sign in"));
    }

    @Test
    void failedJobIsTerminalAndSameFailureCanBeReportedAgain() throws Exception {
        var id = UUID.randomUUID();
        var input = "{\"subject\":\"Login\"}";
        create(id, input).andExpect(status().isAccepted());
        assertThatThrownBy(() -> service.fail(TENANT, id, "TIMEOUT"))
                .isInstanceOf(AiJobException.class);
        service.tryStart(TENANT, id);
        var failed = service.fail(TENANT, id, "PROVIDER_TIMEOUT");
        var replayed = service.fail(TENANT, id, "PROVIDER_TIMEOUT");
        assertThat(replayed.getErrorCode()).isEqualTo(failed.getErrorCode());
        assertThat(replayed.getCompletedAt()).isEqualTo(failed.getCompletedAt());
        create(id, input)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("FAILED"));
        assertThat(service.tryStart(TENANT, id)).isEmpty();
    }

    @Test
    void concurrentIdenticalRequestsCreateExactlyOneJob() throws Exception {
        var id = UUID.randomUUID();
        var ready = new CountDownLatch(2);
        var start = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var task =
                    (java.util.concurrent.Callable<Integer>)
                            () -> {
                                ready.countDown();
                                if (!start.await(10, TimeUnit.SECONDS))
                                    throw new IllegalStateException("Test timed out");
                                return create(id, "{\"subject\":\"Login\"}")
                                        .andReturn()
                                        .getResponse()
                                        .getStatus();
                            };
            var first = executor.submit(task);
            var second = executor.submit(task);
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            assertThat(first.get(20, TimeUnit.SECONDS)).isEqualTo(202);
            assertThat(second.get(20, TimeUnit.SECONDS)).isEqualTo(202);
        }
        assertThat(count()).isEqualTo(1);
    }

    @Test
    void concurrentDifferentIdsWithSameInputReturnOneCanonicalIdentity() throws Exception {
        var start = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var task =
                    (java.util.concurrent.Callable<String>)
                            () -> {
                                start.await();
                                var response =
                                        create(UUID.randomUUID(), "{\"subject\":\"Login\"}")
                                                .andExpect(status().isAccepted())
                                                .andReturn()
                                                .getResponse();
                                return mapper.readTree(response.getContentAsString())
                                        .get("jobId")
                                        .asText();
                            };
            var first = executor.submit(task);
            var second = executor.submit(task);
            start.countDown();
            assertThat(first.get(20, TimeUnit.SECONDS)).isEqualTo(second.get(20, TimeUnit.SECONDS));
        }
        assertThat(count()).isEqualTo(1);
    }

    @Test
    void alteredSignatureIsRejectedBeforeAnyJobIsCreated() throws Exception {
        var parts = bearer().substring("Bearer ".length()).split("\\.");
        var signature = java.util.Base64.getUrlDecoder().decode(parts[2]);
        signature[0] ^= 1;
        parts[2] = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(signature);
        var tampered = "Bearer " + String.join(".", parts);
        postBody(body(UUID.randomUUID(), "{\"subject\":\"Login\"}"), tampered)
                .andExpect(status().isUnauthorized());
        assertThat(count()).isZero();
    }

    @Test
    void concurrentDifferentInputWithSameIdHasOneWinner() throws Exception {
        var id = UUID.randomUUID();
        var start = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var first =
                    executor.submit(
                            () -> {
                                start.await();
                                return create(id, "{\"subject\":\"Login\"}")
                                        .andReturn()
                                        .getResponse()
                                        .getStatus();
                            });
            var second =
                    executor.submit(
                            () -> {
                                start.await();
                                return create(id, "{\"subject\":\"Payment\"}")
                                        .andReturn()
                                        .getResponse()
                                        .getStatus();
                            });
            start.countDown();
            assertThat(List.of(first.get(20, TimeUnit.SECONDS), second.get(20, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(202, 409);
        }
        assertThat(count()).isEqualTo(1);
    }

    @Test
    void onlyOneConcurrentPipelineCanStartJob() throws Exception {
        var id = UUID.randomUUID();
        create(id, "{\"subject\":\"Login\"}").andExpect(status().isAccepted());
        var start = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var task =
                    (java.util.concurrent.Callable<Boolean>)
                            () -> {
                                start.await();
                                return service.tryStart(TENANT, id).isPresent();
                            };
            var first = executor.submit(task);
            var second = executor.submit(task);
            start.countDown();
            assertThat(List.of(first.get(20, TimeUnit.SECONDS), second.get(20, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(true, false);
        }
    }

    @Test
    void signedTenantAndUserCannotBeOverriddenAndOtherTenantLookupIsHidden() throws Exception {
        var id = UUID.randomUUID();
        create(id, "{\"subject\":\"Login\"}").andExpect(status().isAccepted());
        var wrongTenant =
                body(UUID.randomUUID(), "{\"subject\":\"Login\"}")
                        .replace(TENANT.toString(), OTHER_TENANT.toString());
        postBody(wrongTenant, bearer()).andExpect(status().isForbidden());
        var wrongUser =
                body(UUID.randomUUID(), "{\"subject\":\"Login\"}")
                        .replace(USER.toString(), UUID.randomUUID().toString());
        postBody(wrongUser, bearer()).andExpect(status().isForbidden());
        mvc.perform(
                        get(BASE + "/" + id)
                                .header(
                                        "Authorization",
                                        token(
                                                "ai-worker",
                                                "ai-internal",
                                                ISSUER,
                                                OTHER_TENANT,
                                                USER,
                                                "ai:jobs",
                                                300)))
                .andExpect(status().isNotFound());
        mvc.perform(
                        get(BASE + "/" + id)
                                .header(
                                        "Authorization",
                                        token(
                                                "ai-worker",
                                                "ai-internal",
                                                ISSUER,
                                                TENANT,
                                                UUID.randomUUID(),
                                                "ai:jobs",
                                                300)))
                .andExpect(status().isNotFound());
        var foreignBody =
                body(id, "{\"subject\":\"Login\"}")
                        .replace(TENANT.toString(), OTHER_TENANT.toString());
        var foreignToken =
                token("ai-worker", "ai-internal", ISSUER, OTHER_TENANT, USER, "ai:jobs", 300);
        postBody(foreignBody, foreignToken).andExpect(status().isConflict());
        assertThat(count()).isEqualTo(1);
        assertThatThrownBy(() -> service.tryStart(OTHER_TENANT, id))
                .isInstanceOf(AiJobException.class);
    }

    @Test
    void rejectsUserTokensWrongCallerAudienceIssuerExpiryAndMissingScope() throws Exception {
        var body = body(UUID.randomUUID(), "{\"subject\":\"Login\"}");
        mvc.perform(post(BASE).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isUnauthorized());
        postBody(
                        body,
                        token(
                                USER.toString(),
                                "ticket-platform",
                                ISSUER,
                                TENANT,
                                USER,
                                "ai:jobs",
                                300))
                .andExpect(status().isUnauthorized());
        postBody(body, token("other-service", "ai-internal", ISSUER, TENANT, USER, "ai:jobs", 300))
                .andExpect(status().isUnauthorized());
        postBody(
                        body,
                        token(
                                "ai-worker",
                                "knowledge-internal",
                                ISSUER,
                                TENANT,
                                USER,
                                "ai:jobs",
                                300))
                .andExpect(status().isUnauthorized());
        postBody(
                        body,
                        token(
                                "ai-worker",
                                "ai-internal",
                                "http://wrong.test",
                                TENANT,
                                USER,
                                "ai:jobs",
                                300))
                .andExpect(status().isUnauthorized());
        postBody(body, token("ai-worker", "ai-internal", ISSUER, TENANT, USER, "ai:jobs", -120))
                .andExpect(status().isUnauthorized());
        postBody(
                        body,
                        token(
                                "ai-worker",
                                "ai-internal",
                                ISSUER,
                                TENANT,
                                USER,
                                "knowledge:search",
                                300))
                .andExpect(status().isForbidden());
        assertThat(count()).isZero();
    }

    @Test
    void rejectsUnknownFieldsDuplicateJsonInvalidShapeAndOversizedInput() throws Exception {
        var id = UUID.randomUUID();
        postBody(
                        body(id, "{\"subject\":\"Login\"}")
                                .replace("\"jobType\"", "\"unknown\":true,\"jobType\""),
                        bearer())
                .andExpect(status().isBadRequest());
        create(id, "{\"subject\":\"Login\",\"subject\":\"Payment\"}")
                .andExpect(status().isBadRequest());
        create(id, "{}").andExpect(status().isBadRequest());
        create(id, "[]").andExpect(status().isBadRequest());
        var large =
                mapper.createObjectNode().put("a", "a".repeat(40000)).put("b", "b".repeat(30000));
        create(id, large.toString()).andExpect(status().isPayloadTooLarge());
        postBody(
                        body(id, "{\"subject\":\"Login\"}")
                                .replace("ANALYZE_TICKET", "UNSUPPORTED"),
                        bearer())
                .andExpect(status().isBadRequest());
        mvc.perform(get(BASE + "/not-a-uuid").header("Authorization", bearer()))
                .andExpect(status().isBadRequest());
        assertThat(count()).isZero();
    }

    @Test
    void clientCannotChangeStateThroughHttp() throws Exception {
        mvc.perform(
                        post(BASE + "/" + UUID.randomUUID() + "/start")
                                .header("Authorization", bearer()))
                .andExpect(status().isForbidden());
    }

    @Test
    void executeRunsFakeAnalysisAndReplaysTerminalJob() throws Exception {
        var id = UUID.randomUUID();
        create(
                        id,
                        "{\"subject\":\"Cannot sign in\",\"description\":\"Password reset fails\",\"contentVersion\":0}")
                .andExpect(status().isAccepted());
        for (int replay = 0; replay < 2; replay++) {
            mvc.perform(post(BASE + "/" + id + "/execute").header("Authorization", bearer()))
                    .andExpect(status().isOk())
                    .andExpect(header().string("Cache-Control", "no-store"))
                    .andExpect(jsonPath("$.status").value("SUCCEEDED"))
                    .andExpect(jsonPath("$.output.category").value("ACCOUNT"))
                    .andExpect(jsonPath("$.modelCallCount").value(1))
                    .andExpect(jsonPath("$.model").value("fake-ticket-analysis-v1"))
                    .andExpect(jsonPath("$.promptVersion").value("ticket-analysis/1.0.0"))
                    .andExpect(jsonPath("$.systemPrompt").doesNotExist());
        }
    }

    @Test
    void executeRejectsUserTokensAndOtherDelegation() throws Exception {
        var id = UUID.randomUUID();
        create(id, "{\"subject\":\"Login\"}").andExpect(status().isAccepted());
        var userToken =
                token(USER.toString(), "ticket-platform", ISSUER, TENANT, USER, "ai:jobs", 300);
        mvc.perform(post(BASE + "/" + id + "/execute").header("Authorization", userToken))
                .andExpect(status().isUnauthorized());
        var stranger =
                token(
                        "ai-worker",
                        "ai-internal",
                        ISSUER,
                        TENANT,
                        UUID.randomUUID(),
                        "ai:jobs",
                        300);
        mvc.perform(post(BASE + "/" + id + "/execute").header("Authorization", stranger))
                .andExpect(status().isNotFound());
        mvc.perform(post(BASE + "/" + id + "/execute")).andExpect(status().isUnauthorized());
    }

    private ResultActions create(UUID id, String input) throws Exception {
        return postBody(body(id, input), bearer());
    }

    private ResultActions postBody(String body, String authorization) throws Exception {
        return mvc.perform(
                post(BASE)
                        .header("Authorization", authorization)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body));
    }

    private String body(UUID id, String input) {
        return """
                {"jobId":"%s","tenantId":"%s","jobType":"ANALYZE_TICKET",
                 "subjectType":"TICKET","subjectId":"%s","input":%s,
                 "requestedBy":"%s","correlationId":"test-correlation"}
                """
                .formatted(id, TENANT, TICKET, input, USER);
    }

    private String bearer() {
        return token("ai-worker", "ai-internal", ISSUER, TENANT, USER, "ai:jobs", 300);
    }

    private String token(
            String subject,
            String audience,
            String issuer,
            UUID tenant,
            UUID user,
            String scope,
            int lifetime) {
        var now = Instant.now();
        var claims =
                JwtClaimsSet.builder()
                        .issuer(issuer)
                        .subject(subject)
                        .audience(List.of(audience))
                        .issuedAt(now.minusSeconds(300))
                        .expiresAt(now.plusSeconds(lifetime))
                        .claim("tid", tenant.toString())
                        .claim("principal_id", user.toString())
                        .claim("roles", List.of("AGENT"))
                        .claim("scope", scope)
                        .build();
        var header = JwsHeader.with(SignatureAlgorithm.RS256).keyId(KEY.getKeyID()).build();
        return "Bearer "
                + ENCODER.encode(JwtEncoderParameters.from(header, claims)).getTokenValue();
    }

    private long count() {
        return new TransactionTemplate(transactions)
                .execute(
                        transaction ->
                                entities.createQuery("select count(j) from AiJob j", Long.class)
                                        .getSingleResult());
    }

    private static RSAKey key() {
        try {
            var generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            var pair = generator.generateKeyPair();
            return new RSAKey.Builder((RSAPublicKey) pair.getPublic())
                    .privateKey((RSAPrivateKey) pair.getPrivate())
                    .keyID("test-current")
                    .build();
        } catch (Exception exception) {
            throw new IllegalStateException(exception);
        }
    }

    private static HttpServer jwksServer() {
        try {
            var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            var bytes = new JWKSet(KEY.toPublicJWK()).toString().getBytes(StandardCharsets.UTF_8);
            server.createContext(
                    "/jwks",
                    exchange -> {
                        exchange.getResponseHeaders().set("Content-Type", "application/json");
                        exchange.sendResponseHeaders(200, bytes.length);
                        try (var output = exchange.getResponseBody()) {
                            output.write(bytes);
                        }
                    });
            server.start();
            return server;
        } catch (Exception exception) {
            throw new IllegalStateException(exception);
        }
    }
}
