-- 조사 회차에 내린 결정을 approvals 에 kind = 'EVIDENCE' 로 둔다 (#48, ADR-079). 아직 이 행을 쓰는 앱이 없다.
-- 이전 앱의 대본 승인 INSERT 는 topic_id 를 적지 않아 그대로 통과한다. 그 앱이 승인을 읽는 쿼리는 kind 로 거른다.
-- 잠금 하나를 5초 넘게 기다리면 모두 되돌리고 앱이 뜨지 않는다. 다시 기동하면 된다. 5초는 잠금마다 따로 센다.
-- 잠그면 커밋할 때까지 web_page_reads 와 claim_pack_seals 는 쓰기가, approvals 는 읽기까지 막힌다. 인덱스를 만들거나
-- 저장 중인 조사 회차를 기다리는 동안 승인을 읽는 요청까지 막지 않게 approvals 를 마지막에 잠근다
SET LOCAL lock_timeout = '5s';

-- 채널이 그 주소를 가장 최근에 성공해 읽은 버전을 찾는다(ReadPages.findCurrent). 있던 인덱스로는 채널의 읽기 기록을 모두
-- 훑는다. 근거 승인이 유효한지 볼 때마다 부를 쿼리다
CREATE INDEX web_page_reads_latest_idx ON web_page_reads (channel_id, url_hash, created_at DESC, id DESC)
    WHERE outcome = 'OK';

-- 아래 FK 가 잡을 잠금을 approvals 보다 먼저 잡는다
LOCK TABLE claim_pack_seals IN SHARE ROW EXCLUSIVE MODE;

ALTER TABLE approvals
    ADD COLUMN topic_id UUID,
    DROP CONSTRAINT approvals_kind,
    ADD CONSTRAINT approvals_kind CHECK (kind IN ('SCRIPT', 'EVIDENCE')),
    DROP CONSTRAINT approvals_subject,
    -- FK 는 컬럼 하나가 NULL 이면 검사하지 않는다. 종류마다 어느 컬럼이 비고 차는지 모두 적는다
    ADD CONSTRAINT approvals_subject CHECK (
        (kind = 'SCRIPT' AND revision_id IS NOT NULL AND subject_id = revision_id AND topic_id IS NULL)
        OR (kind = 'EVIDENCE' AND revision_id IS NULL AND topic_id IS NOT NULL AND subject_id = topic_id)),
    -- 근거 승인의 subject_version 은 조사 회차다. 그 채널의 그 주제에서 봉인한 회차만 받는다
    ADD CONSTRAINT approvals_evidence_fk FOREIGN KEY (channel_id, topic_id, subject_version)
        REFERENCES claim_pack_seals (channel_id, topic_id, research_revision);

-- 뒤의 회차가 이미 있으면 그 앞의 회차에는 결정하지 못한다. 없는 회차는 FK 가 거절한다.
-- 회차를 저장하는 쪽은 주제를 FOR UPDATE 로 잠근다. FOR SHARE 가 그 커밋을 기다리므로 다음 문장에서 새 회차가 보인다.
-- READ COMMITTED 에서만 그렇다. 스냅샷을 먼저 잡은 REPEATABLE READ 트랜잭션은 새 회차를 보지 못한다
CREATE FUNCTION reject_outdated_evidence_approval() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    PERFORM 1 FROM topics WHERE channel_id = NEW.channel_id AND id = NEW.topic_id FOR SHARE;
    IF EXISTS (
        SELECT 1 FROM claim_pack_seals
        WHERE channel_id = NEW.channel_id AND topic_id = NEW.topic_id AND research_revision > NEW.subject_version
    ) THEN
        RAISE EXCEPTION 'approvals_evidence_latest: research revision % is not the last one of its topic', NEW.subject_version
            USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER approvals_evidence_latest BEFORE INSERT ON approvals
    FOR EACH ROW WHEN (NEW.kind = 'EVIDENCE') EXECUTE FUNCTION reject_outdated_evidence_approval();
