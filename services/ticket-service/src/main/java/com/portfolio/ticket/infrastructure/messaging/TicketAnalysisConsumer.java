package com.portfolio.ticket.infrastructure.messaging;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.portfolio.contracts.*;
import com.portfolio.ticket.application.TicketAnalysisService;
import java.util.UUID;
import org.springframework.amqp.AmqpRejectAndDontRequeueException;
import org.springframework.amqp.core.*;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
@ConditionalOnProperty(name = "ticket.ai-analysis.enabled", havingValue = "true")
public class TicketAnalysisConsumer {
    private static final String RESULT_PRODUCER = "ai-processing-service";
    // Drain events already persisted before the service rename. Remove after the backlog is empty.
    private static final String LEGACY_RESULT_PRODUCER = "ai-orchestrator-service";
    private final TicketAnalysisService service;
    private final ObjectMapper mapper;

    public TicketAnalysisConsumer(TicketAnalysisService service, ObjectMapper mapper) {
        this.service = service;
        this.mapper =
                mapper.copy()
                        .disable(
                                com.fasterxml.jackson.databind.DeserializationFeature
                                        .FAIL_ON_UNKNOWN_PROPERTIES);
    }

    @Bean
    Declarables ticketAnalysisQueues() {
        var exchange = new TopicExchange("platform.domain.x", true, false);
        var deadExchange = new DirectExchange("ticket.ai-analysis.dlx", true, false);
        var queue =
                QueueBuilder.durable("ticket.ai-analysis.q")
                        .deadLetterExchange("ticket.ai-analysis.dlx")
                        .deadLetterRoutingKey("failed")
                        .build();
        var deadQueue = QueueBuilder.durable("ticket.ai-analysis.dlq").build();
        return new Declarables(
                exchange,
                deadExchange,
                queue,
                deadQueue,
                BindingBuilder.bind(queue).to(exchange).with(AiAnalysisCompletedV1.EVENT_TYPE),
                BindingBuilder.bind(queue).to(exchange).with(AiJobFailedV1.ANALYSIS_EVENT_TYPE),
                BindingBuilder.bind(deadQueue).to(deadExchange).with("failed"));
    }

    @RabbitListener(queues = "ticket.ai-analysis.q")
    public void receive(Message message) {
        try {
            if (message.getBody().length > 65536)
                throw new IllegalArgumentException("Event exceeds size limit");
            var envelope = mapper.readTree(message.getBody());
            String producer = envelope.path("producer").asText();
            boolean knownProducer =
                    RESULT_PRODUCER.equals(producer) || LEGACY_RESULT_PRODUCER.equals(producer);
            if (!knownProducer
                    || !envelope.path("schemaVersion").isInt()
                    || envelope.path("schemaVersion").intValue() != 1)
                throw new IllegalArgumentException("Unsupported result envelope");
            var eventId = UUID.fromString(envelope.path("eventId").asText());
            var tenantId = UUID.fromString(envelope.path("tenantId").asText());
            var ticketId = UUID.fromString(envelope.path("subjectId").asText());
            var type = envelope.path("eventType").asText();
            var data = envelope.get("data");
            if (AiAnalysisCompletedV1.EVENT_TYPE.equals(type)) {
                var result = mapper.treeToValue(data, AiAnalysisCompletedV1.class);
                service.receiveCompleted(eventId, tenantId, ticketId, result);
            } else if (AiJobFailedV1.ANALYSIS_EVENT_TYPE.equals(type)) {
                var result = mapper.treeToValue(data, AiJobFailedV1.class);
                service.receiveFailed(eventId, tenantId, ticketId, result);
            } else throw new IllegalArgumentException("Unsupported result type");
        } catch (java.io.IOException | IllegalArgumentException invalidEvent) {
            throw new AmqpRejectAndDontRequeueException("Invalid AI result event");
        }
    }
}
