-- Integer micro-USD avoids floating-point drift in reservations and Redis mirrors.
CREATE TABLE ai.daily_model_budget (
    tenant_id uuid NOT NULL,
    budget_date date NOT NULL,
    spent_micro_usd bigint NOT NULL DEFAULT 0 CHECK (spent_micro_usd >= 0),
    reserved_micro_usd bigint NOT NULL DEFAULT 0 CHECK (reserved_micro_usd >= 0),
    version bigint NOT NULL DEFAULT 0,
    PRIMARY KEY (tenant_id, budget_date)
);

CREATE TABLE ai.model_usage (
    id uuid PRIMARY KEY,
    tenant_id uuid NOT NULL,
    ai_job_id uuid NOT NULL REFERENCES ai.ai_job(id),
    request_id varchar(100) NOT NULL,
    attempt_number integer NOT NULL CHECK (attempt_number BETWEEN 1 AND 3),
    provider varchar(50) NOT NULL,
    model varchar(100) NOT NULL,
    budget_date date NOT NULL,
    reserved_micro_usd bigint NOT NULL CHECK (reserved_micro_usd >= 0),
    charged_micro_usd bigint NOT NULL DEFAULT 0 CHECK (charged_micro_usd >= 0),
    input_tokens integer NOT NULL DEFAULT 0 CHECK (input_tokens >= 0),
    output_tokens integer NOT NULL DEFAULT 0 CHECK (output_tokens >= 0),
    cached_input_tokens integer NOT NULL DEFAULT 0 CHECK (cached_input_tokens BETWEEN 0 AND input_tokens),
    usage_estimated boolean NOT NULL DEFAULT true,
    cost_unknown boolean NOT NULL DEFAULT true,
    provider_called boolean NOT NULL DEFAULT false,
    latency_ms bigint NOT NULL DEFAULT 0 CHECK (latency_ms >= 0),
    status varchar(30) NOT NULL CHECK (status IN ('RESERVED', 'SUCCEEDED', 'FAILED', 'TIMED_OUT', 'NOT_SENT')),
    error_code varchar(100),
    created_at timestamptz NOT NULL,
    completed_at timestamptz,
    UNIQUE (tenant_id, ai_job_id, request_id, attempt_number)
);
CREATE INDEX ix_model_usage_job ON ai.model_usage (tenant_id, ai_job_id);
CREATE INDEX ix_model_usage_reserved ON ai.model_usage (created_at) WHERE status = 'RESERVED';

ALTER TABLE ai.ai_job
    ADD COLUMN provider_attempt_count integer NOT NULL DEFAULT 0,
    ADD COLUMN input_tokens bigint NOT NULL DEFAULT 0,
    ADD COLUMN output_tokens bigint NOT NULL DEFAULT 0,
    ADD COLUMN cached_input_tokens bigint NOT NULL DEFAULT 0,
    ADD COLUMN estimated_cost_usd numeric(18,6) NOT NULL DEFAULT 0,
    ADD COLUMN usage_estimated boolean NOT NULL DEFAULT false;
