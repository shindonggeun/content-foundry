-- 완성본(최종 영상)에 내린 승인과 반려 (#54, ADR-095). 공개 승인은 따로 적는다.
-- 이전 앱의 승인 INSERT 는 render_id 를 적지 않아 그대로 통과한다. 그 앱이 승인을 읽는 쿼리는 kind 로 거른다.
-- 잠금 하나를 5초 넘게 기다리면 모두 되돌리고 앱이 뜨지 않는다. 다시 기동하면 된다. 기다리는 동안과 커밋할 때까지 approvals 는
-- 읽기까지, renders 는 쓰기가 막힌다.
-- renders 를 먼저 잠그지 않는다. 완성본을 적는 worker 는 approvals 를 읽고 renders 에 넣으므로 거꾸로 잠그면 교착한다
SET LOCAL lock_timeout = '5s';

ALTER TABLE approvals
    -- 최종 영상 승인의 대상
    ADD COLUMN render_id UUID,
    DROP CONSTRAINT approvals_kind,
    ADD CONSTRAINT approvals_kind CHECK (kind IN ('SCRIPT', 'EVIDENCE', 'TOPIC', 'PRODUCTION', 'FINAL_VIDEO')),
    DROP CONSTRAINT approvals_subject,
    -- V37 의 세 가지에 render_id IS NULL 만 더하고 FINAL_VIDEO 를 덧붙였다
    ADD CONSTRAINT approvals_subject CHECK (
        (kind IN ('SCRIPT', 'PRODUCTION') AND revision_id IS NOT NULL AND subject_id = revision_id
            AND topic_id IS NULL AND approved_topic_id IS NULL AND render_id IS NULL)
        OR (kind = 'EVIDENCE' AND revision_id IS NULL AND topic_id IS NOT NULL AND subject_id = topic_id
            AND approved_topic_id IS NULL AND render_id IS NULL)
        -- 주제에는 버전이 없어 언제나 1 이다. 바뀐 주제는 subject_hash 로 구별한다
        OR (kind = 'TOPIC' AND revision_id IS NULL AND topic_id IS NULL
            AND approved_topic_id IS NOT NULL AND subject_id = approved_topic_id AND subject_version = 1
            AND render_id IS NULL)
        -- revision_id 를 비워 작업과 제작의 (channel_id, 승인 ID, revision_id) FK 가 이 행을 대본이나 제작의 승인으로 가리키지 못한다
        OR (kind = 'FINAL_VIDEO' AND revision_id IS NULL AND topic_id IS NULL AND approved_topic_id IS NULL
            AND render_id IS NOT NULL AND subject_id = render_id)),
    ADD CONSTRAINT approvals_render_fk FOREIGN KEY (channel_id, render_id) REFERENCES renders (channel_id, id);

-- 완성본에는 버전이 없어 subject_version 에 그 제작의 production_no 를 적는다. V24 의 active_approval 은 revision_id 로 콘텐츠를 찾아
-- 이 행에서는 채널만 보므로 콘텐츠의 보관도 여기서 막는다.
-- 지금 제작의 완성본인지, 본 것과 같은지는 contents 와 topics 를 잠근 앱이 본다
CREATE FUNCTION check_final_video_approval() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    content UUID;
BEGIN
    SELECT p.content_id INTO content
    FROM renders r JOIN productions p ON p.channel_id = r.channel_id AND p.id = r.production_id
    WHERE r.channel_id = NEW.channel_id AND r.id = NEW.render_id AND p.production_no = NEW.subject_version;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'approvals_follow_render: the approval needs a render of its channel and its production_no'
            USING ERRCODE = 'check_violation';
    END IF;
    PERFORM require_active_target(NEW.channel_id, content);
    RETURN NEW;
END;
$$;
CREATE TRIGGER approvals_follow_render BEFORE INSERT ON approvals
    FOR EACH ROW WHEN (NEW.kind = 'FINAL_VIDEO') EXECUTE FUNCTION check_final_video_approval();
