package com.portfolio.ai.infrastructure.persistence;

import com.portfolio.ai.application.LanguageModelPort.GenerationResult;
import com.portfolio.ai.application.ModelProviderException;
import com.portfolio.ai.domain.AiJob;
import com.portfolio.ai.infrastructure.config.ModelProviderProperties;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Durable accounting lives here; no prompt, ticket body, key or provider output is stored. */
@Service
public class ModelUsageService {
    // A delayed writer must not replace a newer budget snapshot in Redis.
    private static final DefaultRedisScript<Long> UPDATE_MIRROR =
            new DefaultRedisScript<>(
                    """
            local previous = tonumber(redis.call('HGET', KEYS[1], 'version') or '-1')
            local incoming = tonumber(ARGV[1])
            if incoming >= previous then
                redis.call('HSET', KEYS[1], 'version', ARGV[1], 'used', ARGV[2])
                redis.call('EXPIRE', KEYS[1], 172800)
            end
            return 1
            """,
                    Long.class);
    private final JdbcTemplate database;
    private final StringRedisTemplate redis;
    private final ModelProviderProperties settings;
    private final Clock clock;
    private final TransactionTemplate transaction;

    public ModelUsageService(
            JdbcTemplate database,
            StringRedisTemplate redis,
            ModelProviderProperties settings,
            Clock clock,
            PlatformTransactionManager transactions) {
        this.database = database;
        this.redis = redis;
        this.settings = settings;
        this.clock = clock;
        transaction = new TransactionTemplate(transactions);
    }

    public Reservation reserve(AiJob job, String requestId, int attempt, int inputTokenBound) {
        LocalDate day = clock.instant().atZone(ZoneOffset.UTC).toLocalDate();
        long maximumCost = cost(inputTokenBound, settings.getMaxOutputTokens(), 0);
        long dailyLimit = settings.getDailyBudgetUsd().movePointRight(6).longValueExact();
        if (settings.isBudgetEnabled()) {
            checkRedis(job.getTenantId(), day, dailyLimit);
        } else {
            // Only fake mode may explicitly disable admission checks, for isolated development.
            dailyLimit = Long.MAX_VALUE;
        }
        long selectedLimit = dailyLimit;
        Reservation reservation;
        try {
            reservation =
                    transaction.execute(
                            status ->
                                    reserveInDatabase(
                                            job,
                                            day,
                                            requestId,
                                            attempt,
                                            maximumCost,
                                            selectedLimit));
        } catch (ModelProviderException rejected) {
            throw rejected;
        } catch (RuntimeException unavailable) {
            throw ModelProviderException.blocked("AI_BUDGET_UNAVAILABLE");
        }
        if (settings.isBudgetEnabled()) {
            try {
                updateMirror(reservation.snapshot());
            } catch (RuntimeException unavailable) {
                // Nothing was sent. Release the DB reservation before reporting a safe failure.
                transaction.execute(
                        status ->
                                settleInDatabase(
                                        reservation,
                                        "NOT_SENT",
                                        null,
                                        "AI_BUDGET_UNAVAILABLE",
                                        false,
                                        false,
                                        0));
                throw ModelProviderException.blocked("AI_BUDGET_UNAVAILABLE");
            }
        }
        return reservation;
    }

    private Reservation reserveInDatabase(
            AiJob job,
            LocalDate day,
            String requestId,
            int attempt,
            long maximumCost,
            long dailyLimit) {
        database.update(
                """
                INSERT INTO ai.daily_model_budget(tenant_id, budget_date) VALUES (?, ?)
                ON CONFLICT DO NOTHING
                """,
                job.getTenantId(),
                day);
        List<BudgetSnapshot> budgets =
                database.query(
                        """
                UPDATE ai.daily_model_budget
                SET reserved_micro_usd = reserved_micro_usd + ?, version = version + 1
                WHERE tenant_id = ? AND budget_date = ?
                  AND spent_micro_usd + reserved_micro_usd + ? <= ?
                RETURNING spent_micro_usd + reserved_micro_usd AS used, version
                """,
                        (row, rowNumber) ->
                                new BudgetSnapshot(
                                        job.getTenantId(),
                                        day,
                                        row.getLong("used"),
                                        row.getLong("version")),
                        maximumCost,
                        job.getTenantId(),
                        day,
                        maximumCost,
                        dailyLimit);
        if (budgets.isEmpty()) {
            throw ModelProviderException.blocked("BUDGET_EXCEEDED");
        }
        UUID usageId = UUID.randomUUID();
        database.update(
                """
                INSERT INTO ai.model_usage(id, tenant_id, ai_job_id, request_id, attempt_number,
                    provider, model, budget_date, reserved_micro_usd, status, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 'RESERVED', ?)
                """,
                usageId,
                job.getTenantId(),
                job.getId(),
                requestId,
                attempt,
                settings.getProvider(),
                job.getModel(),
                day,
                maximumCost,
                java.sql.Timestamp.from(clock.instant()));
        return new Reservation(usageId, job.getTenantId(), day, maximumCost, budgets.getFirst());
    }

    public void settle(
            Reservation reservation,
            String status,
            GenerationResult result,
            String errorCode,
            boolean costUnknown,
            boolean providerCalled,
            long latencyMs) {
        BudgetSnapshot snapshot =
                transaction.execute(
                        transactionStatus ->
                                settleInDatabase(
                                        reservation,
                                        status,
                                        result,
                                        errorCode,
                                        costUnknown,
                                        providerCalled,
                                        latencyMs));
        if (snapshot != null && settings.isBudgetEnabled()) {
            try {
                updateMirror(snapshot);
            } catch (RuntimeException unavailable) {
                // The durable ledger has committed. The next admission refreshes this mirror.
                // Never repeat a provider call just because a cache update failed.
            }
        }
    }

    private BudgetSnapshot settleInDatabase(
            Reservation reservation,
            String status,
            GenerationResult result,
            String errorCode,
            boolean costUnknown,
            boolean providerCalled,
            long latencyMs) {
        int inputTokens = 0;
        int outputTokens = 0;
        int cachedTokens = 0;
        boolean estimated = true;
        long chargedCost = 0;
        if (costUnknown) {
            // Timeouts/unknown outcomes may still be billed. Do not refund optimistically.
            chargedCost = reservation.maximumCost();
        } else if (result != null) {
            inputTokens = result.inputTokens();
            outputTokens = result.outputTokens();
            cachedTokens = result.cachedInputTokens();
            estimated = result.usageEstimated();
            chargedCost = cost(inputTokens, outputTokens, cachedTokens);
        }
        if (chargedCost > reservation.maximumCost()) {
            throw new IllegalStateException("Provider usage exceeded the reserved limit");
        }
        int changed =
                database.update(
                        """
                UPDATE ai.model_usage SET status = ?, charged_micro_usd = ?, input_tokens = ?,
                    output_tokens = ?, cached_input_tokens = ?, usage_estimated = ?, cost_unknown = ?,
                    provider_called = ?, latency_ms = ?, error_code = ?, completed_at = ?
                WHERE id = ? AND tenant_id = ? AND status = 'RESERVED'
                """,
                        status,
                        chargedCost,
                        inputTokens,
                        outputTokens,
                        cachedTokens,
                        estimated,
                        costUnknown,
                        providerCalled,
                        latencyMs,
                        errorCode,
                        java.sql.Timestamp.from(clock.instant()),
                        reservation.id(),
                        reservation.tenantId());
        if (changed == 0) {
            return null;
        }
        List<BudgetSnapshot> snapshots =
                database.query(
                        """
                UPDATE ai.daily_model_budget SET reserved_micro_usd = reserved_micro_usd - ?,
                    spent_micro_usd = spent_micro_usd + ?, version = version + 1
                WHERE tenant_id = ? AND budget_date = ?
                RETURNING spent_micro_usd + reserved_micro_usd AS used, version
                """,
                        (row, rowNumber) ->
                                new BudgetSnapshot(
                                        reservation.tenantId(),
                                        reservation.day(),
                                        row.getLong("used"),
                                        row.getLong("version")),
                        reservation.maximumCost(),
                        chargedCost,
                        reservation.tenantId(),
                        reservation.day());
        return snapshots.getFirst();
    }

    private void checkRedis(UUID tenantId, LocalDate day, long limit) {
        if (limit <= 0) {
            throw ModelProviderException.blocked("BUDGET_EXCEEDED");
        }
        try {
            Object cachedUsage = redis.opsForHash().get(key(tenantId, day), "used");
            if (cachedUsage != null && Long.parseLong(cachedUsage.toString()) >= limit) {
                BudgetSnapshot current = loadBudget(tenantId, day);
                updateMirror(current);
                if (current.used() >= limit) {
                    throw ModelProviderException.blocked("BUDGET_EXCEEDED");
                }
            }
        } catch (ModelProviderException rejected) {
            throw rejected;
        } catch (RuntimeException unavailable) {
            throw ModelProviderException.blocked("AI_BUDGET_UNAVAILABLE");
        }
    }

    public BudgetSnapshot reconcile(UUID tenantId, LocalDate day) {
        BudgetSnapshot current = loadBudget(tenantId, day);
        updateMirror(current);
        return current;
    }

    private BudgetSnapshot loadBudget(UUID tenantId, LocalDate day) {
        List<BudgetSnapshot> snapshots =
                database.query(
                        """
                SELECT spent_micro_usd + reserved_micro_usd AS used, version
                FROM ai.daily_model_budget WHERE tenant_id = ? AND budget_date = ?
                """,
                        (row, rowNumber) ->
                                new BudgetSnapshot(
                                        tenantId, day, row.getLong("used"), row.getLong("version")),
                        tenantId,
                        day);
        if (snapshots.isEmpty()) {
            return new BudgetSnapshot(tenantId, day, 0, 0);
        }
        return snapshots.getFirst();
    }

    private void updateMirror(BudgetSnapshot snapshot) {
        redis.execute(
                UPDATE_MIRROR,
                List.of(key(snapshot.tenantId(), snapshot.day())),
                Long.toString(snapshot.version()),
                Long.toString(snapshot.used()));
    }

    private String key(UUID tenantId, LocalDate day) {
        return "ai:model-budget:{" + tenantId + ":" + day + "}";
    }

    public long cost(int inputTokens, int outputTokens, int cachedTokens) {
        BigDecimal inputCost =
                settings.getInputUsdPerMillion()
                        .multiply(BigDecimal.valueOf(inputTokens - cachedTokens));
        BigDecimal cachedCost =
                settings.getCachedInputUsdPerMillion().multiply(BigDecimal.valueOf(cachedTokens));
        BigDecimal outputCost =
                settings.getOutputUsdPerMillion().multiply(BigDecimal.valueOf(outputTokens));
        return inputCost
                .add(cachedCost)
                .add(outputCost)
                .setScale(0, RoundingMode.CEILING)
                .longValueExact();
    }

    public void recordJobTotals(AiJob job, int logicalCalls) {
        database.query(
                """
                SELECT count(*) FILTER (WHERE provider_called) AS attempts,
                    COALESCE(sum(input_tokens), 0) AS input_tokens,
                    COALESCE(sum(output_tokens), 0) AS output_tokens,
                    COALESCE(sum(cached_input_tokens), 0) AS cached_tokens,
                    COALESCE(sum(latency_ms), 0) AS latency,
                    COALESCE(sum(CASE WHEN status = 'RESERVED'
                        THEN reserved_micro_usd ELSE charged_micro_usd END), 0) AS charged,
                    COALESCE(bool_or(usage_estimated OR cost_unknown OR status = 'RESERVED'), false) AS estimated
                FROM ai.model_usage WHERE tenant_id = ? AND ai_job_id = ?
                """,
                row -> {
                    job.recordModelUsage(logicalCalls, row.getLong("latency"));
                    BigDecimal dollars = BigDecimal.valueOf(row.getLong("charged"), 6);
                    job.recordProviderUsage(
                            row.getInt("attempts"),
                            row.getLong("input_tokens"),
                            row.getLong("output_tokens"),
                            row.getLong("cached_tokens"),
                            dollars,
                            row.getBoolean("estimated"));
                },
                job.getTenantId(),
                job.getId());
    }

    public record BudgetSnapshot(UUID tenantId, LocalDate day, long used, long version) {}

    public record Reservation(
            UUID id, UUID tenantId, LocalDate day, long maximumCost, BudgetSnapshot snapshot) {}
}
