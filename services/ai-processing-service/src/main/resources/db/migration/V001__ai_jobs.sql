CREATE SCHEMA IF NOT EXISTS ai;

CREATE TABLE ai.ai_job (
    id uuid PRIMARY KEY,
    tenant_id uuid NOT NULL,
    job_type varchar(40) NOT NULL CHECK (job_type IN ('ANALYZE_TICKET', 'DRAFT_REPLY')),
    subject_type varchar(40) NOT NULL CHECK (subject_type = 'TICKET'),
    subject_id uuid NOT NULL,
    input_hash varchar(64) NOT NULL CHECK (input_hash ~ '^[0-9a-f]{64}$'),
    input_payload jsonb NOT NULL CHECK (jsonb_typeof(input_payload) = 'object'),
    requested_by uuid NOT NULL,
    correlation_id varchar(128) NOT NULL,
    status varchar(30) NOT NULL CHECK (status IN ('QUEUED', 'RUNNING', 'SUCCEEDED', 'FAILED')),
    attempt_count integer NOT NULL DEFAULT 0 CHECK (attempt_count >= 0),
    output_payload jsonb,
    error_code varchar(100),
    started_at timestamptz,
    completed_at timestamptz,
    created_at timestamptz NOT NULL,
    CONSTRAINT uq_ai_job_input UNIQUE (tenant_id, job_type, subject_id, input_hash),
    CONSTRAINT ck_ai_job_state CHECK (
        (status = 'QUEUED' AND attempt_count = 0 AND started_at IS NULL AND completed_at IS NULL AND output_payload IS NULL AND error_code IS NULL)
        OR (status = 'RUNNING' AND attempt_count > 0 AND started_at IS NOT NULL AND completed_at IS NULL AND output_payload IS NULL AND error_code IS NULL)
        OR (status = 'SUCCEEDED' AND attempt_count > 0 AND started_at IS NOT NULL AND completed_at IS NOT NULL AND output_payload IS NOT NULL AND error_code IS NULL)
        OR (status = 'FAILED' AND attempt_count > 0 AND started_at IS NOT NULL AND completed_at IS NOT NULL AND output_payload IS NULL AND error_code IS NOT NULL)
    )
);

CREATE INDEX ix_ai_job_status ON ai.ai_job (status, created_at);
CREATE INDEX ix_ai_job_tenant ON ai.ai_job (tenant_id, created_at);
