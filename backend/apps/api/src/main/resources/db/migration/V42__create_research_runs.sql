-- 조사 작업마다 어디까지 했는지와 결과 (#48, ADR-092). 지금은 접수가 첫 행만 만든다. 단계를 옮기는 앱은 아직 없다.
-- 새 테이블만 만들지만 FK 가 가리키는 테이블의 쓰기를 커밋까지 막는다. 가장 바쁜 jobs 부터, 대화는 답변을 저장하는 앱과 같은 순서로
-- 잠근다. 잠금 하나를 5초 넘게 기다리거나 이전 앱의 요청과 교착하면 되돌리고 앱이 뜨지 않는다. 다시 기동하면 된다. 교착에서 앱의
-- 요청이 되돌아갈 수도 있다. 그 요청은 같은 멱등 키로 다시 보내면 된다
SET LOCAL lock_timeout = '5s';
LOCK TABLE jobs, topics, claim_pack_seals, conversations, conversation_messages, users IN SHARE ROW EXCLUSIVE MODE;

CREATE TABLE research_runs (
    -- 작업의 ID 와 같다. 접수가 작업과 같은 트랜잭션에서 만든다
    id UUID PRIMARY KEY,
    channel_id UUID NOT NULL,
    topic_id UUID NOT NULL,
    -- 접수할 때 가장 최근 조사 회차이고 조사한 적이 없으면 0. 작업의 subject_version 과 같다
    base_research_revision INTEGER NOT NULL,
    started_by VARCHAR(16) NOT NULL,
    requested_by UUID NOT NULL REFERENCES users (id),
    -- 첫 요청을 보내기 전에 만든다
    conversation_id UUID,
    -- 단계와 보류 이유의 목록은 openapi 가 정본이다. 늘어도 migration 이 필요 없게 형식만 본다
    stage VARCHAR(16) NOT NULL DEFAULT 'COLLECT',
    rewrite_count INTEGER NOT NULL DEFAULT 0,
    -- 보내고 결과를 기다리는 답변과, 보낼 때 작업의 dispatch_generation
    open_message_id UUID,
    open_generation INTEGER,
    -- 지금 확인할 주장이 든 답변. 다시 쓰면 바뀐다
    claims_message_id UUID,
    -- 이 실행이 저장한 회차
    research_revision INTEGER,
    draft_message_id UUID,
    outcome VARCHAR(16),
    hold_reason VARCHAR(32),
    -- [{"claim":0,"evidence":1,"reason":"QUOTE_NOT_FOUND","statement":"…"}]. 원문, 인용, 주소는 넣지 않는다
    held_claims JSONB,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    ended_at TIMESTAMPTZ,
    CONSTRAINT research_runs_job_fk FOREIGN KEY (channel_id, id) REFERENCES jobs (channel_id, id),
    CONSTRAINT research_runs_topic_fk FOREIGN KEY (channel_id, topic_id) REFERENCES topics (channel_id, id),
    CONSTRAINT research_runs_conversation_fk FOREIGN KEY (channel_id, conversation_id) REFERENCES conversations (channel_id, id),
    CONSTRAINT research_runs_open_message_fk FOREIGN KEY (channel_id, conversation_id, open_message_id)
        REFERENCES conversation_messages (channel_id, conversation_id, id),
    CONSTRAINT research_runs_claims_message_fk FOREIGN KEY (channel_id, conversation_id, claims_message_id)
        REFERENCES conversation_messages (channel_id, conversation_id, id),
    CONSTRAINT research_runs_draft_message_fk FOREIGN KEY (channel_id, conversation_id, draft_message_id)
        REFERENCES conversation_messages (channel_id, conversation_id, id),
    CONSTRAINT research_runs_revision_fk FOREIGN KEY (channel_id, topic_id, research_revision)
        REFERENCES claim_pack_seals (channel_id, topic_id, research_revision),
    CONSTRAINT research_runs_base CHECK (base_research_revision >= 0),
    CONSTRAINT research_runs_started_by CHECK (started_by IN ('USER', 'SCHEDULE')),
    CONSTRAINT research_runs_format CHECK (stage ~ '^[A-Z][A-Z0-9_]+$' AND hold_reason ~ '^[A-Z][A-Z0-9_]+$'),
    CONSTRAINT research_runs_rewrites CHECK (rewrite_count BETWEEN 0 AND 2),
    CONSTRAINT research_runs_open CHECK (num_nonnulls(open_message_id, open_generation) IN (0, 2) AND open_generation >= 1),
    -- FK 는 컬럼 하나가 NULL 이면 검사하지 않는다. 대화 없이 메시지만 적으면 다른 채널의 것도 들어간다
    CONSTRAINT research_runs_messages CHECK (
        conversation_id IS NOT NULL OR num_nonnulls(open_message_id, claims_message_id, draft_message_id) = 0),
    -- 조사하는 사이 다른 회차가 생겼으면 저장하지 않고 보류하므로 언제나 바로 다음 회차다
    CONSTRAINT research_runs_revision CHECK (research_revision = base_research_revision + 1),
    CONSTRAINT research_runs_outcome CHECK (outcome IN ('COMPLETED', 'HELD')),
    CONSTRAINT research_runs_ended CHECK (CASE WHEN outcome IS NULL THEN num_nonnulls(ended_at, hold_reason, held_claims) = 0
        ELSE ended_at IS NOT NULL AND open_message_id IS NULL AND (outcome = 'HELD') = (hold_reason IS NOT NULL)
            AND (hold_reason IS NOT NULL OR held_claims IS NULL) END),
    CONSTRAINT research_runs_completed CHECK (
        (stage = 'DONE') = (outcome IS NOT DISTINCT FROM 'COMPLETED')
        AND (stage <> 'DONE' OR num_nulls(claims_message_id, research_revision, draft_message_id) = 0)),
    CONSTRAINT research_runs_held_claims CHECK (
        CASE WHEN jsonb_typeof(held_claims) = 'array' THEN jsonb_array_length(held_claims) BETWEEN 1 AND 100
            ELSE held_claims IS NULL END
        AND (hold_reason IS DISTINCT FROM 'UNSUPPORTED_CLAIMS' OR held_claims IS NOT NULL)),
    -- 끝난 행은 고칠 수 없다. 읽지 못하는 항목이 하나라도 들어가면 주제의 목록이 계속 실패한다. 더해진 필드는 받는다
    CONSTRAINT research_runs_held_claims_shape CHECK (
        CASE WHEN jsonb_typeof(held_claims) = 'array' THEN char_length(held_claims::text) <= 20000
            AND jsonb_array_length(jsonb_path_query_array(held_claims, 'strict $[*] ? (
                @.claim.type() == "number" && @.claim >= 0 && @.claim <= 2147483647 && @.claim % 1 == 0
                && (@.evidence == null
                    || @.evidence.type() == "number" && @.evidence >= 0 && @.evidence <= 2147483647 && @.evidence % 1 == 0)
                && @.reason.type() == "string" && @.reason like_regex "^[A-Z][A-Z0-9_]+$"
                && @.statement.type() == "string")', '{}', true)) = jsonb_array_length(held_claims) END)
);
-- 주제의 실행 목록: 최근에 만든 것부터, 같은 시각은 id 로 가른다
CREATE INDEX research_runs_topic_created_idx ON research_runs (channel_id, topic_id, created_at DESC, id DESC);
CREATE UNIQUE INDEX research_runs_conversation_key ON research_runs (conversation_id) WHERE conversation_id IS NOT NULL;
-- 회차 하나를 두 실행이 저장했다고 적지 못한다
CREATE UNIQUE INDEX research_runs_revision_key ON research_runs (channel_id, topic_id, research_revision)
    WHERE research_revision IS NOT NULL;

-- 끝난 실행은 고치지 못한다. 진행 중에도 무엇을 누가 시작했는지는 그대로다
CREATE TRIGGER research_runs_fixed BEFORE UPDATE ON research_runs
    FOR EACH ROW WHEN (
        OLD.outcome IS NOT NULL
        OR (OLD.id, OLD.channel_id, OLD.topic_id, OLD.base_research_revision, OLD.started_by, OLD.requested_by, OLD.created_at)
           IS DISTINCT FROM
           (NEW.id, NEW.channel_id, NEW.topic_id, NEW.base_research_revision, NEW.started_by, NEW.requested_by, NEW.created_at))
    EXECUTE FUNCTION reject_row_change();
CREATE TRIGGER research_runs_no_delete BEFORE DELETE ON research_runs
    FOR EACH ROW WHEN (OLD.outcome IS NOT NULL) EXECUTE FUNCTION reject_row_change();
CREATE TRIGGER research_runs_no_truncate BEFORE TRUNCATE ON research_runs
    FOR EACH STATEMENT EXECUTE FUNCTION reject_row_change();
