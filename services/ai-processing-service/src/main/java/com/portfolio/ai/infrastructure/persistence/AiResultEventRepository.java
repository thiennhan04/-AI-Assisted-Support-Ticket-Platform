package com.portfolio.ai.infrastructure.persistence;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.data.jpa.repository.*;
import org.springframework.data.repository.query.Param;

public interface AiResultEventRepository extends JpaRepository<AiResultEvent, UUID> {
    @Query(
            value =
                    """
            WITH candidate AS (
                SELECT id FROM ai.outbox_event
                WHERE (status = 'PENDING' AND next_attempt_at <= :now)
                   OR (status = 'PUBLISHING' AND lease_until <= :now)
                ORDER BY created_at LIMIT 1 FOR UPDATE SKIP LOCKED
            )
            UPDATE ai.outbox_event e SET status = 'PUBLISHING', lease_token = :token,
                lease_until = :until, attempt_count = attempt_count + 1
            FROM candidate WHERE e.id = candidate.id RETURNING e.*
            """,
            nativeQuery = true)
    List<AiResultEvent> claim(
            @Param("now") Instant now, @Param("until") Instant until, @Param("token") UUID token);

    @Modifying
    @Query(
            "update AiResultEvent e set e.status = 'PUBLISHED', e.publishedAt = :now where e.id = :id and e.leaseToken = :token and e.status = 'PUBLISHING'")
    int markPublished(@Param("id") UUID id, @Param("token") UUID token, @Param("now") Instant now);

    @Modifying
    @Query(
            "update AiResultEvent e set e.status = 'PENDING', e.nextAttemptAt = :next where e.id = :id and e.leaseToken = :token and e.status = 'PUBLISHING'")
    int retryLater(@Param("id") UUID id, @Param("token") UUID token, @Param("next") Instant next);
}
