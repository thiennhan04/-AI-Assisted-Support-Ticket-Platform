CREATE TABLE ticket.ticket_analysis_request (
    job_id uuid PRIMARY KEY,
    tenant_id uuid NOT NULL,
    ticket_id uuid NOT NULL REFERENCES ticket.ticket(id),
    requested_by uuid NOT NULL,
    input_content_version bigint NOT NULL CHECK (input_content_version >= 0),
    requested_at timestamptz NOT NULL,
    UNIQUE (tenant_id, ticket_id, requested_by, input_content_version)
);
CREATE INDEX ix_analysis_request_latest ON ticket.ticket_analysis_request
    (tenant_id, ticket_id, input_content_version DESC, requested_at DESC);
ALTER TABLE ticket.ticket_audit DROP CONSTRAINT ticket_audit_action_check;
ALTER TABLE ticket.ticket_audit ADD CONSTRAINT ticket_audit_action_check CHECK (action IN (
    'TICKET_CREATED', 'CONTENT_UPDATED', 'PRIORITY_CHANGED', 'CATEGORY_CHANGED',
    'ASSIGNEE_CHANGED', 'STATUS_CHANGED', 'COMMENT_ADDED', 'AI_ANALYSIS_RECEIVED',
    'AI_ANALYSIS_REQUESTED'
));
