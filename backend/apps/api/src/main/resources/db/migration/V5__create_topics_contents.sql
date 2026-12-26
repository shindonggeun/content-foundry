-- 주제, 콘텐츠, revision, 장면.
-- revision 과 장면은 추가만 한다. 내용을 바꾸려면 새 revision 을 만든다.
-- jobs · approvals 가 이 테이블을 가리키는 컬럼과 복합 FK 는 그 대상을 처음 쓰는 migration 이 더한다(ADR-036).

CREATE TABLE topics (
    id UUID PRIMARY KEY,
    channel_id UUID NOT NULL REFERENCES channels (id),
    title VARCHAR(200) NOT NULL,
    brief VARCHAR(4000),
    status VARCHAR(24) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    -- 콘텐츠가 (channel_id, topic_id) 복합 FK 로 채널 경계를 지킨다
    CONSTRAINT topics_channel_id_id_key UNIQUE (channel_id, id),
    -- brief 가 NULL 이면 결과가 NULL 이라 통과한다. 빈 문자열과 공백만 있는 값은 거절한다
    CONSTRAINT topics_text_not_blank CHECK (title ~ '\S' AND brief ~ '\S'),
    CONSTRAINT topics_status CHECK (status IN (
        'DISCOVERED', 'TRIAGED', 'APPROVED_FOR_RESEARCH', 'RESEARCHING',
        'RESEARCH_READY', 'VERIFIED_FOR_SCRIPT', 'HOLD', 'REJECTED'))
);

CREATE TABLE contents (
    id UUID PRIMARY KEY,
    channel_id UUID NOT NULL REFERENCES channels (id),
    topic_id UUID NOT NULL,
    state VARCHAR(32) NOT NULL,
    -- revision 이 아직 없으면 NULL 이다. FK 는 content_revisions 를 만든 뒤 아래에서 건다
    current_revision_id UUID,
    -- 이 행을 바꿀 때마다 1 씩 올린다. 편집 충돌 검사(If-Match)와 ETag 가 쓰고, revision_no 와는 다른 값이다
    version INTEGER NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    -- revision 이 (channel_id, content_id) 복합 FK 로 채널 경계를 지킨다
    CONSTRAINT contents_channel_id_id_key UNIQUE (channel_id, id),
    CONSTRAINT contents_topic_fk FOREIGN KEY (channel_id, topic_id) REFERENCES topics (channel_id, id),
    CONSTRAINT contents_version CHECK (version >= 1),
    CONSTRAINT contents_state CHECK (state IN (
        'DRAFT', 'RESEARCH_READY', 'CLAIMS_VERIFIED', 'SCRIPT_READY', 'AWAITING_SCRIPT_REVIEW',
        'ASSETS_PENDING', 'RENDER_READY', 'RENDERING', 'REVIEW_REQUIRED', 'APPROVED',
        'UPLOAD_PRIVATE_PENDING', 'PRIVATE_UPLOADED', 'PUBLISH_APPROVAL_REQUIRED', 'SCHEDULED', 'PUBLISHED',
        'BLOCKED', 'CANCELLED', 'CORRECTION_REQUIRED'))
);
-- 채널의 콘텐츠 목록: 최근에 만든 것부터, 같은 시각은 id 로 가른다
CREATE INDEX contents_channel_created_idx ON contents (channel_id, created_at DESC, id DESC);

CREATE TABLE content_revisions (
    id UUID PRIMARY KEY,
    channel_id UUID NOT NULL,
    content_id UUID NOT NULL,
    revision_no INTEGER NOT NULL,
    title VARCHAR(100) NOT NULL,
    -- 장면은 seq 1..scene_count 를 하나씩 채운다
    scene_count SMALLINT NOT NULL,
    content_hash VARCHAR(64) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT content_revisions_content_fk
        FOREIGN KEY (channel_id, content_id) REFERENCES contents (channel_id, id),
    CONSTRAINT content_revisions_content_revision_no_key UNIQUE (content_id, revision_no),
    -- 장면이 (channel_id, revision_id) 복합 FK 로 채널 경계를 지킨다
    CONSTRAINT content_revisions_channel_id_id_key UNIQUE (channel_id, id),
    -- contents.current_revision_id 가 같은 콘텐츠의 revision 만 가리키게 한다
    CONSTRAINT content_revisions_content_id_id_key UNIQUE (content_id, id),
    CONSTRAINT content_revisions_revision_no CHECK (revision_no >= 1),
    CONSTRAINT content_revisions_title_not_blank CHECK (title ~ '\S'),
    CONSTRAINT content_revisions_scene_count CHECK (scene_count BETWEEN 1 AND 60),
    CONSTRAINT content_revisions_hash_format CHECK (content_hash ~ '^[0-9a-f]{64}$')
);

ALTER TABLE contents ADD CONSTRAINT contents_current_revision_fk
    FOREIGN KEY (id, current_revision_id) REFERENCES content_revisions (content_id, id);

CREATE TABLE scenes (
    id UUID PRIMARY KEY,
    channel_id UUID NOT NULL,
    revision_id UUID NOT NULL,
    seq SMALLINT NOT NULL,
    -- 목표 길이. 실제 길이는 음성을 만든 뒤 정해진다
    duration_ms INTEGER NOT NULL,
    narration VARCHAR(1000) NOT NULL,
    caption VARCHAR(500) NOT NULL,
    image_prompt VARCHAR(2000),
    video_prompt VARCHAR(2000),
    CONSTRAINT scenes_revision_fk FOREIGN KEY (channel_id, revision_id) REFERENCES content_revisions (channel_id, id),
    CONSTRAINT scenes_revision_seq_key UNIQUE (revision_id, seq),
    CONSTRAINT scenes_seq CHECK (seq >= 1),
    CONSTRAINT scenes_duration CHECK (duration_ms BETWEEN 1 AND 60000),
    -- 프롬프트가 NULL 이면 결과가 NULL 이라 통과한다. 빈 문자열과 공백만 있는 값은 거절한다
    CONSTRAINT scenes_text_not_blank CHECK (
        narration ~ '\S' AND caption ~ '\S' AND image_prompt ~ '\S' AND video_prompt ~ '\S')
);

-- 장면은 revision 이 정한 자리(1..scene_count)에만 넣는다. 자리가 다 차면 scenes_revision_seq_key 가 막는다
CREATE FUNCTION reject_scene_outside_revision() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.seq > (SELECT scene_count FROM content_revisions WHERE id = NEW.revision_id) THEN
        RAISE EXCEPTION 'scenes_seq_within_revision: seq % is past the scene count', NEW.seq
            USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER scenes_seq_within_revision BEFORE INSERT ON scenes
    FOR EACH ROW EXECUTE FUNCTION reject_scene_outside_revision();

-- revision 을 만든 트랜잭션이 커밋할 때 장면이 모두 있어야 한다. 그래서 커밋된 revision 에는 빈 자리가 없다.
-- revision 과 장면을 CTE 한 문장으로 넣으면 위 트리거가 revision 을 보지 못하므로 마지막 자리도 센다
CREATE FUNCTION reject_incomplete_revision() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF (SELECT (count(*), max(seq)) FROM scenes WHERE revision_id = NEW.id)
        IS DISTINCT FROM (NEW.scene_count::bigint, NEW.scene_count) THEN
        RAISE EXCEPTION 'content_revisions_scenes_complete: revision % needs % scenes', NEW.id, NEW.scene_count
            USING ERRCODE = 'check_violation';
    END IF;
    RETURN NULL;
END;
$$;
CREATE CONSTRAINT TRIGGER content_revisions_scenes_complete AFTER INSERT ON content_revisions
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION reject_incomplete_revision();

-- V2 의 reject_row_change() 를 그대로 쓴다. 행 트리거는 TRUNCATE 에 실행되지 않으므로 따로 막는다
CREATE TRIGGER content_revisions_append_only BEFORE UPDATE OR DELETE ON content_revisions
    FOR EACH ROW EXECUTE FUNCTION reject_row_change();
CREATE TRIGGER content_revisions_no_truncate BEFORE TRUNCATE ON content_revisions
    FOR EACH STATEMENT EXECUTE FUNCTION reject_row_change();
CREATE TRIGGER scenes_append_only BEFORE UPDATE OR DELETE ON scenes
    FOR EACH ROW EXECUTE FUNCTION reject_row_change();
CREATE TRIGGER scenes_no_truncate BEFORE TRUNCATE ON scenes
    FOR EACH STATEMENT EXECUTE FUNCTION reject_row_change();
