-- 대본 승인은 revision 을, revision 을 다루는 작업은 그 revision 과 승인을 가리킨다(ADR-058).
-- V2 와 V5 가 미뤄 둔 컬럼과 CHECK, 복합 FK 다. 작업을 만드는 쪽은 이 컬럼을 처음 쓰는 이슈가 더한다.
-- 세 테이블을 잠근다. 긴 트랜잭션을 기다리는 동안 이전 앱의 요청이 줄을 서지 않게, 테이블마다 5초 안에 잠그지 못하면
-- 실패한다. 다시 기동하면 된다. 가장 바쁜 jobs 를 먼저 잠가, 기다리는 동안 콘텐츠 조회까지 막지 않는다
SET LOCAL lock_timeout = '5s';
LOCK TABLE jobs, approvals, content_revisions IN ACCESS EXCLUSIVE MODE;

-- 이 migration 전에는 승인을 저장하는 코드가 없었다. 행이 있으면 revision 과 순번을 짐작해 채우지 않고 멈춘다
DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM approvals) THEN
        RAISE EXCEPTION 'approvals_not_empty: V20 cannot tell which revision the existing approvals belong to'
            USING ERRCODE = 'object_not_in_prerequisite_state';
    END IF;
END;
$$;

-- 승인과 작업의 subject_version 이 그 revision 의 순번과 같게 한다
ALTER TABLE content_revisions
    ADD CONSTRAINT content_revisions_channel_id_id_revision_no_key UNIQUE (channel_id, id, revision_no);

ALTER TABLE approvals
    ADD COLUMN revision_id UUID,
    -- 같은 대상에 내린 결정의 순번. 가장 큰 것이 마지막 결정이다. contents 행을 잠근 뒤에 매긴다
    ADD COLUMN decision_no INTEGER NOT NULL,
    ADD CONSTRAINT approvals_subject CHECK (kind = 'SCRIPT' AND revision_id IS NOT NULL AND subject_id = revision_id),
    ADD CONSTRAINT approvals_decision_no CHECK (decision_no >= 1),
    ADD CONSTRAINT approvals_subject_decision_no_key UNIQUE (kind, subject_id, decision_no),
    ADD CONSTRAINT approvals_revision_fk
        FOREIGN KEY (channel_id, revision_id, subject_version) REFERENCES content_revisions (channel_id, id, revision_no),
    -- 작업이 다른 revision 의 승인을 가리키지 못하게 한다
    ADD CONSTRAINT approvals_channel_id_id_revision_id_key UNIQUE (channel_id, id, revision_id);

-- 이전 앱은 두 컬럼을 적지 않고 CHANNEL 작업만 만든다. 그 INSERT 와 이미 있는 행은 그대로 통과한다
ALTER TABLE jobs
    ADD COLUMN revision_id UUID,
    ADD COLUMN script_approval_id UUID,
    DROP CONSTRAINT jobs_subject,
    -- FK 는 컬럼 하나가 NULL 이면 검사하지 않는다. 종류마다 어느 컬럼이 비고 차는지 모두 적는다
    ADD CONSTRAINT jobs_subject CHECK (
        (subject_type = 'CHANNEL' AND subject_id = channel_id
            AND revision_id IS NULL AND script_approval_id IS NULL)
        OR (subject_type = 'REVISION' AND revision_id IS NOT NULL AND subject_id = revision_id
            AND script_approval_id IS NOT NULL)),
    ADD CONSTRAINT jobs_revision_fk
        FOREIGN KEY (channel_id, revision_id, subject_version) REFERENCES content_revisions (channel_id, id, revision_no),
    ADD CONSTRAINT jobs_script_approval_fk
        FOREIGN KEY (channel_id, script_approval_id, revision_id) REFERENCES approvals (channel_id, id, revision_id);
CREATE INDEX jobs_revision_created_idx ON jobs (revision_id, created_at) WHERE revision_id IS NOT NULL;
-- 채널의 작업 목록: 최근에 만든 것부터, 같은 시각은 id 로 가른다
CREATE INDEX jobs_channel_created_idx ON jobs (channel_id, created_at DESC, id DESC);
