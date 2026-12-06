CREATE TABLE ticket.ticket_ai_analysis (
    job_id uuid PRIMARY KEY,
    tenant_id uuid NOT NULL,
    ticket_id uuid NOT NULL REFERENCES ticket.ticket(id),
    input_content_version bigint CHECK (input_content_version >= 0),
    status varchar(20) NOT NULL CHECK (status IN ('SUCCEEDED', 'FAILED')),
    summary text,
    suggested_category varchar(30),
    suggested_priority varchar(20),
    rationale text,
    prompt_version varchar(100),
    model varchar(100),
    error_code varchar(100),
    payload_hash varchar(64) NOT NULL,
    generated_at timestamptz NOT NULL,
    created_at timestamptz NOT NULL
);
CREATE INDEX ix_analysis_latest ON ticket.ticket_ai_analysis
    (tenant_id, ticket_id, input_content_version DESC NULLS LAST, generated_at DESC, job_id DESC);
CREATE TABLE ticket.processed_event (
    consumer_name varchar(100) NOT NULL,
    event_id uuid NOT NULL,
    processed_at timestamptz NOT NULL,
    PRIMARY KEY (consumer_name, event_id)
);
ALTER TABLE ticket.ticket_audit ALTER COLUMN actor_id DROP NOT NULL;
ALTER TABLE ticket.ticket_audit DROP CONSTRAINT ticket_audit_action_check;
ALTER TABLE ticket.ticket_audit ADD CONSTRAINT ticket_audit_action_check CHECK (action IN (
    'TICKET_CREATED', 'CONTENT_UPDATED', 'PRIORITY_CHANGED', 'CATEGORY_CHANGED',
    'ASSIGNEE_CHANGED', 'STATUS_CHANGED', 'COMMENT_ADDED', 'AI_ANALYSIS_RECEIVED'
));
