-- 배경 음악과 효과음 목록, 권리 확인 기록, 콘텐츠별 소리 계획(ADR-044).
-- 네 테이블 모두 추가만 한다. 등록 정보를 고치려면 파일을 새로 올려 다시 등록한다.

CREATE TABLE audio_tracks (
    id UUID PRIMARY KEY,
    channel_id UUID NOT NULL,
    asset_id UUID NOT NULL,
    kind VARCHAR(8) NOT NULL,
    title VARCHAR(100) NOT NULL,
    -- MUSIC 만: 분위기, 빠르기, 통합 음량(LUFS, 올린 쪽이 잰 값을 올림). EFFECT 만: 쓰는 자리
    mood VARCHAR(32),
    bpm SMALLINT,
    loudness_lufs SMALLINT,
    effect_purpose VARCHAR(16),
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT audio_tracks_asset_fk FOREIGN KEY (channel_id, asset_id) REFERENCES assets (channel_id, id),
    -- 파일 하나에 등록 하나. 권리 판정을 assets.rights_status 에 그대로 옮길 수 있다
    CONSTRAINT audio_tracks_asset_id_key UNIQUE (asset_id),
    CONSTRAINT audio_tracks_channel_id_id_key UNIQUE (channel_id, id),
    -- 계획 항목이 (channel_id, track_id, role) 로 채널과 종류를 함께 지킨다
    CONSTRAINT audio_tracks_channel_id_id_kind_key UNIQUE (channel_id, id, kind),
    CONSTRAINT audio_tracks_kind CHECK (kind IN ('MUSIC', 'EFFECT')),
    CONSTRAINT audio_tracks_title_not_blank CHECK (title ~ '\S'),
    CONSTRAINT audio_tracks_mood_format CHECK (mood ~ '^[a-z0-9]+(-[a-z0-9]+)*$'),
    CONSTRAINT audio_tracks_bpm CHECK (bpm BETWEEN 20 AND 300),
    CONSTRAINT audio_tracks_loudness CHECK (loudness_lufs BETWEEN -70 AND 0),
    CONSTRAINT audio_tracks_effect_purpose CHECK (effect_purpose IN ('TRANSITION', 'EMPHASIS')),
    CONSTRAINT audio_tracks_kind_fields CHECK (
        (kind = 'MUSIC' AND mood IS NOT NULL AND loudness_lufs IS NOT NULL AND effect_purpose IS NULL)
        OR (kind = 'EFFECT' AND effect_purpose IS NOT NULL AND mood IS NULL AND bpm IS NULL
            AND loudness_lufs IS NULL))
);
CREATE INDEX audio_tracks_channel_created_idx ON audio_tracks (channel_id, created_at DESC, id DESC);

-- 종류와 READY 는 바뀌지 않으므로(assets_keep_identity) 넣을 때 한 번만 보면 된다
CREATE FUNCTION reject_audio_track_asset() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM assets WHERE id = NEW.asset_id AND kind = 'AUDIO' AND status = 'READY') THEN
        RAISE EXCEPTION 'audio_tracks_asset_ready_audio: asset % is not a READY AUDIO file', NEW.asset_id
            USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER audio_tracks_asset_ready_audio BEFORE INSERT ON audio_tracks
    FOR EACH ROW EXECUTE FUNCTION reject_audio_track_asset();

-- 권리 확인 기록. seq 가 가장 큰 행이 유효하다. assets 행을 잠근 트랜잭션이 seq 를 매긴다
CREATE TABLE audio_track_rights (
    id UUID PRIMARY KEY,
    channel_id UUID NOT NULL,
    track_id UUID NOT NULL,
    seq INTEGER NOT NULL,
    decision VARCHAR(16) NOT NULL,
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
    CONSTRAINT audio_track_rights_track_fk FOREIGN KEY (channel_id, track_id)
        REFERENCES audio_tracks (channel_id, id),
    CONSTRAINT audio_track_rights_evidence_fk FOREIGN KEY (channel_id, evidence_asset_id)
        REFERENCES assets (channel_id, id),
    CONSTRAINT audio_track_rights_track_seq_key UNIQUE (track_id, seq),
    CONSTRAINT audio_track_rights_seq CHECK (seq >= 1),
    CONSTRAINT audio_track_rights_decision CHECK (decision IN ('CLEARED', 'NOT_PUBLISHABLE')),
    -- NULL 이면 결과가 NULL 이라 통과한다
    CONSTRAINT audio_track_rights_text_not_blank CHECK (
        license_name ~ '\S' AND source ~ '\S' AND attribution_text ~ '\S' AND note ~ '\S'),
    CONSTRAINT audio_track_rights_decision_fields CHECK (
        (decision = 'CLEARED' AND license_name IS NOT NULL AND source IS NOT NULL
            AND evidence_asset_id IS NOT NULL)
        OR (decision = 'NOT_PUBLISHABLE' AND license_name IS NULL AND source IS NULL
            AND attribution_text IS NULL AND evidence_asset_id IS NULL AND expires_at IS NULL)),
    CONSTRAINT audio_track_rights_expiry CHECK (expires_at > confirmed_at)
);

-- 시험용(MOCK) 이미지는 증빙이 아니다
CREATE FUNCTION reject_rights_evidence() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.evidence_asset_id IS NOT NULL AND NOT EXISTS (
        SELECT 1 FROM assets WHERE id = NEW.evidence_asset_id AND kind = 'IMAGE' AND status = 'READY'
            AND source_mode <> 'MOCK') THEN
        RAISE EXCEPTION 'audio_track_rights_evidence_ready_image: asset % is not a READY IMAGE file',
            NEW.evidence_asset_id USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER audio_track_rights_evidence_ready_image BEFORE INSERT ON audio_track_rights
    FOR EACH ROW EXECUTE FUNCTION reject_rights_evidence();

-- 콘텐츠의 소리 계획. plan_no 는 콘텐츠 안의 순번이고 contents 행을 잠근 트랜잭션이 매긴다.
-- item_count 가 0 인 계획은 "음악과 효과음 없이 만든다"는 기록이다
CREATE TABLE sound_plans (
    id UUID PRIMARY KEY,
    channel_id UUID NOT NULL,
    content_id UUID NOT NULL,
    revision_id UUID NOT NULL,
    plan_no INTEGER NOT NULL,
    input_hash VARCHAR(64) NOT NULL,
    item_count SMALLINT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT sound_plans_content_fk FOREIGN KEY (channel_id, content_id) REFERENCES contents (channel_id, id),
    CONSTRAINT sound_plans_revision_fk FOREIGN KEY (content_id, revision_id)
        REFERENCES content_revisions (content_id, id),
    CONSTRAINT sound_plans_content_plan_no_key UNIQUE (content_id, plan_no),
    CONSTRAINT sound_plans_channel_id_id_key UNIQUE (channel_id, id),
    CONSTRAINT sound_plans_plan_no CHECK (plan_no >= 1),
    CONSTRAINT sound_plans_item_count CHECK (item_count BETWEEN 0 AND 120),
    CONSTRAINT sound_plans_hash_format CHECK (input_hash ~ '^[0-9a-f]{64}$')
);
-- 다른 콘텐츠들의 마지막 계획(최근 사용 이력)과 revision 의 마지막 계획
CREATE INDEX sound_plans_channel_content_idx ON sound_plans (channel_id, content_id, plan_no DESC);
CREATE INDEX sound_plans_revision_idx ON sound_plans (revision_id, plan_no DESC);

-- 음악은 seq 0 하나, 효과음은 seq 1 부터 시작 시각 순서다
CREATE TABLE sound_plan_items (
    plan_id UUID NOT NULL,
    channel_id UUID NOT NULL,
    seq SMALLINT NOT NULL,
    role VARCHAR(8) NOT NULL,
    track_id UUID NOT NULL,
    start_ms INTEGER NOT NULL,
    gain_db SMALLINT NOT NULL,
    PRIMARY KEY (plan_id, seq),
    CONSTRAINT sound_plan_items_plan_fk FOREIGN KEY (channel_id, plan_id) REFERENCES sound_plans (channel_id, id),
    -- 다른 채널의 등록이나 종류가 다른 등록은 넣을 수 없다
    CONSTRAINT sound_plan_items_track_fk FOREIGN KEY (channel_id, track_id, role)
        REFERENCES audio_tracks (channel_id, id, kind),
    CONSTRAINT sound_plan_items_role CHECK (role IN ('MUSIC', 'EFFECT')),
    CONSTRAINT sound_plan_items_seq CHECK (seq >= 0 AND (role = 'MUSIC') = (seq = 0)),
    CONSTRAINT sound_plan_items_start CHECK (start_ms BETWEEN 0 AND 60000 AND (role <> 'MUSIC' OR start_ms = 0)),
    CONSTRAINT sound_plan_items_gain CHECK (gain_db BETWEEN -40 AND 0)
);

-- 승인 해시가 계획 ID 를 담으므로 커밋된 계획에는 항목을 더 넣을 수 없다. 커밋할 때 item_count 가 다 차고, 찬 뒤에는 거절한다
CREATE FUNCTION reject_item_past_plan() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF (SELECT count(*) FROM sound_plan_items WHERE plan_id = NEW.plan_id)
        >= (SELECT item_count FROM sound_plans WHERE id = NEW.plan_id) THEN
        RAISE EXCEPTION 'sound_plan_items_within_plan: plan % already has all its items', NEW.plan_id
            USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER sound_plan_items_within_plan BEFORE INSERT ON sound_plan_items
    FOR EACH ROW EXECUTE FUNCTION reject_item_past_plan();

CREATE FUNCTION reject_incomplete_plan() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF (SELECT count(*) FROM sound_plan_items WHERE plan_id = NEW.id) <> NEW.item_count THEN
        RAISE EXCEPTION 'sound_plans_items_complete: plan % needs % items', NEW.id, NEW.item_count
            USING ERRCODE = 'check_violation';
    END IF;
    RETURN NULL;
END;
$$;
CREATE CONSTRAINT TRIGGER sound_plans_items_complete AFTER INSERT ON sound_plans
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION reject_incomplete_plan();

-- V2 의 reject_row_change() 를 그대로 쓴다. 행 잠금(FOR NO KEY UPDATE)은 이 트리거에 걸리지 않는다
CREATE TRIGGER audio_tracks_append_only BEFORE UPDATE OR DELETE ON audio_tracks
    FOR EACH ROW EXECUTE FUNCTION reject_row_change();
CREATE TRIGGER audio_tracks_no_truncate BEFORE TRUNCATE ON audio_tracks
    FOR EACH STATEMENT EXECUTE FUNCTION reject_row_change();
CREATE TRIGGER audio_track_rights_append_only BEFORE UPDATE OR DELETE ON audio_track_rights
    FOR EACH ROW EXECUTE FUNCTION reject_row_change();
CREATE TRIGGER audio_track_rights_no_truncate BEFORE TRUNCATE ON audio_track_rights
    FOR EACH STATEMENT EXECUTE FUNCTION reject_row_change();
CREATE TRIGGER sound_plans_append_only BEFORE UPDATE OR DELETE ON sound_plans
    FOR EACH ROW EXECUTE FUNCTION reject_row_change();
CREATE TRIGGER sound_plans_no_truncate BEFORE TRUNCATE ON sound_plans
    FOR EACH STATEMENT EXECUTE FUNCTION reject_row_change();
CREATE TRIGGER sound_plan_items_append_only BEFORE UPDATE OR DELETE ON sound_plan_items
    FOR EACH ROW EXECUTE FUNCTION reject_row_change();
CREATE TRIGGER sound_plan_items_no_truncate BEFORE TRUNCATE ON sound_plan_items
    FOR EACH STATEMENT EXECUTE FUNCTION reject_row_change();
