-- 보관은 표시와 새 작업의 접수만 바꾼다. 기존 FK와 승인·비용·파일 기록은 유지한다.
SET LOCAL lock_timeout = '5s';
ALTER TABLE channels ADD COLUMN archived_at TIMESTAMPTZ;
ALTER TABLE contents ADD COLUMN archived_at TIMESTAMPTZ;

-- 보관 쪽의 FOR NO KEY UPDATE와 충돌한다. FK의 KEY SHARE만으로는 보관을 막지 못한다.
-- CF001은 보관으로 거절한 경우에만 쓰며 제약 위반(23)과 구별한다.
CREATE FUNCTION require_active_target(ch UUID, target UUID) RETURNS void
LANGUAGE plpgsql AS $$
DECLARE
    archived TIMESTAMPTZ;
BEGIN
    SELECT archived_at INTO archived FROM channels WHERE id = ch FOR SHARE;
    IF archived IS NOT NULL THEN
        RAISE EXCEPTION 'archived channel' USING ERRCODE = 'CF001';
    END IF;
    IF target IS NOT NULL THEN
        SELECT archived_at INTO archived FROM contents WHERE channel_id = ch AND id = target FOR SHARE;
        IF archived IS NOT NULL THEN
            RAISE EXCEPTION 'archived content' USING ERRCODE = 'CF001';
        END IF;
    END IF;
END;
$$;

-- 수동·예약·재배정 경로가 같은 경계에서 검사한다. 완료·정산처럼 기존 작업을 닫는 변경은 허용한다.
CREATE FUNCTION check_archive_on_start() RETURNS trigger
LANGUAGE plpgsql AS $$
DECLARE
    ch UUID;
    target UUID;
BEGIN
    IF TG_TABLE_NAME = 'provider_requests' THEN
        SELECT j.channel_id, r.content_id INTO ch, target
          FROM jobs j LEFT JOIN content_revisions r ON r.id = j.revision_id
         WHERE j.id = NEW.job_id;
        IF ch IS NULL THEN RETURN NEW; END IF;
    ELSE
        ch := NEW.channel_id;
        IF TG_TABLE_NAME IN ('conversations', 'content_revisions') THEN
            target := NEW.content_id;
        ELSIF TG_TABLE_NAME = 'conversation_messages' THEN
            SELECT content_id INTO target FROM conversations WHERE channel_id = ch AND id = NEW.conversation_id;
        ELSIF TG_TABLE_NAME IN ('jobs', 'approvals') THEN
            SELECT content_id INTO target FROM content_revisions WHERE channel_id = ch AND id = NEW.revision_id;
        END IF;
    END IF;
    PERFORM require_active_target(ch, target);
    RETURN NEW;
END;
$$;

-- 유효한 PENDING이 있으면 보관할 수 없다. 따라서 보관 뒤에는 바이트 전송도 시작할 수 없다.
CREATE TRIGGER active_upload BEFORE INSERT ON assets FOR EACH ROW EXECUTE FUNCTION check_archive_on_start();
CREATE TRIGGER active_content BEFORE INSERT ON contents FOR EACH ROW EXECUTE FUNCTION check_archive_on_start();
CREATE TRIGGER active_revision BEFORE INSERT ON content_revisions FOR EACH ROW EXECUTE FUNCTION check_archive_on_start();
CREATE TRIGGER active_approval BEFORE INSERT ON approvals FOR EACH ROW EXECUTE FUNCTION check_archive_on_start();
CREATE TRIGGER active_conversation BEFORE INSERT ON conversations FOR EACH ROW EXECUTE FUNCTION check_archive_on_start();
CREATE TRIGGER active_message BEFORE INSERT ON conversation_messages FOR EACH ROW EXECUTE FUNCTION check_archive_on_start();
CREATE TRIGGER active_job BEFORE INSERT ON jobs FOR EACH ROW EXECUTE FUNCTION check_archive_on_start();
CREATE TRIGGER active_redispatch BEFORE UPDATE OF status ON jobs FOR EACH ROW
    WHEN (OLD.status IN ('FAILED', 'CANCELLED', 'SUCCEEDED') AND NEW.status NOT IN ('FAILED', 'CANCELLED', 'SUCCEEDED'))
    EXECUTE FUNCTION check_archive_on_start();
CREATE TRIGGER active_provider_request BEFORE INSERT ON provider_requests FOR EACH ROW
    WHEN (NEW.job_id IS NOT NULL AND NEW.state IN ('RESERVED', 'SUBMITTED', 'UNKNOWN'))
    EXECUTE FUNCTION check_archive_on_start();
