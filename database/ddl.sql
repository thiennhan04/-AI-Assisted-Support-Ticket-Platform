-- Reference DDL. Split into service-owned Flyway migrations before implementation.
-- Production uses separate databases. Schema prefixes below make local inspection easier.

CREATE EXTENSION IF NOT EXISTS vector;
CREATE EXTENSION IF NOT EXISTS citext;

CREATE SCHEMA IF NOT EXISTS identity;
CREATE SCHEMA IF NOT EXISTS ticket;
CREATE SCHEMA IF NOT EXISTS ai;
CREATE SCHEMA IF NOT EXISTS knowledge;

CREATE SEQUENCE ticket.ticket_number_seq START WITH 1 INCREMENT BY 1;

CREATE TABLE identity.tenant (
  id uuid PRIMARY KEY,
  code varchar(50) NOT NULL UNIQUE,
  name varchar(200) NOT NULL,
  status varchar(20) NOT NULL CHECK (status IN ('ACTIVE','SUSPENDED')),
  created_at timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE identity.app_user (
  id uuid PRIMARY KEY,
  tenant_id uuid NOT NULL REFERENCES identity.tenant(id),
  email citext NOT NULL,
  password_hash varchar(255) NOT NULL,
  display_name varchar(200) NOT NULL,
  status varchar(20) NOT NULL CHECK (status IN ('INVITED','ACTIVE','LOCKED','DISABLED')),
  failed_login_count integer NOT NULL DEFAULT 0,
  locked_until timestamptz,
  version bigint NOT NULL DEFAULT 0,
  created_at timestamptz NOT NULL DEFAULT now(),
  updated_at timestamptz NOT NULL DEFAULT now(),
  UNIQUE (tenant_id, email),
  UNIQUE (tenant_id, id)
);

CREATE TABLE identity.user_role (
  tenant_id uuid NOT NULL,
  user_id uuid NOT NULL,
  role varchar(20) NOT NULL CHECK (role IN ('CUSTOMER','AGENT','ADMIN')),
  PRIMARY KEY (tenant_id, user_id, role),
  FOREIGN KEY (tenant_id, user_id) REFERENCES identity.app_user(tenant_id, id) ON DELETE CASCADE
);

CREATE TABLE identity.refresh_session (
  id uuid PRIMARY KEY,
  tenant_id uuid NOT NULL,
  user_id uuid NOT NULL,
  family_id uuid NOT NULL,
  token_hash char(64) NOT NULL UNIQUE,
  replaced_by_id uuid REFERENCES identity.refresh_session(id),
  expires_at timestamptz NOT NULL,
  revoked_at timestamptz,
  created_at timestamptz NOT NULL DEFAULT now(),
  last_used_at timestamptz,
  FOREIGN KEY (tenant_id, user_id) REFERENCES identity.app_user(tenant_id, id)
);
CREATE INDEX ix_refresh_user ON identity.refresh_session(tenant_id, user_id, expires_at);
CREATE INDEX ix_refresh_family ON identity.refresh_session(tenant_id, family_id);
CREATE UNIQUE INDEX ux_refresh_session_replaced_by ON identity.refresh_session(replaced_by_id)
  WHERE replaced_by_id IS NOT NULL;

CREATE TABLE ticket.ticket (
  id uuid PRIMARY KEY,
  tenant_id uuid NOT NULL,
  ticket_number varchar(30) NOT NULL,
  requester_id uuid NOT NULL,
  assignee_id uuid,
  subject varchar(300) NOT NULL CHECK (char_length(subject) BETWEEN 3 AND 300),
  description text NOT NULL CHECK (char_length(description) BETWEEN 10 AND 20000),
  category varchar(30) CHECK (category IN ('ACCOUNT','PAYMENT','TECHNICAL','GENERAL','OTHER')),
  priority varchar(20) NOT NULL CHECK (priority IN ('LOW','MEDIUM','HIGH','URGENT')),
  status varchar(30) NOT NULL CHECK (
    status IN ('OPEN','IN_PROGRESS','WAITING_CUSTOMER','RESOLVED','CLOSED')
  ),
  content_version bigint NOT NULL DEFAULT 0 CHECK (content_version >= 0),
  version bigint NOT NULL DEFAULT 0 CHECK (version >= 0),
  created_at timestamptz NOT NULL DEFAULT now(),
  updated_at timestamptz NOT NULL DEFAULT now(),
  closed_at timestamptz,
  UNIQUE (tenant_id, ticket_number)
);
CREATE INDEX ix_ticket_status_updated ON ticket.ticket(tenant_id, status, updated_at DESC);
CREATE INDEX ix_ticket_assignee_status ON ticket.ticket(tenant_id, assignee_id, status);
CREATE INDEX ix_ticket_requester_created ON ticket.ticket(tenant_id, requester_id, created_at DESC);
CREATE INDEX ix_ticket_search ON ticket.ticket USING gin
  (to_tsvector('simple', coalesce(subject,'') || ' ' || coalesce(description,'')));

CREATE TABLE ticket.ticket_comment (
  id uuid PRIMARY KEY,
  tenant_id uuid NOT NULL,
  ticket_id uuid NOT NULL REFERENCES ticket.ticket(id),
  author_id uuid NOT NULL,
  body text NOT NULL CHECK (char_length(body) BETWEEN 1 AND 10000),
  internal boolean NOT NULL DEFAULT false,
  source varchar(20) NOT NULL CHECK (source IN ('HUMAN','AI_DRAFT_APPROVED')),
  created_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX ix_comment_ticket_created ON ticket.ticket_comment(tenant_id, ticket_id, created_at);

CREATE TABLE ticket.ticket_attachment (
  id uuid PRIMARY KEY,
  tenant_id uuid NOT NULL,
  ticket_id uuid NOT NULL REFERENCES ticket.ticket(id),
  object_key varchar(500) NOT NULL UNIQUE,
  original_name varchar(255) NOT NULL,
  mime_type varchar(150) NOT NULL,
  size_bytes bigint NOT NULL,
  sha256 char(64),
  status varchar(20) NOT NULL,
  created_at timestamptz NOT NULL DEFAULT now()
);

-- Day 3 request tracking; runtime migration: ticket-service V006.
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
  created_at timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE ticket.ticket_ai_draft (
  id uuid PRIMARY KEY,
  tenant_id uuid NOT NULL,
  ticket_id uuid NOT NULL REFERENCES ticket.ticket(id),
  ai_job_id uuid NOT NULL UNIQUE,
  input_content_version bigint NOT NULL,
  status varchar(20) NOT NULL,
  reply text,
  citations jsonb NOT NULL DEFAULT '[]',
  risk_flags jsonb NOT NULL DEFAULT '[]',
  prompt_version varchar(100),
  model varchar(100),
  created_at timestamptz NOT NULL DEFAULT now(),
  generated_at timestamptz,
  approved_at timestamptz,
  approved_by uuid
);

CREATE TABLE ticket.ticket_audit (
  id bigserial PRIMARY KEY,
  tenant_id uuid NOT NULL,
  ticket_id uuid NOT NULL,
  actor_id uuid,
  action varchar(80) NOT NULL,
  old_value jsonb,
  new_value jsonb,
  correlation_id varchar(100),
  occurred_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX ix_ticket_audit ON ticket.ticket_audit(tenant_id, ticket_id, occurred_at);

CREATE TABLE ticket.idempotency_record (
  tenant_id uuid NOT NULL,
  idempotency_key uuid NOT NULL,
  request_hash char(64) NOT NULL,
  resource_id uuid,
  response_status integer NOT NULL,
  expires_at timestamptz NOT NULL,
  PRIMARY KEY (tenant_id, idempotency_key)
);

CREATE TABLE ai.ai_job (
  id uuid PRIMARY KEY,
  tenant_id uuid NOT NULL,
  job_type varchar(40) NOT NULL,
  subject_type varchar(40) NOT NULL,
  subject_id uuid NOT NULL,
  input_hash varchar(64) NOT NULL,
  input_payload jsonb NOT NULL,
  requested_by uuid NOT NULL,
  correlation_id varchar(128) NOT NULL,
  status varchar(30) NOT NULL,
  prompt_template_id uuid,
  prompt_version varchar(100),
  prompt_checksum varchar(64),
  model varchar(100),
  system_prompt text,
  user_prompt_template text,
  output_schema jsonb,
  model_call_count integer NOT NULL DEFAULT 0 CHECK (model_call_count BETWEEN 0 AND 2),
  model_latency_ms bigint NOT NULL DEFAULT 0 CHECK (model_latency_ms >= 0),
  provider_attempt_count integer NOT NULL DEFAULT 0,
  input_tokens bigint NOT NULL DEFAULT 0,
  output_tokens bigint NOT NULL DEFAULT 0,
  cached_input_tokens bigint NOT NULL DEFAULT 0,
  estimated_cost_usd numeric(18,6) NOT NULL DEFAULT 0,
  usage_estimated boolean NOT NULL DEFAULT false,
  attempt_count integer NOT NULL DEFAULT 0,
  output_payload jsonb,
  error_code varchar(100),
  started_at timestamptz,
  completed_at timestamptz,
  created_at timestamptz NOT NULL DEFAULT now(),
  UNIQUE (tenant_id, job_type, subject_id, input_hash)
);
CREATE INDEX ix_ai_job_status ON ai.ai_job(status, created_at);

CREATE TABLE ai.prompt_template (
  id uuid PRIMARY KEY,
  tenant_id uuid,
  job_type varchar(40) NOT NULL,
  name varchar(100) NOT NULL,
  semantic_version varchar(30) NOT NULL,
  system_template text NOT NULL,
  user_template text NOT NULL,
  output_schema jsonb NOT NULL,
  checksum char(64) NOT NULL,
  status varchar(20) NOT NULL,
  created_at timestamptz NOT NULL DEFAULT now(),
  UNIQUE (tenant_id, job_type, semantic_version)
);

-- DD-402 result delivery. See AI V002 for published-prompt immutability triggers and active indexes.
CREATE TABLE ai.outbox_event (
  id uuid PRIMARY KEY,
  job_id uuid NOT NULL UNIQUE REFERENCES ai.ai_job(id),
  tenant_id uuid NOT NULL,
  event_type varchar(100) NOT NULL,
  payload jsonb NOT NULL,
  status varchar(20) NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING', 'PUBLISHING', 'PUBLISHED')),
  attempt_count integer NOT NULL DEFAULT 0,
  next_attempt_at timestamptz NOT NULL,
  lease_token uuid,
  lease_until timestamptz,
  published_at timestamptz,
  created_at timestamptz NOT NULL
);
CREATE INDEX ix_ai_outbox_due ON ai.outbox_event (next_attempt_at) WHERE status <> 'PUBLISHED';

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

CREATE TABLE ai.ai_feedback (
  id uuid PRIMARY KEY,
  tenant_id uuid NOT NULL,
  ai_job_id uuid NOT NULL,
  user_id uuid NOT NULL,
  rating smallint NOT NULL CHECK (rating BETWEEN 1 AND 5),
  reason varchar(1000),
  created_at timestamptz NOT NULL DEFAULT now(),
  UNIQUE (ai_job_id, user_id)
);

CREATE TABLE knowledge.knowledge_document (
  id uuid PRIMARY KEY,
  tenant_id uuid NOT NULL,
  title varchar(300) NOT NULL,
  file_name varchar(255) NOT NULL,
  visibility varchar(30) NOT NULL CHECK (visibility IN ('ALL_TENANT_USERS', 'SUPPORT_TEAM_ONLY', 'LIMITED_ACCESS')),
  tags jsonb NOT NULL DEFAULT '[]',
  status varchar(30) NOT NULL,
  current_version_id uuid NOT NULL UNIQUE,
  active_version_id uuid,
  created_by uuid NOT NULL,
  created_at timestamptz NOT NULL DEFAULT now(),
  updated_at timestamptz NOT NULL DEFAULT now(),
  UNIQUE (tenant_id, id)
);

CREATE TABLE knowledge.document_version (
  id uuid PRIMARY KEY,
  document_id uuid NOT NULL REFERENCES knowledge.knowledge_document(id) DEFERRABLE INITIALLY DEFERRED,
  version_number integer NOT NULL,
  file_name varchar(255) NOT NULL,
  object_key varchar(500) NOT NULL UNIQUE,
  mime_type varchar(150) NOT NULL,
  size_bytes bigint NOT NULL,
  sha256 char(64),
  status varchar(30) NOT NULL,
  embedding_model varchar(100),
  embedding_dimension integer CHECK (embedding_dimension = 1536),
  chunking_version varchar(30),
  prepared_at timestamptz,
  error_code varchar(100),
  created_at timestamptz NOT NULL DEFAULT now(),
  activated_at timestamptz,
  cleanup_after timestamptz,
  cleanup_token uuid,
  cleanup_lease_until timestamptz,
  cleanup_attempts integer NOT NULL DEFAULT 0,
  cleanup_error_code varchar(100),
  cleaned_at timestamptz,
  UNIQUE (document_id, version_number),
  UNIQUE (document_id, id)
);

ALTER TABLE knowledge.knowledge_document
  ADD CONSTRAINT fk_knowledge_current_version
  FOREIGN KEY (id, current_version_id) REFERENCES knowledge.document_version(document_id, id),
  ADD CONSTRAINT fk_knowledge_active_version
  FOREIGN KEY (id, active_version_id) REFERENCES knowledge.document_version(document_id, id);

CREATE TABLE knowledge.document_acl (
  document_id uuid NOT NULL REFERENCES knowledge.knowledge_document(id) ON DELETE CASCADE,
  principal_type varchar(20) NOT NULL CHECK (principal_type IN ('USER','ROLE')),
  principal_value varchar(100) NOT NULL,
  PRIMARY KEY (document_id, principal_type, principal_value)
);

-- Dimension 1536 is an initial configuration. A model change requires a new migration/table strategy.
CREATE TABLE knowledge.document_chunk (
  id uuid PRIMARY KEY,
  tenant_id uuid NOT NULL,
  document_id uuid NOT NULL REFERENCES knowledge.knowledge_document(id),
  document_version_id uuid NOT NULL REFERENCES knowledge.document_version(id),
  ordinal integer NOT NULL CHECK (ordinal >= 0),
  page_number integer CHECK (page_number > 0),
  heading varchar(500),
  content text NOT NULL,
  content_checksum char(64) NOT NULL,
  token_count integer NOT NULL CHECK (token_count BETWEEN 1 AND 1000),
  embedding vector(1536),
  created_at timestamptz NOT NULL DEFAULT now(),
  UNIQUE (document_version_id, ordinal),
  FOREIGN KEY (tenant_id, document_id) REFERENCES knowledge.knowledge_document(tenant_id, id),
  FOREIGN KEY (document_id, document_version_id) REFERENCES knowledge.document_version(document_id, id)
);
-- DD-303 uses exact cosine ranking after tenant/ACL filtering; ANN/full-text indexes are deferred.
CREATE INDEX ix_chunk_tenant_doc ON knowledge.document_chunk(tenant_id, document_id);

-- Copy this generic table into each service-owned database/schema.
CREATE TABLE ticket.outbox_event (
  id uuid PRIMARY KEY,
  aggregate_type varchar(80) NOT NULL,
  aggregate_id uuid NOT NULL,
  event_type varchar(120) NOT NULL,
  payload jsonb NOT NULL,
  occurred_at timestamptz NOT NULL,
  published_at timestamptz,
  attempt_count integer NOT NULL DEFAULT 0,
  next_attempt_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX ix_outbox_pending ON ticket.outbox_event(next_attempt_at) WHERE published_at IS NULL;

CREATE TABLE ticket.processed_event (
  consumer_name varchar(100) NOT NULL,
  event_id uuid NOT NULL,
  processed_at timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (consumer_name, event_id)
);
