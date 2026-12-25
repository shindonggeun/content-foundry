-- 사용자·세션·멤버십, 요청 멱등 기록, 작업·의존·시도, outbox·inbox, 승인, 감사.
-- 주제·콘텐츠·revision 을 가리키는 컬럼과 복합 FK 는 그 테이블을 만드는 migration 이 더한다.

CREATE TABLE users (
    id UUID PRIMARY KEY,
    login_id VARCHAR(100) NOT NULL,
    password_hash VARCHAR(255) NOT NULL,
    is_admin BOOLEAN NOT NULL DEFAULT FALSE,
    enabled BOOLEAN NOT NULL DEFAULT TRUE,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT users_login_id_key UNIQUE (login_id),
    CONSTRAINT users_login_id_format CHECK (login_id ~ '^[a-z0-9][a-z0-9._@-]{2,99}$'),
    -- BcryptPasswordHasher 가 읽는 모양과 같다. 알고리즘을 바꾸면 둘을 함께 넓힌다
    CONSTRAINT users_password_hash_bcrypt CHECK (
        password_hash ~ '^\{bcrypt\}\$2[aby]\$(0[4-9]|[12][0-9]|3[01])\$[./A-Za-z0-9]{53}$')
);

CREATE TABLE user_sessions (
    id UUID PRIMARY KEY,
    user_id UUID NOT NULL REFERENCES users (id),
    token_hash VARCHAR(64) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    expires_at TIMESTAMPTZ NOT NULL,
    revoked_at TIMESTAMPTZ,
    CONSTRAINT user_sessions_token_hash_key UNIQUE (token_hash),
    CONSTRAINT user_sessions_token_hash_format CHECK (token_hash ~ '^[0-9a-f]{64}$'),
    CONSTRAINT user_sessions_expiry CHECK (expires_at > created_at)
);
CREATE INDEX user_sessions_user_idx ON user_sessions (user_id);

CREATE TABLE channel_members (
    channel_id UUID NOT NULL REFERENCES channels (id),
    user_id UUID NOT NULL REFERENCES users (id),
    role VARCHAR(16) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (channel_id, user_id),
    CONSTRAINT channel_members_role CHECK (role IN ('OWNER', 'REVIEWER', 'EDITOR', 'VIEWER'))
);
CREATE INDEX channel_members_user_idx ON channel_members (user_id, channel_id);

-- API 요청 멱등 기록. 채널이 없는 요청(채널 등록)은 channel_id 가 NULL 이고 NULL 끼리도 같은 범위로 센다.
CREATE TABLE idempotent_requests (
    id UUID PRIMARY KEY,
    actor_id UUID NOT NULL REFERENCES users (id),
    channel_id UUID REFERENCES channels (id),
    operation VARCHAR(48) NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL,
    request_hash VARCHAR(64) NOT NULL,
    response_status SMALLINT,
    response_body TEXT,
    response_location VARCHAR(255),
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT idempotent_requests_scope_key
        UNIQUE NULLS NOT DISTINCT (actor_id, idempotency_key, operation, channel_id),
    CONSTRAINT idempotent_requests_operation_format CHECK (operation ~ '^[a-z][A-Za-z0-9]+$'),
    CONSTRAINT idempotent_requests_key_format CHECK (idempotency_key ~ '^[!-~]{8,128}$'),
    CONSTRAINT idempotent_requests_hash_format CHECK (request_hash ~ '^[0-9a-f]{64}$'),
    CONSTRAINT idempotent_requests_response CHECK (
        (response_status IS NULL AND response_body IS NULL AND response_location IS NULL)
        OR (response_status IS NOT NULL AND response_status BETWEEN 200 AND 299 AND response_body IS NOT NULL)
    )
);

CREATE TABLE jobs (
    id UUID PRIMARY KEY,
    channel_id UUID NOT NULL REFERENCES channels (id),
    subject_type VARCHAR(16) NOT NULL,
    subject_id UUID NOT NULL,
    subject_version INTEGER NOT NULL,
    type VARCHAR(40) NOT NULL,
    parameter_hash VARCHAR(64) NOT NULL,
    input JSONB NOT NULL DEFAULT '{}'::jsonb,
    status VARCHAR(24) NOT NULL,
    -- attempt 는 되돌리지 않는다. 재처리와, 실패가 아닌 중단 뒤의 재개는 max_attempts 를 늘린다
    attempt INTEGER NOT NULL DEFAULT 0,
    max_attempts INTEGER NOT NULL DEFAULT 3,
    dispatch_generation INTEGER NOT NULL DEFAULT 1,
    next_run_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    lease_until TIMESTAMPTZ,
    lease_token UUID,
    worker_id VARCHAR(100),
    last_error_code VARCHAR(64),
    trace_id VARCHAR(128) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    -- 다른 테이블이 (channel_id, job_id) 복합 FK 로 채널 경계를 지킨다
    CONSTRAINT jobs_channel_id_id_key UNIQUE (channel_id, id),
    -- 업무 멱등 키: 채널 + subject 종류·ID·버전 + step + parameter hash
    CONSTRAINT jobs_business_key
        UNIQUE (channel_id, subject_type, subject_id, subject_version, type, parameter_hash),
    CONSTRAINT jobs_subject CHECK (subject_type = 'CHANNEL' AND subject_id = channel_id),
    CONSTRAINT jobs_subject_version CHECK (subject_version >= 0),
    CONSTRAINT jobs_type_format CHECK (type ~ '^[A-Z][A-Z0-9_]+$'),
    CONSTRAINT jobs_parameter_hash_format CHECK (parameter_hash ~ '^[0-9a-f]{64}$'),
    CONSTRAINT jobs_input_object CHECK (jsonb_typeof(input) = 'object'),
    CONSTRAINT jobs_status CHECK (status IN (
        'WAITING_DEPENDENCY', 'READY', 'RUNNING', 'SUCCEEDED', 'RETRY_WAIT',
        'AWAITING_INPUT', 'BLOCKED', 'FAILED', 'CANCELLED', 'NEEDS_RECONCILIATION')),
    CONSTRAINT jobs_attempts CHECK (attempt >= 0 AND max_attempts >= 1 AND attempt <= max_attempts),
    CONSTRAINT jobs_generation CHECK (dispatch_generation >= 1),
    -- lease 는 RUNNING 일 때만, 그리고 RUNNING 이면 반드시 있다
    CONSTRAINT jobs_lease CHECK (
        (status = 'RUNNING') = (lease_token IS NOT NULL)
        AND (lease_token IS NULL) = (lease_until IS NULL)
        AND (lease_token IS NULL) = (worker_id IS NULL)
    )
);
CREATE INDEX jobs_retry_due_idx ON jobs (next_run_at, created_at) WHERE status = 'RETRY_WAIT';
CREATE INDEX jobs_lease_expiry_idx ON jobs (lease_until) WHERE status = 'RUNNING';

CREATE TABLE job_dependencies (
    channel_id UUID NOT NULL,
    job_id UUID NOT NULL,
    depends_on_job_id UUID NOT NULL,
    PRIMARY KEY (job_id, depends_on_job_id),
    CONSTRAINT job_dependencies_job_fk
        FOREIGN KEY (channel_id, job_id) REFERENCES jobs (channel_id, id),
    CONSTRAINT job_dependencies_depends_on_fk
        FOREIGN KEY (channel_id, depends_on_job_id) REFERENCES jobs (channel_id, id),
    CONSTRAINT job_dependencies_no_self CHECK (job_id <> depends_on_job_id)
);
CREATE INDEX job_dependencies_depends_on_idx ON job_dependencies (depends_on_job_id);

CREATE TABLE job_attempts (
    id UUID PRIMARY KEY,
    channel_id UUID NOT NULL,
    job_id UUID NOT NULL,
    attempt_no INTEGER NOT NULL,
    dispatch_generation INTEGER NOT NULL,
    worker_id VARCHAR(100) NOT NULL,
    started_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    ended_at TIMESTAMPTZ,
    outcome VARCHAR(32),
    error_code VARCHAR(64),
    trace_id VARCHAR(128) NOT NULL,
    CONSTRAINT job_attempts_job_fk FOREIGN KEY (channel_id, job_id) REFERENCES jobs (channel_id, id),
    CONSTRAINT job_attempts_job_attempt_key UNIQUE (job_id, attempt_no),
    CONSTRAINT job_attempts_numbers CHECK (attempt_no >= 1 AND dispatch_generation >= 1),
    CONSTRAINT job_attempts_end CHECK ((ended_at IS NULL) = (outcome IS NULL)),
    CONSTRAINT job_attempts_outcome_format CHECK (outcome ~ '^[A-Z][A-Z0-9_]+$')
);

-- envelope 는 Kafka 로 보낼 봉투 전체다. relay 는 같은 event_id 로 다시 보낸다.
CREATE TABLE outbox_events (
    event_id UUID PRIMARY KEY,
    channel_id UUID NOT NULL REFERENCES channels (id),
    topic_suffix VARCHAR(64) NOT NULL,
    partition_key VARCHAR(64) NOT NULL,
    event_type VARCHAR(64) NOT NULL,
    job_id UUID,
    dispatch_generation INTEGER,
    envelope JSONB NOT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'PENDING',
    available_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    relay_token UUID,
    relay_lease_until TIMESTAMPTZ,
    sent_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT outbox_events_job_fk FOREIGN KEY (channel_id, job_id) REFERENCES jobs (channel_id, id),
    CONSTRAINT outbox_events_job_generation CHECK ((job_id IS NULL) = (dispatch_generation IS NULL)),
    CONSTRAINT outbox_events_generation CHECK (dispatch_generation >= 1),
    -- 한 작업의 한 generation 에 같은 종류의 이벤트는 하나다. 토픽은 키에 없으므로
    -- DLT 로 보내는 행은 원래 명령과 다른 event_type 을 쓴다
    CONSTRAINT outbox_events_semantic_key UNIQUE (job_id, dispatch_generation, event_type),
    -- 환경 이름이 든 전체 토픽 이름은 거절한다
    CONSTRAINT outbox_events_topic_format CHECK (topic_suffix ~ '^(workflow|job)\.[a-z-]+\.v[0-9]+(\.dlt)?$'),
    CONSTRAINT outbox_events_event_type_format CHECK (event_type ~ '^[A-Z][A-Z0-9_]+$'),
    CONSTRAINT outbox_events_status CHECK (status IN ('PENDING', 'SENT')),
    CONSTRAINT outbox_events_sent CHECK ((status = 'SENT') = (sent_at IS NOT NULL)),
    CONSTRAINT outbox_events_relay_claim CHECK ((relay_token IS NULL) = (relay_lease_until IS NULL)),
    -- CHECK 는 결과가 NULL 이면 통과시킨다. 키가 빠진 봉투도 막으려고 = 를 쓰지 않는다
    CONSTRAINT outbox_events_envelope_matches CHECK (
        jsonb_typeof(envelope) = 'object'
        AND envelope ->> 'eventId' IS NOT DISTINCT FROM event_id::text
        AND envelope ->> 'eventType' IS NOT DISTINCT FROM event_type
        AND envelope ->> 'channelId' IS NOT DISTINCT FROM channel_id::text
        AND envelope ->> 'jobId' IS NOT DISTINCT FROM job_id::text
        AND envelope ->> 'dispatchGeneration' IS NOT DISTINCT FROM dispatch_generation::text
    )
);
CREATE INDEX outbox_events_pending_idx ON outbox_events (available_at, created_at) WHERE status = 'PENDING';

CREATE TABLE inbox_events (
    consumer_role VARCHAR(40) NOT NULL,
    event_id UUID NOT NULL,
    outcome VARCHAR(16) NOT NULL,
    reason VARCHAR(64),
    processed_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (consumer_role, event_id),
    CONSTRAINT inbox_events_role_format CHECK (consumer_role ~ '^[a-z][a-z0-9-]*-v[0-9]+$'),
    CONSTRAINT inbox_events_outcome CHECK (outcome IN ('ACCEPTED', 'IGNORED')),
    CONSTRAINT inbox_events_reason CHECK ((outcome = 'IGNORED') = (reason IS NOT NULL)),
    CONSTRAINT inbox_events_reason_format CHECK (reason ~ '^[A-Z][A-Z0-9_]+$')
);

-- 대상 테이블(content_revisions 등)이 아직 없어 subject_id 에 FK 가 없다. subject_id 에 직접 걸지 않고,
-- 종류별 nullable ID 컬럼과 CHECK, 복합 FK 를 #22 가 더한다.
-- decided_at 만으로 최신 결정을 고르지 않는다. 대상 행 잠금과 순번은 #22 가 정한다.
CREATE TABLE approvals (
    id UUID PRIMARY KEY,
    channel_id UUID NOT NULL REFERENCES channels (id),
    kind VARCHAR(16) NOT NULL,
    subject_id UUID NOT NULL,
    subject_version INTEGER NOT NULL,
    subject_hash VARCHAR(64) NOT NULL,
    decision VARCHAR(8) NOT NULL,
    actor_id UUID NOT NULL REFERENCES users (id),
    notes VARCHAR(2000),
    trace_id VARCHAR(128) NOT NULL,
    decided_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT approvals_kind CHECK (kind IN ('SCRIPT')),
    CONSTRAINT approvals_decision CHECK (decision IN ('APPROVE', 'REJECT')),
    CONSTRAINT approvals_subject_version CHECK (subject_version >= 0),
    CONSTRAINT approvals_subject_hash_format CHECK (subject_hash ~ '^[0-9a-f]{64}$')
);

CREATE TABLE audit_log (
    id UUID PRIMARY KEY,
    actor_id UUID REFERENCES users (id),
    channel_id UUID REFERENCES channels (id),
    action VARCHAR(64) NOT NULL,
    entity_type VARCHAR(32) NOT NULL,
    entity_id UUID NOT NULL,
    trace_id VARCHAR(128) NOT NULL,
    safe_details JSONB NOT NULL DEFAULT '{}'::jsonb,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT audit_log_action_format CHECK (action ~ '^[A-Z][A-Z0-9_]+$'),
    CONSTRAINT audit_log_entity_type_format CHECK (entity_type ~ '^[A-Z][A-Z0-9_]+$'),
    CONSTRAINT audit_log_details_object CHECK (jsonb_typeof(safe_details) = 'object')
);
CREATE INDEX audit_log_entity_idx ON audit_log (entity_type, entity_id, created_at);

-- 승인과 감사는 추가만 한다. 행 트리거는 TRUNCATE 에 실행되지 않으므로 따로 막는다
CREATE FUNCTION reject_row_change() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'append-only table: %', TG_TABLE_NAME USING ERRCODE = 'restrict_violation';
END;
$$;
CREATE TRIGGER approvals_append_only BEFORE UPDATE OR DELETE ON approvals
    FOR EACH ROW EXECUTE FUNCTION reject_row_change();
CREATE TRIGGER approvals_no_truncate BEFORE TRUNCATE ON approvals
    FOR EACH STATEMENT EXECUTE FUNCTION reject_row_change();
CREATE TRIGGER audit_log_append_only BEFORE UPDATE OR DELETE ON audit_log
    FOR EACH ROW EXECUTE FUNCTION reject_row_change();
CREATE TRIGGER audit_log_no_truncate BEFORE TRUNCATE ON audit_log
    FOR EACH STATEMENT EXECUTE FUNCTION reject_row_change();
