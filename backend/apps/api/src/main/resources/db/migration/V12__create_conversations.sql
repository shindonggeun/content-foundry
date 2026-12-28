-- GPT 대화의 원본(ADR-045). 공급사에는 저장하지 않는다
CREATE TABLE conversations (
    id UUID PRIMARY KEY,
    channel_id UUID NOT NULL REFERENCES channels (id),
    content_id UUID,
    title VARCHAR(100),
    created_by UUID NOT NULL REFERENCES users (id),
    -- 마지막 메시지의 seq 와 같다
    message_count INTEGER NOT NULL DEFAULT 0,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    last_message_at TIMESTAMPTZ,
    CONSTRAINT conversations_channel_id_id_key UNIQUE (channel_id, id),
    CONSTRAINT conversations_content_fk FOREIGN KEY (channel_id, content_id) REFERENCES contents (channel_id, id),
    CONSTRAINT conversations_title_not_blank CHECK (title ~ '\S'),
    CONSTRAINT conversations_message_count CHECK (message_count >= 0 AND (message_count = 0) = (last_message_at IS NULL))
);
CREATE INDEX conversations_channel_created_idx ON conversations (channel_id, created_at DESC, id DESC);
CREATE INDEX conversations_content_created_idx ON conversations (channel_id, content_id, created_at DESC, id DESC)
    WHERE content_id IS NOT NULL;

-- state 부터 finished_at 까지는 답변에만 있다
CREATE TABLE conversation_messages (
    id UUID PRIMARY KEY,
    channel_id UUID NOT NULL,
    conversation_id UUID NOT NULL,
    seq INTEGER NOT NULL,
    role VARCHAR(16) NOT NULL,
    body TEXT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    state VARCHAR(16),
    -- 값의 목록은 openapi 가 정본이다. 이유가 늘어도 migration 이 필요 없게 형식만 본다
    reason VARCHAR(32),
    provider VARCHAR(16),
    model VARCHAR(64),
    omitted_messages INTEGER,
    -- 스트리밍하는 서버가 계속 미룬다. 지났으면 서버가 멈춘 것이다
    alive_until TIMESTAMPTZ,
    stop_requested_at TIMESTAMPTZ,
    finished_at TIMESTAMPTZ,
    CONSTRAINT conversation_messages_conversation_fk
        FOREIGN KEY (channel_id, conversation_id) REFERENCES conversations (channel_id, id),
    CONSTRAINT conversation_messages_conversation_seq_key UNIQUE (conversation_id, seq),
    CONSTRAINT conversation_messages_channel_id_id_key UNIQUE (channel_id, id),
    CONSTRAINT conversation_messages_seq CHECK (seq >= 1),
    CONSTRAINT conversation_messages_role CHECK (role IN ('USER', 'ASSISTANT')),
    CONSTRAINT conversation_messages_user CHECK (role <> 'USER' OR (
        num_nonnulls(state, reason, provider, model, omitted_messages, alive_until, stop_requested_at, finished_at) = 0
        AND body ~ '\S' AND char_length(body) <= 10000)),
    CONSTRAINT conversation_messages_answer CHECK (role <> 'ASSISTANT' OR (
        num_nulls(state, provider, model, omitted_messages) = 0
        AND state IN ('STREAMING', 'COMPLETED', 'STOPPED', 'INTERRUPTED', 'FAILED')
        AND provider IN ('FAKE', 'CHATGPT')
        AND model ~ '^[A-Za-z0-9][A-Za-z0-9._:-]{0,63}$'
        AND omitted_messages >= 0
        AND char_length(body) <= 100000
        AND (state = 'STREAMING') = (alive_until IS NOT NULL)
        AND (state = 'STREAMING') = (finished_at IS NULL)
        AND (state IN ('INTERRUPTED', 'FAILED')) = (reason IS NOT NULL)
        AND (reason IS NULL OR reason ~ '^[A-Z][A-Z0-9_]+$')
        -- 중지를 요청해도 완료가 먼저 처리될 수 있어 반대 방향은 두지 않는다
        AND (state <> 'STOPPED' OR stop_requested_at IS NOT NULL)
        AND (state <> 'COMPLETED' OR body ~ '\S')
        AND (state <> 'FAILED' OR body = '')))
);
-- 대화마다 진행 중인 답변은 하나다
CREATE UNIQUE INDEX conversation_messages_streaming_key ON conversation_messages (conversation_id)
    WHERE state = 'STREAMING';

-- 사용자 메시지와 끝난 답변은 바꾸지 못한다. 진행 중에도 어떤 질문에 무엇으로 답하는지는 그대로다
CREATE TRIGGER conversation_messages_fixed BEFORE UPDATE ON conversation_messages
    FOR EACH ROW WHEN (
        OLD.state IS DISTINCT FROM 'STREAMING'
        OR (OLD.id, OLD.channel_id, OLD.conversation_id, OLD.seq, OLD.role, OLD.created_at,
            OLD.provider, OLD.model, OLD.omitted_messages)
           IS DISTINCT FROM
           (NEW.id, NEW.channel_id, NEW.conversation_id, NEW.seq, NEW.role, NEW.created_at,
            NEW.provider, NEW.model, NEW.omitted_messages))
    EXECUTE FUNCTION reject_row_change();
CREATE TRIGGER conversation_messages_no_delete BEFORE DELETE ON conversation_messages
    FOR EACH ROW EXECUTE FUNCTION reject_row_change();
CREATE TRIGGER conversation_messages_no_truncate BEFORE TRUNCATE ON conversation_messages
    FOR EACH STATEMENT EXECUTE FUNCTION reject_row_change();

-- 공급사가 한도에 닿았다고 답한 뒤 새 요청을 보내지 않는 기간
CREATE TABLE text_provider_pauses (
    provider VARCHAR(16) PRIMARY KEY,
    reason VARCHAR(32) NOT NULL,
    limited_at TIMESTAMPTZ NOT NULL,
    paused_until TIMESTAMPTZ NOT NULL,
    CONSTRAINT text_provider_pauses_provider CHECK (provider IN ('FAKE', 'CHATGPT')),
    CONSTRAINT text_provider_pauses_reason CHECK (reason IN ('USAGE_LIMIT', 'RATE_LIMIT')),
    CONSTRAINT text_provider_pauses_window
        CHECK (paused_until > limited_at AND paused_until <= limited_at + INTERVAL '24 hours')
);
