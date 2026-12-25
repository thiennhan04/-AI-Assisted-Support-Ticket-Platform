package com.portfolio.worker.infrastructure;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.portfolio.contracts.TicketAnalysisRequestedV1;
import com.portfolio.worker.application.AnalysisJobClient;
import com.rabbitmq.client.Channel;
import java.util.ArrayList;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.Declarable;
import org.springframework.amqp.core.Declarables;
import org.springframework.amqp.core.DirectExchange;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageBuilder;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.core.TopicExchange;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.client.RestClientResponseException;

@Configuration
@ConditionalOnProperty(name = "worker.analysis.enabled", havingValue = "true")
public class AnalysisRequestConsumer {
    private static final Logger LOGGER = LoggerFactory.getLogger(AnalysisRequestConsumer.class);
    private static final String QUEUE = "ai.ticket-analysis.q";
    private static final String RETRY_EXCHANGE = "ai.ticket-analysis.retry.x";
    private static final long[] RETRY_DELAYS_MS = {10000, 60000, 300000, 1800000};
    private final AnalysisJobClient jobs;
    private final RabbitTemplate rabbit;
    private final ObjectMapper mapper;
    private final double retryDelayMultiplier;

    public AnalysisRequestConsumer(
            AnalysisJobClient jobs,
            RabbitTemplate rabbit,
            ObjectMapper mapper,
            @Value("${worker.analysis.retry-delay-multiplier:1}") double retryDelayMultiplier) {
        this.jobs = jobs;
        this.rabbit = rabbit;
        this.mapper =
                mapper.copy()
                        .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                        .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
        if (!Double.isFinite(retryDelayMultiplier)
                || retryDelayMultiplier <= 0
                || retryDelayMultiplier > 1000) {
            throw new IllegalArgumentException("Retry delay multiplier must be positive");
        }
        this.retryDelayMultiplier = retryDelayMultiplier;
    }

    @Bean
    Declarables analysisRequestQueues() {
        var declarations = new ArrayList<Declarable>();
        var domainExchange = new TopicExchange("platform.domain.x", true, false);
        var retryExchange = new DirectExchange(RETRY_EXCHANGE, true, false);
        var queue = QueueBuilder.durable(QUEUE).quorum().build();
        var deadQueue = QueueBuilder.durable("ai.ticket-analysis.dlq").quorum().build();
        declarations.add(domainExchange);
        declarations.add(retryExchange);
        declarations.add(queue);
        declarations.add(deadQueue);
        declarations.add(
                BindingBuilder.bind(queue)
                        .to(domainExchange)
                        .with(TicketAnalysisRequestedV1.EVENT_TYPE));
        for (int attempt = 1; attempt <= RETRY_DELAYS_MS.length; attempt++) {
            long delay = Math.max(1, (long) (RETRY_DELAYS_MS[attempt - 1] * retryDelayMultiplier));
            var retryQueue =
                    QueueBuilder.durable(QUEUE + ".retry." + attempt)
                            .quorum()
                            .withArgument("x-dead-letter-strategy", "at-least-once")
                            .withArgument("x-overflow", "reject-publish")
                            .ttl((int) delay)
                            .deadLetterExchange("platform.domain.x")
                            .deadLetterRoutingKey(TicketAnalysisRequestedV1.EVENT_TYPE)
                            .build();
            declarations.add(retryQueue);
            declarations.add(
                    BindingBuilder.bind(retryQueue)
                            .to(retryExchange)
                            .with(Integer.toString(attempt)));
        }
        return new Declarables(declarations);
    }

    @RabbitListener(queues = QUEUE, ackMode = "MANUAL")
    public void receive(Message message, Channel channel) throws Exception {
        String errorCode;
        boolean retryable;
        try {
            var request = parse(message);
            jobs.execute(
                    request.tenantId(),
                    request.data(),
                    request.correlationId(),
                    request.traceparent());
            channel.basicAck(message.getMessageProperties().getDeliveryTag(), false);
            return;
        } catch (InvalidRequestException invalidRequest) {
            errorCode = "INVALID_ANALYSIS_REQUEST";
            retryable = false;
        } catch (RestClientResponseException remoteFailure) {
            int status = remoteFailure.getStatusCode().value();
            retryable = status == 408 || status == 429 || status >= 500;
            errorCode = "REMOTE_HTTP_" + status;
        } catch (Exception temporaryFailure) {
            errorCode = "ANALYSIS_DELIVERY_UNAVAILABLE";
            retryable = true;
        }

        int attempt = readAttempt(message);
        boolean retry = retryable && attempt < RETRY_DELAYS_MS.length;
        Object firstOccurredAt = message.getMessageProperties().getHeaders().get("firstOccurredAt");
        if (firstOccurredAt == null) {
            firstOccurredAt = java.time.Instant.now().toString();
        }
        var outgoing =
                MessageBuilder.fromClonedMessage(message)
                        .setDeliveryMode(MessageDeliveryMode.PERSISTENT)
                        .setHeader("attempt", attempt + 1)
                        .setHeader("firstOccurredAt", firstOccurredAt)
                        .setHeader("lastErrorCode", errorCode)
                        .build();
        // Confirm the hand-off before acknowledging the original. A crash may duplicate, not lose
        // it.
        try {
            if (retry) {
                publishConfirmed(RETRY_EXCHANGE, Integer.toString(attempt + 1), outgoing);
            } else {
                publishConfirmed("", "ai.ticket-analysis.dlq", outgoing);
            }
        } catch (Exception publishFailure) {
            channel.basicNack(message.getMessageProperties().getDeliveryTag(), false, true);
            throw publishFailure;
        }
        LOGGER.warn(
                "event=analysis_request_delivery_failed messageId={} attempt={} errorCode={} retry={}",
                message.getMessageProperties().getMessageId(),
                attempt,
                errorCode,
                retry);
        channel.basicAck(message.getMessageProperties().getDeliveryTag(), false);
    }

    private Request parse(Message message) {
        try {
            if (message.getBody().length > 131072) throw new IllegalArgumentException();
            var envelope = mapper.readTree(message.getBody());
            if (envelope == null
                    || !envelope.isObject()
                    || !"ticket-service".equals(envelope.path("producer").asText())
                    || !TicketAnalysisRequestedV1.EVENT_TYPE.equals(
                            envelope.path("eventType").asText())
                    || !envelope.path("schemaVersion").isInt()
                    || envelope.path("schemaVersion").intValue() != 1) {
                throw new IllegalArgumentException();
            }
            var eventId = UUID.fromString(envelope.path("eventId").asText());
            var tenantId = UUID.fromString(envelope.path("tenantId").asText());
            var ticketId = UUID.fromString(envelope.path("subjectId").asText());
            var payload = envelope.path("data");
            if (!payload.path("subject").isTextual()
                    || !payload.path("description").isTextual()
                    || !payload.path("contentVersion").isIntegralNumber()
                    || !payload.path("contentVersion").canConvertToLong()) {
                throw new IllegalArgumentException();
            }
            var data = mapper.treeToValue(payload, TicketAnalysisRequestedV1.class);
            if (!eventId.equals(data.jobId()) || !ticketId.equals(data.ticketId())) {
                throw new IllegalArgumentException();
            }
            String correlation = envelope.path("correlationId").asText();
            if (!correlation.matches("[A-Za-z0-9._:-]{1,128}"))
                throw new IllegalArgumentException();
            Object traceHeader = message.getMessageProperties().getHeaders().get("traceparent");
            String trace = null;
            if (traceHeader instanceof String text
                    && text.matches("[0-9a-f]{2}-[0-9a-f]{32}-[0-9a-f]{16}-[0-9a-f]{2}")) {
                trace = text;
            }
            return new Request(tenantId, data, correlation, trace);
        } catch (Exception invalidEvent) {
            throw new InvalidRequestException();
        }
    }

    private int readAttempt(Message message) {
        Object value = message.getMessageProperties().getHeaders().get("attempt");
        if (value instanceof Number number) {
            return Math.max(0, Math.min(RETRY_DELAYS_MS.length, number.intValue()));
        }
        return 0;
    }

    private void publishConfirmed(String exchange, String routingKey, Message message)
            throws Exception {
        var confirmation = new CorrelationData(UUID.randomUUID().toString());
        rabbit.send(exchange, routingKey, message, confirmation);
        var result = confirmation.getFuture().get(5, TimeUnit.SECONDS);
        if (!result.isAck() || confirmation.getReturned() != null) {
            throw new IllegalStateException("Analysis request could not be routed");
        }
    }

    private record Request(
            UUID tenantId,
            TicketAnalysisRequestedV1 data,
            String correlationId,
            String traceparent) {}

    private static class InvalidRequestException extends RuntimeException {
        private static final long serialVersionUID = 1L;
    }
}
