-- 대화의 답변으로 만든 revision 의 출처(ADR-067). revision 을 만든 저장이 한 번 적고, 직접 편집한 revision 에는 행이 없다.
-- 내용 해시와 승인 해시에 들어가지 않는다. 값은 저장할 때의 답변과 그 질문에서 옮겨 적은 것이라, 읽을 때 대화 테이블을
-- 조인하지 않는다.
-- conversation_messages 는 읽기까지 막고 인덱스를 만들며, 커밋할 때까지 메시지를 읽고 쓰는 이전 앱의 요청이 기다린다.
-- FK 는 content_revisions 와 scenes 의 쓰기를 막는다. 긴 트랜잭션을 기다리는 동안 그 요청들이 줄을 서지 않게,
-- 테이블마다 5초 안에 잠그지 못하면 실패한다. 다시 기동하면 된다. 인덱스를 만드는 시간은 이 한도에 들지 않는다
SET LOCAL lock_timeout = '5s';

-- 출처의 메시지가 그 대화의 것인지 FK 로 확인하는 데만 쓴다. id 가 PK 라 있던 행이 걸리지 않는다
ALTER TABLE conversation_messages
    ADD CONSTRAINT conversation_messages_channel_id_conversation_id_id_key UNIQUE (channel_id, conversation_id, id);

CREATE TABLE content_revision_sources (
    revision_id UUID PRIMARY KEY,
    channel_id UUID NOT NULL,
    conversation_id UUID NOT NULL,
    -- 고른 답변. 끝난 답변은 바뀌거나 지워지지 않는다(V12)
    message_id UUID NOT NULL,
    -- 장면 하나만 바꿔 만든 revision 이면 그 장면의 seq. 나머지 장면은 앞 revision 의 같은 seq 와 글자가 같다.
    -- 전체를 저장했으면 NULL
    scene_seq SMALLINT,
    -- 답변의 질문을 만든 템플릿 버전. 직접 쓴 질문과 가져온 답변은 NULL
    template_id UUID,
    template_version INTEGER,
    -- 공급사가 만든 답변이면 provider 와 model, 사람이 가져온 답변이면 imported_from 만 있다.
    -- 값의 목록은 openapi 가 정본이라 형식만 본다
    provider VARCHAR(16),
    model VARCHAR(64),
    imported_from VARCHAR(32),
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT content_revision_sources_revision_fk
        FOREIGN KEY (channel_id, revision_id) REFERENCES content_revisions (channel_id, id),
    CONSTRAINT content_revision_sources_message_fk
        FOREIGN KEY (channel_id, conversation_id, message_id)
        REFERENCES conversation_messages (channel_id, conversation_id, id),
    -- scene_seq 가 NULL 이면 검사하지 않는다
    CONSTRAINT content_revision_sources_scene_fk
        FOREIGN KEY (revision_id, scene_seq) REFERENCES scenes (revision_id, seq),
    -- NULL 이면 결과가 NULL 이라 통과한다
    CONSTRAINT content_revision_sources_template CHECK (
        num_nonnulls(template_id, template_version) IN (0, 2) AND template_version >= 1),
    CONSTRAINT content_revision_sources_model CHECK (
        (imported_from IS NULL AND num_nulls(provider, model) = 0)
        OR (imported_from IS NOT NULL AND num_nonnulls(provider, model) = 0)),
    -- 가져온 답변의 질문은 사람이 고쳤을 수 있어 템플릿이 없다(ADR-054)
    CONSTRAINT content_revision_sources_import CHECK (
        imported_from IS NULL OR num_nonnulls(template_id, template_version) = 0),
    CONSTRAINT content_revision_sources_format CHECK (
        provider ~ '^[A-Z][A-Z0-9_]*$'
        AND model ~ '^[A-Za-z0-9][A-Za-z0-9._:-]{0,63}$'
        AND imported_from ~ '^[A-Z][A-Z0-9_]+$')
);

-- V2 의 reject_row_change() 를 그대로 쓴다
CREATE TRIGGER content_revision_sources_append_only BEFORE UPDATE OR DELETE ON content_revision_sources
    FOR EACH ROW EXECUTE FUNCTION reject_row_change();
CREATE TRIGGER content_revision_sources_no_truncate BEFORE TRUNCATE ON content_revision_sources
    FOR EACH STATEMENT EXECUTE FUNCTION reject_row_change();
