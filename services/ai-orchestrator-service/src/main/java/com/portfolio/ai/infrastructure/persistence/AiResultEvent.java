package com.portfolio.ai.infrastructure.persistence;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.persistence.*;
import java.time.Instant;
import java.util.UUID;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

@Entity
@Table(name = "outbox_event", schema = "ai")
public class AiResultEvent {
    @Id private UUID id;
    private UUID jobId;
    private UUID tenantId;
    private String eventType;

    @JdbcTypeCode(SqlTypes.JSON)
    private JsonNode payload;

    private String status;
    private int attemptCount;
    private Instant nextAttemptAt;
    private UUID leaseToken;
    private Instant leaseUntil;
    private Instant publishedAt;
    private Instant createdAt;

    protected AiResultEvent() {}

    public static AiResultEvent pending(
            UUID eventId,
            UUID jobId,
            UUID tenantId,
            String eventType,
            JsonNode payload,
            Instant now) {
        var event = new AiResultEvent();
        event.id = eventId;
        event.jobId = jobId;
        event.tenantId = tenantId;
        event.eventType = eventType;
        event.payload = payload.deepCopy();
        event.status = "PENDING";
        event.createdAt = now;
        event.nextAttemptAt = now;
        return event;
    }

    public UUID getId() {
        return id;
    }

    public String getEventType() {
        return eventType;
    }

    public JsonNode getPayload() {
        return payload.deepCopy();
    }

    public String getStatus() {
        return status;
    }

    public int getAttemptCount() {
        return attemptCount;
    }

    public Instant getNextAttemptAt() {
        return nextAttemptAt;
    }
}
