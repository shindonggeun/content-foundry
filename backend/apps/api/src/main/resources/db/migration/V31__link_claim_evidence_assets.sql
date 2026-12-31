-- 원문 버전은 그대로 두고, 근거의 정확한 위치와 같은 채널의 파일을 별도 행으로 연결한다.
SET LOCAL lock_timeout = '5s';

CREATE TABLE claim_evidence_assets (
    id UUID PRIMARY KEY,
    channel_id UUID NOT NULL,
    topic_id UUID NOT NULL,
    research_revision INTEGER NOT NULL,
    claim_position SMALLINT NOT NULL,
    evidence_position SMALLINT NOT NULL,
    asset_id UUID NOT NULL,
    FOREIGN KEY (channel_id, topic_id, research_revision, claim_position, evidence_position)
        REFERENCES claim_pack_evidence (channel_id, topic_id, research_revision, claim_position, evidence_position),
    FOREIGN KEY (channel_id, asset_id) REFERENCES assets (channel_id, id),
    UNIQUE (channel_id, topic_id, research_revision, claim_position, evidence_position, asset_id)
);

CREATE INDEX claim_evidence_assets_lookup_idx ON claim_evidence_assets (channel_id, asset_id);

CREATE FUNCTION require_ready_claim_evidence_asset() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    -- FK의 KEY SHARE보다 강한 잠금으로 상태 변경과 보존 재확인을 모두 직렬화한다.
    PERFORM 1 FROM assets
    WHERE channel_id = NEW.channel_id AND id = NEW.asset_id AND status = 'READY'
    FOR SHARE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'claim evidence requires a ready asset' USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER claim_evidence_assets_open BEFORE INSERT ON claim_evidence_assets
    FOR EACH ROW EXECUTE FUNCTION require_open_claim_pack();
CREATE TRIGGER claim_evidence_assets_ready BEFORE INSERT ON claim_evidence_assets
    FOR EACH ROW EXECUTE FUNCTION require_ready_claim_evidence_asset();
CREATE TRIGGER append_only BEFORE UPDATE OR DELETE ON claim_evidence_assets
    FOR EACH ROW EXECUTE FUNCTION reject_row_change();
CREATE TRIGGER no_truncate BEFORE TRUNCATE ON claim_evidence_assets
    FOR EACH STATEMENT EXECUTE FUNCTION reject_row_change();
