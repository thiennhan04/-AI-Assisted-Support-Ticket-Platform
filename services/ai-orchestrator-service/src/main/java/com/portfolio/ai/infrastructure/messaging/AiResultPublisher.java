package com.portfolio.ai.infrastructure.messaging;

import com.portfolio.ai.infrastructure.persistence.AiResultEventRepository;
import java.time.Clock;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.springframework.amqp.core.*;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.*;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Configuration
@EnableScheduling
@ConditionalOnProperty(name = "ai.results.enabled", havingValue = "true")
public class AiResultPublisher {
    private static final org.slf4j.Logger log =
            org.slf4j.LoggerFactory.getLogger(AiResultPublisher.class);
    private final AiResultEventRepository events;
    private final RabbitTemplate rabbit;
    private final Clock clock;
    private final TransactionTemplate transaction;

    public AiResultPublisher(
            AiResultEventRepository events,
            RabbitTemplate rabbit,
            Clock clock,
            PlatformTransactionManager transactions) {
        this.events = events;
        this.rabbit = rabbit;
        this.clock = clock;
        this.transaction = new TransactionTemplate(transactions);
    }

    @Bean
    TopicExchange aiDomainExchange() {
        return new TopicExchange("platform.domain.x", true, false);
    }

    @Scheduled(fixedDelayString = "${ai.results.poll-ms:1000}")
    public void publishNext() {
        var now = clock.instant();
        var token = UUID.randomUUID();
        var claimed = transaction.execute(status -> events.claim(now, now.plusSeconds(30), token));
        if (claimed.isEmpty()) return;
        var event = claimed.getFirst();
        try {
            var correlation = new CorrelationData(event.getId().toString());
            rabbit.convertAndSend(
                    "platform.domain.x",
                    event.getEventType(),
                    event.getPayload().toString(),
                    message -> {
                        message.getMessageProperties()
                                .setContentType(MessageProperties.CONTENT_TYPE_JSON);
                        message.getMessageProperties()
                                .setDeliveryMode(MessageDeliveryMode.PERSISTENT);
                        message.getMessageProperties().setMessageId(event.getId().toString());
                        message.getMessageProperties().setType(event.getEventType());
                        return message;
                    },
                    correlation);
            var confirmation = correlation.getFuture().get(5, TimeUnit.SECONDS);
            if (!confirmation.isAck() || correlation.getReturned() != null)
                throw new IllegalStateException("Result event was not routed");
            transaction.executeWithoutResult(
                    status -> events.markPublished(event.getId(), token, clock.instant()));
        } catch (Exception failure) {
            log.warn(
                    "event=ai_result_delivery_retry eventId={} eventType={}",
                    event.getId(),
                    event.getEventType());
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            transaction.executeWithoutResult(
                    status ->
                            events.retryLater(
                                    event.getId(), token, clock.instant().plusSeconds(10)));
        }
    }
}
