package com.portfolio.worker.infrastructure;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.portfolio.worker.application.AnalysisJobClient;
import com.rabbitmq.client.Channel;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;

class AnalysisMessageAcknowledgmentTest {
    @Test
    @DisplayName("A malformed event is acknowledged only after its DLQ copy is confirmed")
    void confirmsDeadLetterCopyBeforeAcknowledgingOriginal() throws Exception {
        // Given
        var jobs = mock(AnalysisJobClient.class);
        var rabbit = mock(RabbitTemplate.class);
        var channel = mock(Channel.class);
        var consumer = new AnalysisRequestConsumer(jobs, rabbit, new ObjectMapper(), 1);
        var malformed = malformedMessage();
        doAnswer(
                        invocation -> {
                            CorrelationData confirmation = invocation.getArgument(3);
                            confirmation
                                    .getFuture()
                                    .complete(new CorrelationData.Confirm(true, null));
                            return null;
                        })
                .when(rabbit)
                .send(anyString(), anyString(), any(Message.class), any(CorrelationData.class));

        // When
        consumer.receive(malformed, channel);

        // Then
        var deliveryOrder = inOrder(rabbit, channel);
        deliveryOrder
                .verify(rabbit)
                .send(anyString(), anyString(), any(Message.class), any(CorrelationData.class));
        deliveryOrder.verify(channel).basicAck(42, false);
        verify(channel, never()).basicNack(42, false, true);
    }

    @Test
    @DisplayName("A broker publish failure requeues the original instead of losing the event")
    void brokerPublishFailureRequeuesOriginalMessage() throws Exception {
        // Given
        var jobs = mock(AnalysisJobClient.class);
        var rabbit = mock(RabbitTemplate.class);
        var channel = mock(Channel.class);
        var consumer = new AnalysisRequestConsumer(jobs, rabbit, new ObjectMapper(), 1);
        var malformed = malformedMessage();
        doThrow(new IllegalStateException("Broker unavailable"))
                .when(rabbit)
                .send(anyString(), anyString(), any(Message.class), any(CorrelationData.class));

        // When
        assertThatThrownBy(() -> consumer.receive(malformed, channel))
                .isInstanceOf(IllegalStateException.class);

        // Then
        verify(channel).basicNack(42, false, true);
        verify(channel, never()).basicAck(42, false);
    }

    @Test
    @DisplayName("A negative broker confirmation keeps the original message available for retry")
    void negativeConfirmationDoesNotAcknowledgeOriginal() throws Exception {
        // Given
        var jobs = mock(AnalysisJobClient.class);
        var rabbit = mock(RabbitTemplate.class);
        var channel = mock(Channel.class);
        var consumer = new AnalysisRequestConsumer(jobs, rabbit, new ObjectMapper(), 1);
        var malformed = malformedMessage();
        doAnswer(
                        invocation -> {
                            CorrelationData confirmation = invocation.getArgument(3);
                            confirmation
                                    .getFuture()
                                    .complete(new CorrelationData.Confirm(false, "Rejected"));
                            return null;
                        })
                .when(rabbit)
                .send(anyString(), anyString(), any(Message.class), any(CorrelationData.class));

        // When
        assertThatThrownBy(() -> consumer.receive(malformed, channel))
                .isInstanceOf(IllegalStateException.class);

        // Then
        verify(channel).basicNack(42, false, true);
        verify(channel, never()).basicAck(42, false);
    }

    private Message malformedMessage() {
        var properties = new MessageProperties();
        properties.setDeliveryTag(42);
        return new Message("{broken".getBytes(StandardCharsets.UTF_8), properties);
    }
}
