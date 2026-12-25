package com.portfolio.worker.application;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.portfolio.contracts.TicketAnalysisRequestedV1;
import java.time.Duration;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

/** Only HTTP integration lives here; the worker never invokes the model directly. */
@Component
@ConditionalOnProperty(name = "worker.analysis.enabled", havingValue = "true")
public class AnalysisJobClient {
    private final RestClient identity;
    private final RestClient orchestrator;
    private final ObjectMapper mapper;
    private final String clientId;
    private final String clientSecret;

    public AnalysisJobClient(
            ObjectMapper mapper,
            @Value("${worker.identity-url:http://localhost:8081}") String identityUrl,
            @Value("${worker.orchestrator-url:http://localhost:8083}") String orchestratorUrl,
            @Value("${worker.client-id:ai-worker}") String clientId,
            @Value("${worker.client-secret:}") String clientSecret,
            @Value("${worker.read-timeout:60s}") Duration readTimeout) {
        if (clientSecret.isBlank()) {
            throw new IllegalArgumentException("Worker client secret is required");
        }
        var requestFactory = new SimpleClientHttpRequestFactory();
        requestFactory.setConnectTimeout(Duration.ofSeconds(3));
        requestFactory.setReadTimeout(readTimeout);
        this.identity =
                RestClient.builder().baseUrl(identityUrl).requestFactory(requestFactory).build();
        this.orchestrator =
                RestClient.builder()
                        .baseUrl(orchestratorUrl)
                        .requestFactory(requestFactory)
                        .build();
        this.mapper = mapper;
        this.clientId = clientId;
        this.clientSecret = clientSecret;
    }

    public void execute(
            UUID tenantId,
            TicketAnalysisRequestedV1 request,
            String correlationId,
            String traceparent) {
        // 1. Obtain a short-lived token bound to this tenant and delegated user.
        var tokenRequest = mapper.createObjectNode();
        tokenRequest.put("tenantId", tenantId.toString());
        tokenRequest.put("requestedBy", request.requestedBy().toString());
        var tokenResponse =
                identity.post()
                        .uri("/internal/v1/service-tokens")
                        .headers(
                                headers -> {
                                    headers.setBasicAuth(clientId, clientSecret);
                                    headers.set("X-Correlation-ID", correlationId);
                                    if (traceparent != null)
                                        headers.set("traceparent", traceparent);
                                })
                        .body(tokenRequest)
                        .retrieve()
                        .body(JsonNode.class);
        if (tokenResponse == null
                || !tokenResponse.path("accessToken").isTextual()
                || tokenResponse.path("accessToken").asText().isBlank()) {
            throw new IllegalStateException("Invalid service token response");
        }
        String token = tokenResponse.path("accessToken").asText();

        // 2. Re-delivery always uses the same job ID and the original content snapshot.
        var input = mapper.createObjectNode();
        input.put("subject", request.subject());
        input.put("description", request.description());
        input.put("contentVersion", request.contentVersion());
        // Keep this API request distinct from older manually created jobs with identical text.
        input.put("requestId", request.jobId().toString());
        var jobRequest = mapper.createObjectNode();
        jobRequest.put("jobId", request.jobId().toString());
        jobRequest.put("tenantId", tenantId.toString());
        jobRequest.put("jobType", "ANALYZE_TICKET");
        jobRequest.put("subjectType", "TICKET");
        jobRequest.put("subjectId", request.ticketId().toString());
        jobRequest.put("requestedBy", request.requestedBy().toString());
        jobRequest.put("correlationId", correlationId);
        jobRequest.set("input", input);
        var createdJob =
                orchestrator
                        .post()
                        .uri("/internal/v1/ai-jobs")
                        .headers(
                                headers -> {
                                    headers.setBearerAuth(token);
                                    headers.set("X-Correlation-ID", correlationId);
                                    if (traceparent != null)
                                        headers.set("traceparent", traceparent);
                                })
                        .body(jobRequest)
                        .retrieve()
                        .body(JsonNode.class);
        validateJob(createdJob, tenantId, request);
        if (isTerminal(createdJob)) {
            return;
        }

        // 3. Only acknowledge the queue message after a terminal job has been confirmed.
        var completedJob =
                orchestrator
                        .post()
                        .uri("/internal/v1/ai-jobs/{id}/execute", request.jobId())
                        .headers(
                                headers -> {
                                    headers.setBearerAuth(token);
                                    headers.set("X-Correlation-ID", correlationId);
                                    if (traceparent != null)
                                        headers.set("traceparent", traceparent);
                                })
                        .retrieve()
                        .body(JsonNode.class);
        validateJob(completedJob, tenantId, request);
        if (!isTerminal(completedJob)) {
            throw new IllegalStateException("Job is still running");
        }
    }

    private void validateJob(JsonNode job, UUID tenantId, TicketAnalysisRequestedV1 request) {
        if (job == null
                || !request.jobId().toString().equals(job.path("jobId").asText())
                || !tenantId.toString().equals(job.path("tenantId").asText())
                || !request.ticketId().toString().equals(job.path("subjectId").asText())
                || !request.requestedBy().toString().equals(job.path("requestedBy").asText())
                || !"ANALYZE_TICKET".equals(job.path("jobType").asText())) {
            throw new IllegalStateException("Invalid job response");
        }
    }

    private boolean isTerminal(JsonNode job) {
        String status = job.path("status").asText();
        return "SUCCEEDED".equals(status) || "FAILED".equals(status);
    }
}
