-- 1차 확인 한 번으로 묶는 승인 네 건과 제작, 그 제작의 완성본 (#53, ADR-083). 아직 이 행을 쓰는 앱이 없다.
-- 이전 앱의 승인 INSERT 는 approved_topic_id 를 적지 않아 그대로 통과한다. 그 앱이 승인을 읽는 쿼리는 kind 로 거른다.
-- 잠금 하나를 5초 넘게 기다리면 모두 되돌리고 앱이 뜨지 않는다. 다시 기동하면 된다. 5초는 잠금마다 따로 센다.
-- 커밋할 때까지 approvals 는 읽기까지, 아래 테이블은 쓰기가 막힌다. 새 FK 가 잡을 잠금을 가장 바쁜 jobs 부터 먼저 잡고,
-- 기다리는 동안 승인을 읽는 요청까지 막지 않게 approvals 를 마지막에 잠근다
SET LOCAL lock_timeout = '5s';
LOCK TABLE jobs, channels, topics, contents, content_revisions, assets IN SHARE ROW EXCLUSIVE MODE;

ALTER TABLE approvals
    -- 주제 승인의 대상. topic_id 는 봉인한 조사 회차를 가리키는 approvals_evidence_fk 가 써서 따로 둔다
    ADD COLUMN approved_topic_id UUID,
    DROP CONSTRAINT approvals_kind,
    ADD CONSTRAINT approvals_kind CHECK (kind IN ('SCRIPT', 'EVIDENCE', 'TOPIC', 'PRODUCTION')),
    DROP CONSTRAINT approvals_subject,
    -- FK 는 컬럼 하나가 NULL 이면 검사하지 않는다. 종류마다 어느 컬럼이 비고 차는지 모두 적는다.
    -- 제작 승인은 대본 승인처럼 revision 을 가리키고, 확인한 제작의 내용은 subject_hash 가 묶는다
    ADD CONSTRAINT approvals_subject CHECK (
        (kind IN ('SCRIPT', 'PRODUCTION') AND revision_id IS NOT NULL AND subject_id = revision_id
            AND topic_id IS NULL AND approved_topic_id IS NULL)
        OR (kind = 'EVIDENCE' AND revision_id IS NULL AND topic_id IS NOT NULL AND subject_id = topic_id
            AND approved_topic_id IS NULL)
        -- 주제에는 버전이 없어 언제나 1 이다. 바뀐 주제는 subject_hash 로 구별한다
        OR (kind = 'TOPIC' AND revision_id IS NULL AND topic_id IS NULL
            AND approved_topic_id IS NOT NULL AND subject_id = approved_topic_id AND subject_version = 1)),
    ADD CONSTRAINT approvals_topic_fk FOREIGN KEY (channel_id, approved_topic_id) REFERENCES topics (channel_id, id),
    -- revision 이 없는 승인도 채널과 함께 가리키게 한다
    ADD CONSTRAINT approvals_channel_id_id_key UNIQUE (channel_id, id);

-- 1차 확인을 접수한 제작. 콘텐츠에서 production_no 가 가장 큰 것이 지금 제작이다
CREATE TABLE productions (
    id UUID PRIMARY KEY,
    channel_id UUID NOT NULL,
    content_id UUID NOT NULL,
    revision_id UUID NOT NULL,
    -- contents 행을 잠근 뒤에 매긴다
    production_no INTEGER NOT NULL,
    topic_approval_id UUID NOT NULL,
    evidence_approval_id UUID NOT NULL,
    script_approval_id UUID NOT NULL,
    production_approval_id UUID NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT productions_channel_id_id_key UNIQUE (channel_id, id),
    CONSTRAINT productions_content_no_key UNIQUE (content_id, production_no),
    -- 같은 승인 네 건을 두 번 접수해도 제작은 하나다
    CONSTRAINT productions_approvals_key
        UNIQUE (production_approval_id, script_approval_id, evidence_approval_id, topic_approval_id),
    CONSTRAINT productions_no CHECK (production_no >= 1),
    CONSTRAINT productions_content_fk FOREIGN KEY (channel_id, content_id) REFERENCES contents (channel_id, id),
    CONSTRAINT productions_revision_fk FOREIGN KEY (content_id, revision_id) REFERENCES content_revisions (content_id, id),
    CONSTRAINT productions_topic_approval_fk FOREIGN KEY (channel_id, topic_approval_id) REFERENCES approvals (channel_id, id),
    CONSTRAINT productions_evidence_approval_fk FOREIGN KEY (channel_id, evidence_approval_id) REFERENCES approvals (channel_id, id),
    CONSTRAINT productions_script_approval_fk FOREIGN KEY (channel_id, script_approval_id, revision_id)
        REFERENCES approvals (channel_id, id, revision_id),
    CONSTRAINT productions_production_approval_fk FOREIGN KEY (channel_id, production_approval_id, revision_id)
        REFERENCES approvals (channel_id, id, revision_id)
);

-- FK 는 승인의 종류와 결정, 주제를 보지 못한다. 그 승인이 마지막 결정인지는 contents 와 topics 를 잠근 앱이 본다.
-- 있는 승인만 묶는 제작은 approvals 의 active_approval 을 거치지 않으므로 보관도 여기서 막는다
CREATE FUNCTION check_production_approvals() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    PERFORM require_active_target(NEW.channel_id, NEW.content_id);
    IF (SELECT count(*) FROM contents c JOIN approvals a ON a.channel_id = c.channel_id AND a.decision = 'APPROVE'
        WHERE c.channel_id = NEW.channel_id AND c.id = NEW.content_id AND (
            (a.id = NEW.topic_approval_id AND a.kind = 'TOPIC' AND a.approved_topic_id = c.topic_id)
            OR (a.id = NEW.evidence_approval_id AND a.kind = 'EVIDENCE' AND a.topic_id = c.topic_id)
            OR (a.id = NEW.script_approval_id AND a.kind = 'SCRIPT')
            OR (a.id = NEW.production_approval_id AND a.kind = 'PRODUCTION'))) <> 4
    THEN
        RAISE EXCEPTION 'productions_follow_approvals: the production needs four approvals of its topic and revision'
            USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER productions_follow_approvals BEFORE INSERT ON productions
    FOR EACH ROW EXECUTE FUNCTION check_production_approvals();

-- 제작의 완성본. 성공한 것만 적고, 실패는 jobs 에 남는다
CREATE TABLE renders (
    id UUID PRIMARY KEY,
    channel_id UUID NOT NULL,
    production_id UUID NOT NULL,
    -- 완성본을 기록한 작업
    job_id UUID NOT NULL,
    asset_id UUID NOT NULL,
    -- 렌더 실행기에 넣은 타임라인 JSON 의 SHA-256
    timeline_sha256 VARCHAR(64) NOT NULL,
    -- 렌더 실행기가 완성본을 검사하고 남긴 기록
    check_record JSONB NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT renders_channel_id_id_key UNIQUE (channel_id, id),
    CONSTRAINT renders_production_key UNIQUE (production_id),
    CONSTRAINT renders_job_key UNIQUE (job_id),
    CONSTRAINT renders_asset_key UNIQUE (asset_id),
    CONSTRAINT renders_timeline_sha256_format CHECK (timeline_sha256 ~ '^[0-9a-f]{64}$'),
    CONSTRAINT renders_check_record CHECK (jsonb_typeof(check_record) = 'object'),
    CONSTRAINT renders_production_fk FOREIGN KEY (channel_id, production_id) REFERENCES productions (channel_id, id),
    CONSTRAINT renders_job_fk FOREIGN KEY (channel_id, job_id) REFERENCES jobs (channel_id, id),
    CONSTRAINT renders_asset_fk FOREIGN KEY (channel_id, asset_id) REFERENCES assets (channel_id, id)
);

-- 다른 승인으로 만든 작업의 결과나 확정하지 않은 파일을 완성본으로 적지 못하게 한다. READY 인 파일은 다시 바뀌지 않아 잠그지 않는다.
-- 이 제작이 지금도 유효한지는 contents 를 잠근 앱이 본다
CREATE FUNCTION check_render_source() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM productions p JOIN jobs j ON j.channel_id = p.channel_id
        WHERE p.channel_id = NEW.channel_id AND p.id = NEW.production_id AND j.id = NEW.job_id
          AND j.type = 'RENDER_FINAL' AND j.revision_id = p.revision_id AND j.script_approval_id = p.script_approval_id
    ) THEN
        RAISE EXCEPTION 'renders_follow_production: the job does not render this production' USING ERRCODE = 'check_violation';
    END IF;
    IF NOT EXISTS (
        SELECT 1 FROM assets
        WHERE channel_id = NEW.channel_id AND id = NEW.asset_id AND media_type = 'video/mp4' AND status = 'READY'
    ) THEN
        RAISE EXCEPTION 'renders_asset_is_video: the render needs a READY MP4 file' USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER renders_follow_production BEFORE INSERT ON renders
    FOR EACH ROW EXECUTE FUNCTION check_render_source();

CREATE TRIGGER productions_append_only BEFORE UPDATE OR DELETE ON productions
    FOR EACH ROW EXECUTE FUNCTION reject_row_change();
CREATE TRIGGER productions_no_truncate BEFORE TRUNCATE ON productions
    FOR EACH STATEMENT EXECUTE FUNCTION reject_row_change();
CREATE TRIGGER renders_append_only BEFORE UPDATE OR DELETE ON renders
    FOR EACH ROW EXECUTE FUNCTION reject_row_change();
CREATE TRIGGER renders_no_truncate BEFORE TRUNCATE ON renders
    FOR EACH STATEMENT EXECUTE FUNCTION reject_row_change();
