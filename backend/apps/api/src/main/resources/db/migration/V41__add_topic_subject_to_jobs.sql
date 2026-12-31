-- 주제가 대상인 작업(#48, ADR-036). 조사 작업이 처음 쓴다.
-- jobs 는 읽기까지 막는다. 긴 트랜잭션을 기다리는 동안 이전 앱의 요청이 줄을 서지 않게 5초 안에 잠그지 못하면 실패한다.
-- 다시 기동하면 된다. 가장 바쁜 jobs 를 먼저 잠근다(V20, V37 과 같은 순서).
-- 발굴도 jobs 를 잠근 뒤 topics 에 쓰므로 순서를 바꾸면 교착이 된다
SET LOCAL lock_timeout = '5s';
LOCK TABLE jobs IN ACCESS EXCLUSIVE MODE;
LOCK TABLE topics IN SHARE ROW EXCLUSIVE MODE;

-- 이전 앱은 topic_id 를 적지 않고 CHANNEL 과 REVISION 작업만 만든다. 그 INSERT 와 이미 있는 행은 그대로 통과한다
ALTER TABLE jobs
    ADD COLUMN topic_id UUID,
    DROP CONSTRAINT jobs_subject,
    -- FK 는 컬럼 하나가 NULL 이면 검사하지 않는다. 종류마다 어느 컬럼이 비고 차는지 모두 적는다
    -- 주제가 없는 조사 작업은 아래의 유일 인덱스를 피해 가므로 받지 않는다
    ADD CONSTRAINT jobs_subject CHECK ((type <> 'TOPIC_RESEARCH' OR subject_type = 'TOPIC') AND (
        (subject_type = 'CHANNEL' AND subject_id = channel_id
            AND revision_id IS NULL AND script_approval_id IS NULL AND topic_id IS NULL)
        OR (subject_type = 'REVISION' AND revision_id IS NOT NULL AND subject_id = revision_id
            AND script_approval_id IS NOT NULL AND topic_id IS NULL)
        OR (subject_type = 'TOPIC' AND topic_id IS NOT NULL AND subject_id = topic_id
            AND revision_id IS NULL AND script_approval_id IS NULL))),
    -- 주제 작업의 subject_version 은 접수할 때 가장 최근 조사 회차이고, 조사한 적이 없으면 0 이다. 0 회차의 봉인 행은 없어
    -- claim_pack_seals 를 가리키지 않고 주제만 가리킨다
    ADD CONSTRAINT jobs_topic_fk FOREIGN KEY (channel_id, topic_id) REFERENCES topics (channel_id, id);
-- 주제의 작업 목록: 최근에 만든 것부터, 같은 시각은 id 로 가른다
CREATE INDEX jobs_topic_created_idx ON jobs (topic_id, created_at DESC, id DESC) WHERE topic_id IS NOT NULL;
-- 주제마다 끝나지 않은 조사 작업은 하나다. NEEDS_RECONCILIATION 과 BLOCKED 도 끝나지 않은 것이다. 새로 접수할 때만이 아니라
-- FAILED 작업을 다시 열 때도 막는다
CREATE UNIQUE INDEX jobs_open_topic_research_key ON jobs (topic_id)
    WHERE type = 'TOPIC_RESEARCH' AND status NOT IN ('SUCCEEDED', 'FAILED', 'CANCELLED');
