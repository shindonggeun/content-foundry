-- 대본 문구와 주장의 연결 (#48, ADR-076). revision 에 나중에 붙이는 묶음이라, 연결을 바꿔도 revision 과 장면은 그대로다.
-- 묶음 하나가 조사 회차 하나를 고정하고 그 revision 의 연결을 모두 담는다. 번호가 가장 큰 묶음이 지금 연결이다.
-- 있던 테이블에는 FK 가 가리킬 UNIQUE 만 더한다. 이전 앱은 새 테이블을 모르고, 그 앱의 쓰기는 그대로 통과한다.
-- contents 와 claim_pack_claims 는 읽기까지 막고 인덱스를 만들며, FK 는 가리키는 테이블의 쓰기를 막는다. 긴 트랜잭션을
-- 기다리는 동안 이전 앱의 요청이 끝없이 줄을 서지 않게, 잠금마다 5초를 넘기면 실패하고 모두 되돌린다. 다시 기동하면 된다.
-- 앱과 같은 순서로 contents 를 먼저 잠근다. 그 뒤의 테이블을 기다리는 동안과 인덱스를 만드는 동안에는 contents 를 읽는 요청도
-- 기다린다
SET LOCAL lock_timeout = '5s';

-- 묶음의 주제가 그 콘텐츠의 주제인지 FK 로 확인하는 데만 쓴다. id 가 PK 라 있던 행이 걸리지 않는다
ALTER TABLE contents ADD CONSTRAINT contents_channel_id_id_topic_id_key UNIQUE (channel_id, id, topic_id);
-- 연결한 주장과 버전이 그 회차에 있는지 FK 로 확인하는 데만 쓴다. 한 회차에서 claim_id 가 이미 유일해(V29) 있던 행이 걸리지 않는다
ALTER TABLE claim_pack_claims ADD CONSTRAINT claim_pack_claims_claim_version_key
    UNIQUE (channel_id, topic_id, research_revision, claim_id, claim_version);

CREATE TABLE revision_claim_sets (
    revision_id UUID NOT NULL,
    -- revision 마다 1부터 하나씩 오른다. contents 행을 잠근 뒤에 매긴다
    set_no INTEGER NOT NULL,
    channel_id UUID NOT NULL,
    content_id UUID NOT NULL,
    topic_id UUID NOT NULL,
    research_revision INTEGER NOT NULL,
    -- 문구는 제목과 장면 60개의 내레이션, 자막까지 121개이고 하나에 주장을 10개까지 잇는다. 0이면 연결을 모두 지운 것이다
    entry_count SMALLINT NOT NULL,
    -- claim-links-v1. 규칙은 앱의 claimLinksHash 에 있고 DB 는 형식만 본다
    links_hash VARCHAR(64) NOT NULL,
    -- LINKED 는 사람이 저장했고, CARRIED 는 새 revision 을 저장할 때 앞 revision 에서 이어졌다. 해시에 넣지 않는다
    origin VARCHAR(8) NOT NULL,
    created_by UUID NOT NULL REFERENCES users (id),
    trace_id VARCHAR(128) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (revision_id, set_no),
    -- 연결이 묶음과 같은 채널 · 주제 · 조사 회차를 가리키게 한다
    CONSTRAINT revision_claim_sets_research_key UNIQUE (revision_id, set_no, channel_id, topic_id, research_revision),
    CONSTRAINT revision_claim_sets_revision_fk FOREIGN KEY (content_id, revision_id)
        REFERENCES content_revisions (content_id, id),
    CONSTRAINT revision_claim_sets_content_fk FOREIGN KEY (channel_id, content_id, topic_id)
        REFERENCES contents (channel_id, id, topic_id),
    -- 봉인한 회차만 받는다
    CONSTRAINT revision_claim_sets_research_fk FOREIGN KEY (channel_id, topic_id, research_revision)
        REFERENCES claim_pack_seals (channel_id, topic_id, research_revision),
    CONSTRAINT revision_claim_sets_entry_count CHECK (entry_count BETWEEN 0 AND 1210),
    CONSTRAINT revision_claim_sets_hash_format CHECK (links_hash ~ '^[0-9a-f]{64}$'),
    CONSTRAINT revision_claim_sets_origin CHECK (origin IN ('LINKED', 'CARRIED')),
    -- 이어지는 것은 새 revision 의 첫 묶음뿐이다
    CONSTRAINT revision_claim_sets_carried_first CHECK (origin <> 'CARRIED' OR set_no = 1)
);

-- 묶음은 콘텐츠의 현재 revision 에, 앞 번호 바로 다음으로만 붙인다. 다른 채널의 콘텐츠와 없는 콘텐츠는 지난 revision 과
-- 같은 말로 거절한다. require_active_target(V24) 은 보관한 대상을 CF001 로 거절하고 contents 를 FOR SHARE 로 잠근다.
-- 그래서 편집이 끼어들면 끝나기를 기다렸다가 바뀐 행을 보고, 이 트랜잭션이 끝날 때까지 현재 revision 이 바뀌지 않는다
CREATE FUNCTION check_claim_set_start() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    PERFORM require_active_target(NEW.channel_id, NEW.content_id);
    IF NOT EXISTS (
        SELECT 1 FROM contents
        WHERE channel_id = NEW.channel_id AND id = NEW.content_id AND current_revision_id = NEW.revision_id
    ) THEN
        RAISE EXCEPTION 'revision_claim_sets_on_current: claims are linked to the current revision of the content only'
            USING ERRCODE = 'check_violation';
    END IF;
    -- 같은 번호를 동시에 넣으면 여기를 함께 지나도 기본 키가 하나만 받는다
    IF NEW.set_no IS DISTINCT FROM
        (SELECT COALESCE(max(set_no), 0) + 1 FROM revision_claim_sets WHERE revision_id = NEW.revision_id) THEN
        RAISE EXCEPTION 'revision_claim_sets_in_order: set % does not follow the last set of its revision', NEW.set_no
            USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER revision_claim_sets_start BEFORE INSERT ON revision_claim_sets
    FOR EACH ROW EXECUTE FUNCTION check_claim_set_start();

-- 문구 하나에 주장 하나를 잇거나, 그 문구가 사실 주장이 아니라고 적는다. 행이 없는 문구는 미연결이다
CREATE TABLE revision_claims (
    revision_id UUID NOT NULL,
    set_no INTEGER NOT NULL,
    -- 1..entry_count 를 하나씩 채운다
    entry_no SMALLINT NOT NULL,
    channel_id UUID NOT NULL,
    topic_id UUID NOT NULL,
    research_revision INTEGER NOT NULL,
    target VARCHAR(12) NOT NULL,
    -- 제목이면 NULL
    scene_seq SMALLINT,
    claim_id UUID,
    claim_version INTEGER,
    no_claim_reason VARCHAR(12),
    PRIMARY KEY (revision_id, set_no, entry_no),
    -- 한 문구에 같은 주장을 두 번 잇거나 주장이 없다고 두 번 적지 못한다
    CONSTRAINT revision_claims_phrase_claim_key UNIQUE NULLS NOT DISTINCT (revision_id, set_no, target, scene_seq, claim_id),
    CONSTRAINT revision_claims_set_fk FOREIGN KEY (revision_id, set_no, channel_id, topic_id, research_revision)
        REFERENCES revision_claim_sets (revision_id, set_no, channel_id, topic_id, research_revision),
    -- scene_seq 가 NULL 이면 검사하지 않는다
    CONSTRAINT revision_claims_scene_fk FOREIGN KEY (revision_id, scene_seq) REFERENCES scenes (revision_id, seq),
    -- claim_id 와 claim_version 이 NULL 이면 검사하지 않는다
    CONSTRAINT revision_claims_claim_fk FOREIGN KEY (channel_id, topic_id, research_revision, claim_id, claim_version)
        REFERENCES claim_pack_claims (channel_id, topic_id, research_revision, claim_id, claim_version),
    CONSTRAINT revision_claims_entry_no CHECK (entry_no >= 1),
    CONSTRAINT revision_claims_target CHECK (target IN ('TITLE', 'NARRATION', 'CAPTION')),
    CONSTRAINT revision_claims_place CHECK ((target = 'TITLE') = (scene_seq IS NULL)),
    CONSTRAINT revision_claims_mark CHECK (
        num_nonnulls(claim_id, claim_version) IN (0, 2) AND num_nonnulls(claim_id, no_claim_reason) = 1),
    -- NULL 이면 결과가 NULL 이라 통과한다
    CONSTRAINT revision_claims_reason CHECK (
        no_claim_reason IN ('OPINION', 'QUESTION', 'ASSUMPTION', 'ANALOGY', 'DIRECTION'))
);

-- 연결은 묶음이 정한 자리에만 넣는다. 다른 트랜잭션이 아직 커밋하지 않은 묶음은 보이지 않아 여기서 거절된다
CREATE FUNCTION reject_claim_outside_set() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM revision_claim_sets
        WHERE revision_id = NEW.revision_id AND set_no = NEW.set_no AND NEW.entry_no <= entry_count
    ) THEN
        RAISE EXCEPTION 'revision_claims_fit_set: entry % has no place in its set', NEW.entry_no
            USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER revision_claims_fit_set BEFORE INSERT ON revision_claims
    FOR EACH ROW EXECUTE FUNCTION reject_claim_outside_set();

-- 묶음을 만든 트랜잭션이 커밋할 때 자리가 모두 차 있어야 한다. 그래서 커밋한 뒤에는 앞의 트리거나 기본 키가 추가를 막는다.
-- 한 문구에 주장과 '주장 없음'이 함께 있거나 주장이 10개를 넘는 것은 행 하나만 보아서는 알 수 없어 여기서 본다
CREATE FUNCTION reject_incomplete_claim_set() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF (SELECT count(*) FROM revision_claims WHERE revision_id = NEW.revision_id AND set_no = NEW.set_no)
        <> NEW.entry_count THEN
        RAISE EXCEPTION 'revision_claim_sets_complete: set % needs % entries', NEW.set_no, NEW.entry_count
            USING ERRCODE = 'check_violation';
    END IF;
    IF EXISTS (
        SELECT 1 FROM revision_claims WHERE revision_id = NEW.revision_id AND set_no = NEW.set_no
        GROUP BY target, scene_seq HAVING count(claim_id) > 0 AND count(no_claim_reason) > 0
    ) THEN
        RAISE EXCEPTION 'revision_claim_sets_one_answer: a phrase of set % has both a claim and a reason for none', NEW.set_no
            USING ERRCODE = 'check_violation';
    END IF;
    IF EXISTS (
        SELECT 1 FROM revision_claims WHERE revision_id = NEW.revision_id AND set_no = NEW.set_no
        GROUP BY target, scene_seq HAVING count(claim_id) > 10
    ) THEN
        RAISE EXCEPTION 'revision_claim_sets_phrase_limit: a phrase of set % has more than 10 claims', NEW.set_no
            USING ERRCODE = 'check_violation';
    END IF;
    RETURN NULL;
END;
$$;
CREATE CONSTRAINT TRIGGER revision_claim_sets_complete AFTER INSERT ON revision_claim_sets
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION reject_incomplete_claim_set();

-- V2 의 reject_row_change() 를 그대로 쓴다. 행 트리거는 TRUNCATE 에 실행되지 않으므로 따로 막는다
CREATE TRIGGER revision_claim_sets_append_only BEFORE UPDATE OR DELETE ON revision_claim_sets
    FOR EACH ROW EXECUTE FUNCTION reject_row_change();
CREATE TRIGGER revision_claim_sets_no_truncate BEFORE TRUNCATE ON revision_claim_sets
    FOR EACH STATEMENT EXECUTE FUNCTION reject_row_change();
CREATE TRIGGER revision_claims_append_only BEFORE UPDATE OR DELETE ON revision_claims
    FOR EACH ROW EXECUTE FUNCTION reject_row_change();
CREATE TRIGGER revision_claims_no_truncate BEFORE TRUNCATE ON revision_claims
    FOR EACH STATEMENT EXECUTE FUNCTION reject_row_change();
