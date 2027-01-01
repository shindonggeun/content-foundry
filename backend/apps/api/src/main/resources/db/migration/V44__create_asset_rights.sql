-- 가져온 영상의 이용 권리를 사람이 확인한 기록 (#54, ADR-097). 음악과 효과음은 audio_track_rights(V11)에 있다.
-- 새 테이블만 만들지만 FK 가 가리키는 테이블의 쓰기를 커밋까지 막는다. 쓰기가 많은 assets 부터 잠근다. 잠금 하나를 5초 넘게
-- 기다리거나 이전 앱의 요청과 교착하면 되돌리고 앱이 뜨지 않는다. 다시 기동하면 된다. 교착에서 앱의 요청이 되돌아갈 수도 있다.
-- 그 요청은 같은 멱등 키로 다시 보내면 된다
SET LOCAL lock_timeout = '5s';
LOCK TABLE assets, users IN SHARE ROW EXCLUSIVE MODE;

-- seq 가 가장 큰 행이 유효하다. assets 행을 잠근 트랜잭션이 seq 를 매긴다. assets.rights_status 에는 기한이 없는 CLEARED 만
-- CLEARED 로 옮긴다
CREATE TABLE asset_rights (
    id UUID PRIMARY KEY,
    channel_id UUID NOT NULL,
    asset_id UUID NOT NULL,
    seq INTEGER NOT NULL,
    decision VARCHAR(16) NOT NULL,
    -- 영상을 만든 도구
    tool_name VARCHAR(100),
    license_name VARCHAR(100),
    source VARCHAR(500),
    -- 설명란에 적어야 하는 문구. NULL 이면 표시 의무가 없다
    attribution_text VARCHAR(300),
    evidence_asset_id UUID,
    -- NULL 이면 기한이 없다. 이 시각부터 만료다
    expires_at TIMESTAMPTZ,
    note VARCHAR(500),
    confirmed_by UUID NOT NULL REFERENCES users (id),
    confirmed_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT asset_rights_asset_fk FOREIGN KEY (channel_id, asset_id) REFERENCES assets (channel_id, id),
    CONSTRAINT asset_rights_evidence_fk FOREIGN KEY (channel_id, evidence_asset_id) REFERENCES assets (channel_id, id),
    CONSTRAINT asset_rights_asset_seq_key UNIQUE (asset_id, seq),
    CONSTRAINT asset_rights_seq CHECK (seq >= 1),
    CONSTRAINT asset_rights_decision CHECK (decision IN ('CLEARED', 'NOT_PUBLISHABLE')),
    -- NULL 이면 결과가 NULL 이라 통과한다
    CONSTRAINT asset_rights_text_not_blank CHECK (
        tool_name ~ '\S' AND license_name ~ '\S' AND source ~ '\S' AND attribution_text ~ '\S' AND note ~ '\S'),
    CONSTRAINT asset_rights_decision_fields CHECK (
        (decision = 'CLEARED' AND tool_name IS NOT NULL AND license_name IS NOT NULL AND source IS NOT NULL
            AND evidence_asset_id IS NOT NULL)
        OR (decision = 'NOT_PUBLISHABLE' AND tool_name IS NULL AND license_name IS NULL AND source IS NULL
            AND attribution_text IS NULL AND evidence_asset_id IS NULL AND expires_at IS NULL)),
    CONSTRAINT asset_rights_expiry CHECK (expires_at > confirmed_at)
);
-- 증빙 이미지의 사용처. 이미지를 지울 때 FK 검사도 쓴다
CREATE INDEX asset_rights_evidence_idx ON asset_rights (channel_id, evidence_asset_id) WHERE evidence_asset_id IS NOT NULL;

-- 종류, 출처와 READY 는 바뀌지 않으므로(assets_keep_identity) 넣을 때 한 번만 보면 된다. 사람이 가져온 이미지만 증빙이다. 앱이 만든 이미지는 이용 조건을 본 화면이 아니다
CREATE FUNCTION check_asset_rights_files() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM assets WHERE id = NEW.asset_id AND kind = 'VIDEO' AND source_mode = 'MANUAL_IMPORT'
            AND status = 'READY') THEN
        RAISE EXCEPTION 'asset_rights_asset_imported_video: asset % is not a READY imported VIDEO file', NEW.asset_id
            USING ERRCODE = 'check_violation';
    END IF;
    IF NEW.evidence_asset_id IS NOT NULL AND NOT EXISTS (
        SELECT 1 FROM assets WHERE id = NEW.evidence_asset_id AND kind = 'IMAGE' AND status = 'READY'
            AND source_mode = 'MANUAL_IMPORT') THEN
        RAISE EXCEPTION 'asset_rights_evidence_imported_image: asset % is not a READY imported IMAGE file', NEW.evidence_asset_id
            USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER asset_rights_files BEFORE INSERT ON asset_rights
    FOR EACH ROW EXECUTE FUNCTION check_asset_rights_files();

CREATE TRIGGER asset_rights_append_only BEFORE UPDATE OR DELETE ON asset_rights
    FOR EACH ROW EXECUTE FUNCTION reject_row_change();
CREATE TRIGGER asset_rights_no_truncate BEFORE TRUNCATE ON asset_rights
    FOR EACH STATEMENT EXECUTE FUNCTION reject_row_change();
