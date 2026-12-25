package com.portfolio.worker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.portfolio.contracts.EventEnvelope;
import com.portfolio.contracts.TicketAnalysisRequestedV1;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.RabbitMQContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Real RabbitMQ and real HTTP calls; the HTTP server below substitutes for Identity/AI Processing
 * Service.
 */
@SpringBootTest(
        properties = {
            "worker.analysis.enabled=true", "worker.client-secret=test-worker-secret",
            "worker.analysis.retry-delay-multiplier=0.0001", "worker.read-timeout=2s"
        })
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@Testcontainers
class AnalysisRequestWorkflowIT {
    @Container
    static final RabbitMQContainer RABBIT =
            new RabbitMQContainer("rabbitmq:3.13-management-alpine");

    private static final ObjectMapper JSON = new ObjectMapper().findAndRegisterModules();
    private static final HttpServer HTTP = startHttpServer();
    private static final Map<UUID, JsonNode> CREATED_JOBS = new ConcurrentHashMap<>();
    private static final Map<UUID, String> JOB_STATUS = new ConcurrentHashMap<>();
    private static final AtomicInteger TOKEN_CALLS = new AtomicInteger();
    private static final AtomicInteger CREATE_CALLS = new AtomicInteger();
    private static final AtomicInteger EXECUTE_CALLS = new AtomicInteger();
    private static volatile String failureMode = "NONE";
    private static volatile JsonNode lastDelegation;
    private static volatile String lastTraceparent;
    @Autowired RabbitTemplate rabbit;

    @Test
    @DisplayName("A queued request obtains a delegated token, creates a job and executes it")
    void queuedRequestCreatesAndExecutesJob() throws Exception {
        // Given
        var request = newRequest();
        var tenantId = UUID.randomUUID();

        // When
        publish(tenantId, request);

        // Then
        await().atMost(Duration.ofSeconds(10))
                .untilAsserted(
                        () -> assertThat(JOB_STATUS.get(request.jobId())).isEqualTo("SUCCEEDED"));
        var submittedJob = CREATED_JOBS.get(request.jobId());
        assertThat(submittedJob.path("tenantId").asText()).isEqualTo(tenantId.toString());
        assertThat(submittedJob.path("requestedBy").asText())
                .isEqualTo(request.requestedBy().toString());
        assertThat(submittedJob.path("input").path("subject").asText())
                .isEqualTo(request.subject());
        assertThat(submittedJob.path("input").path("contentVersion").longValue()).isEqualTo(2);
        assertThat(lastDelegation.path("tenantId").asText()).isEqualTo(tenantId.toString());
        assertThat(lastDelegation.path("requestedBy").asText())
                .isEqualTo(request.requestedBy().toString());
        assertThat(lastTraceparent)
                .isEqualTo("00-12345678901234567890123456789012-1234567890123456-01");
    }

    @Test
    @DisplayName(
            "Duplicate delivery keeps the same job ID and does not execute a completed job again")
    void duplicateDeliveryDoesNotExecuteCompletedJobAgain() throws Exception {
        // Given
        var request = newRequest();
        var tenantId = UUID.randomUUID();
        publish(tenantId, request);
        await().atMost(Duration.ofSeconds(10))
                .untilAsserted(
                        () -> assertThat(JOB_STATUS.get(request.jobId())).isEqualTo("SUCCEEDED"));

        // When
        publish(tenantId, request);

        // Then
        await().atMost(Duration.ofSeconds(10))
                .untilAsserted(() -> assertThat(CREATE_CALLS.get()).isEqualTo(2));
        assertThat(EXECUTE_CALLS.get()).isEqualTo(1);
        assertThat(CREATED_JOBS).hasSize(1);
    }

    @Test
    @DisplayName("A temporary HTTP failure is retried with the same job and original snapshot")
    void temporaryFailureRetriesSameJob() throws Exception {
        // Given
        failureMode = "FAIL_ONCE";
        var request = newRequest();

        // When
        publish(UUID.randomUUID(), request);

        // Then
        await().atMost(Duration.ofSeconds(10))
                .untilAsserted(
                        () -> assertThat(JOB_STATUS.get(request.jobId())).isEqualTo("SUCCEEDED"));
        assertThat(CREATED_JOBS).hasSize(1);
        assertThat(EXECUTE_CALLS.get()).isEqualTo(2);
    }

    @Test
    @DisplayName("A running response is retried instead of acknowledging unfinished work")
    void runningJobIsCheckedAgainBeforeAcknowledgment() throws Exception {
        // Given
        failureMode = "RUNNING_ONCE";
        var request = newRequest();

        // When
        publish(UUID.randomUUID(), request);

        // Then
        await().atMost(Duration.ofSeconds(10))
                .untilAsserted(
                        () -> assertThat(JOB_STATUS.get(request.jobId())).isEqualTo("SUCCEEDED"));
        assertThat(EXECUTE_CALLS.get()).isEqualTo(2);
    }

    @Test
    @DisplayName("A permanent authentication failure goes directly to the dead-letter queue")
    void authenticationFailureGoesToDeadLetterQueue() throws Exception {
        // Given
        failureMode = "UNAUTHORIZED";
        var request = newRequest();

        // When
        publish(UUID.randomUUID(), request);

        // Then
        var rejected = rabbit.receive("ai.ticket-analysis.dlq", 10000);
        assertThat(rejected).isNotNull();
        assertThat(rejected.getMessageProperties().getHeaders())
                .containsEntry("lastErrorCode", "REMOTE_HTTP_401");
        assertThat(TOKEN_CALLS.get()).isEqualTo(1);
        assertThat(CREATE_CALLS.get()).isZero();
    }

    @Test
    @DisplayName("An unavailable service is tried once plus four delayed retries, then sent to DLQ")
    void exhaustedRetriesGoToDeadLetterQueue() throws Exception {
        // Given
        failureMode = "ALWAYS_UNAVAILABLE";
        var request = newRequest();

        // When
        publish(UUID.randomUUID(), request);

        // Then
        var rejected = rabbit.receive("ai.ticket-analysis.dlq", 15000);
        assertThat(rejected).isNotNull();
        var savedEvent = JSON.readTree(rejected.getBody());
        assertThat(savedEvent.path("eventId").asText()).isEqualTo(request.jobId().toString());
        assertThat(rejected.getMessageProperties().getHeaders()).containsEntry("attempt", 5);
        assertThat(EXECUTE_CALLS.get()).isEqualTo(5);
        assertThat(CREATED_JOBS).hasSize(1);
    }

    @Test
    @DisplayName("Malformed JSON goes to DLQ without calling Identity or AI Processing Service")
    void malformedEventNeverCallsServices() {
        // Given
        var malformed = new Message("{broken".getBytes(StandardCharsets.UTF_8));

        // When
        rabbit.send("platform.domain.x", TicketAnalysisRequestedV1.EVENT_TYPE, malformed);

        // Then
        var rejected = rabbit.receive("ai.ticket-analysis.dlq", 10000);
        assertThat(rejected).isNotNull();
        assertThat(TOKEN_CALLS.get()).isZero();
    }

    @Test
    @DisplayName("An event with mismatching ticket identities goes to DLQ before any HTTP call")
    void mismatchedTicketIdentityNeverCallsServices() throws Exception {
        // Given
        var request = newRequest();
        var envelope = envelope(UUID.randomUUID(), request);
        var invalidEnvelope = JSON.valueToTree(envelope);
        ((com.fasterxml.jackson.databind.node.ObjectNode) invalidEnvelope)
                .put("subjectId", UUID.randomUUID().toString());
        var message = new Message(JSON.writeValueAsBytes(invalidEnvelope));

        // When
        rabbit.send("platform.domain.x", TicketAnalysisRequestedV1.EVENT_TYPE, message);

        // Then
        var rejected = rabbit.receive("ai.ticket-analysis.dlq", 10000);
        assertThat(rejected).isNotNull();
        assertThat(TOKEN_CALLS.get()).isZero();
    }

    @Test
    @DisplayName(
            "A request without contentVersion goes to DLQ instead of silently using version zero")
    void missingContentVersionNeverCallsServices() throws Exception {
        // Given
        var request = newRequest();
        var event = envelope(UUID.randomUUID(), request);
        var invalidEnvelope = JSON.valueToTree(event);
        var payload = (com.fasterxml.jackson.databind.node.ObjectNode) invalidEnvelope.path("data");
        payload.remove("contentVersion");
        var message = new Message(JSON.writeValueAsBytes(invalidEnvelope));

        // When
        rabbit.send("platform.domain.x", TicketAnalysisRequestedV1.EVENT_TYPE, message);

        // Then
        var rejected = rabbit.receive("ai.ticket-analysis.dlq", 10000);
        assertThat(rejected).isNotNull();
        assertThat(TOKEN_CALLS.get()).isZero();
    }

    // Fixture setup follows the business scenarios; no external service state is shared across
    // tests.

    @AfterAll
    static void stopHttpServer() {
        HTTP.stop(0);
    }

    @BeforeEach
    void resetServiceStubs() {
        failureMode = "NONE";
        CREATED_JOBS.clear();
        JOB_STATUS.clear();
        TOKEN_CALLS.set(0);
        CREATE_CALLS.set(0);
        EXECUTE_CALLS.set(0);
    }

    private TicketAnalysisRequestedV1 newRequest() {
        return new TicketAnalysisRequestedV1(
                UUID.randomUUID(),
                UUID.randomUUID(),
                UUID.randomUUID(),
                "Cannot sign in",
                "Password reset failed",
                2);
    }

    private EventEnvelope<TicketAnalysisRequestedV1> envelope(
            UUID tenantId, TicketAnalysisRequestedV1 request) {
        return new EventEnvelope<>(
                request.jobId(),
                TicketAnalysisRequestedV1.EVENT_TYPE,
                Instant.now(),
                "ticket-service",
                request.jobId().toString(),
                null,
                tenantId,
                request.ticketId(),
                1,
                request);
    }

    private void publish(UUID tenantId, TicketAnalysisRequestedV1 request) throws Exception {
        var event = envelope(tenantId, request);
        var properties = new MessageProperties();
        properties.setContentType("application/json");
        properties.setMessageId(request.jobId().toString());
        properties.setHeader(
                "traceparent", "00-12345678901234567890123456789012-1234567890123456-01");
        var message = new Message(JSON.writeValueAsBytes(event), properties);
        rabbit.send("platform.domain.x", TicketAnalysisRequestedV1.EVENT_TYPE, message);
    }

    private static HttpServer startHttpServer() {
        try {
            var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext(
                    "/internal/v1/service-tokens", AnalysisRequestWorkflowIT::issueToken);
            server.createContext("/internal/v1/ai-jobs", AnalysisRequestWorkflowIT::handleJob);
            server.start();
            return server;
        } catch (IOException exception) {
            throw new IllegalStateException(exception);
        }
    }

    private static void issueToken(HttpExchange exchange) throws IOException {
        TOKEN_CALLS.incrementAndGet();
        lastDelegation = JSON.readTree(exchange.getRequestBody());
        String basic = exchange.getRequestHeaders().getFirst("Authorization");
        String expectedBasic =
                "Basic "
                        + java.util.Base64.getEncoder()
                                .encodeToString(
                                        "ai-worker:test-worker-secret"
                                                .getBytes(StandardCharsets.UTF_8));
        if ("UNAUTHORIZED".equals(failureMode) || !expectedBasic.equals(basic)) {
            respond(exchange, 401, "{}");
            return;
        }
        respond(exchange, 200, "{\"accessToken\":\"test-service-token\"}");
    }

    private static void handleJob(HttpExchange exchange) throws IOException {
        if (!"Bearer test-service-token"
                .equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
            respond(exchange, 401, "{}");
            return;
        }
        lastTraceparent = exchange.getRequestHeaders().getFirst("traceparent");
        String path = exchange.getRequestURI().getPath();
        UUID jobId;
        String status;
        if (path.endsWith("/execute")) {
            jobId = UUID.fromString(path.split("/")[4]);
            int attempt = EXECUTE_CALLS.incrementAndGet();
            if ("ALWAYS_UNAVAILABLE".equals(failureMode)
                    || ("FAIL_ONCE".equals(failureMode) && attempt == 1)) {
                respond(exchange, 503, "{}");
                return;
            }
            status = "RUNNING_ONCE".equals(failureMode) && attempt == 1 ? "RUNNING" : "SUCCEEDED";
        } else {
            CREATE_CALLS.incrementAndGet();
            var job = JSON.readTree(exchange.getRequestBody());
            jobId = UUID.fromString(job.path("jobId").asText());
            CREATED_JOBS.putIfAbsent(jobId, job);
            JOB_STATUS.putIfAbsent(jobId, "QUEUED");
            status = JOB_STATUS.get(jobId);
        }
        var response = CREATED_JOBS.get(jobId).deepCopy();
        ((com.fasterxml.jackson.databind.node.ObjectNode) response).put("status", status);
        respond(exchange, 200, response.toString());
        JOB_STATUS.put(jobId, status);
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        var bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    @DynamicPropertySource
    static void configureDependencies(DynamicPropertyRegistry properties) {
        String url = "http://127.0.0.1:" + HTTP.getAddress().getPort();
        properties.add("worker.identity-url", () -> url);
        properties.add("worker.processing-url", () -> url);
        properties.add("spring.rabbitmq.host", RABBIT::getHost);
        properties.add("spring.rabbitmq.port", RABBIT::getAmqpPort);
        properties.add("spring.rabbitmq.username", RABBIT::getAdminUsername);
        properties.add("spring.rabbitmq.password", RABBIT::getAdminPassword);
    }
}
