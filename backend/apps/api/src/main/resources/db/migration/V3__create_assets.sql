-- 저장한 파일 하나의 위치와 무결성 값(contracts/asset-ref.schema.json). 내용을 바꾸려면 새 asset 을 만든다.
-- scene_assets, renders 는 (channel_id, id) 복합 FK 로 가리킨다. 공급사 컬럼은 그 테이블을 만드는 migration 이 더한다.
CREATE TABLE assets (
    id UUID PRIMARY KEY,
    channel_id UUID NOT NULL REFERENCES channels (id),
    kind VARCHAR(8) NOT NULL,
    media_type VARCHAR(32) NOT NULL,
    -- 최종 위치. 접수할 때 정하고 바꾸지 않는다. READY 전에는 object 가 없을 수 있다
    object_key VARCHAR(128) NOT NULL,
    sha256 VARCHAR(64) NOT NULL,
    size_bytes BIGINT NOT NULL,
    -- 올린 쪽이 적은 값이다. 렌더 전에 ffprobe 로 대조한다
    duration_ms INTEGER,
    source_mode VARCHAR(16) NOT NULL,
    rights_status VARCHAR(16) NOT NULL,
    source_note VARCHAR(500),
    status VARCHAR(8) NOT NULL,
    -- 마지막으로 검증을 통과한 임시 object. 다시 올리면 새 키로 바뀐다
    temp_key VARCHAR(128),
    expires_at TIMESTAMPTZ NOT NULL,
    ready_at TIMESTAMPTZ,
    temp_purged_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT assets_channel_id_id_key UNIQUE (channel_id, id),
    CONSTRAINT assets_object_key_key UNIQUE (object_key),
    CONSTRAINT assets_kind CHECK (kind IN ('IMAGE', 'VIDEO', 'AUDIO', 'CAPTION')),
    CONSTRAINT assets_media_type CHECK (
        (kind = 'IMAGE' AND media_type IN ('image/png', 'image/jpeg', 'image/webp', 'image/svg+xml'))
        OR (kind = 'VIDEO' AND media_type = 'video/mp4')
        OR (kind = 'AUDIO' AND media_type IN ('audio/wav', 'audio/mpeg', 'audio/mp4'))
        OR (kind = 'CAPTION' AND media_type IN ('application/json', 'application/x-subrip', 'text/vtt'))),
    CONSTRAINT assets_object_key_format CHECK (
        object_key ~ ('^channels/' || channel_id::text || '/assets/' || id::text || '/original\.[a-z0-9]{1,8}$')),
    -- CHECK 는 결과가 NULL 이면 통과시킨다. temp_key 가 없는 행을 허용하려는 것이다
    CONSTRAINT assets_temp_key_format CHECK (
        temp_key ~ ('^uploads/' || channel_id::text || '/' || id::text
            || '/[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$')),
    CONSTRAINT assets_sha256_format CHECK (sha256 ~ '^[0-9a-f]{64}$'),
    -- 한 번의 PUT 으로 보낼 수 있는 크기까지
    CONSTRAINT assets_size CHECK (size_bytes BETWEEN 1 AND 5368709120),
    CONSTRAINT assets_duration CHECK (duration_ms >= 1),
    CONSTRAINT assets_duration_required CHECK (kind NOT IN ('VIDEO', 'AUDIO') OR duration_ms IS NOT NULL),
    CONSTRAINT assets_source_mode CHECK (source_mode IN ('MOCK', 'MANUAL_IMPORT', 'LOCAL', 'OFFICIAL_API')),
    CONSTRAINT assets_rights_status CHECK (rights_status IN ('REVIEW_REQUIRED', 'CLEARED', 'NOT_PUBLISHABLE')),
    CONSTRAINT assets_mock_not_publishable CHECK (source_mode <> 'MOCK' OR rights_status = 'NOT_PUBLISHABLE'),
    CONSTRAINT assets_status CHECK (status IN ('PENDING', 'READY', 'EXPIRED')),
    CONSTRAINT assets_ready CHECK ((status = 'READY') = (ready_at IS NOT NULL)),
    CONSTRAINT assets_purged CHECK (temp_purged_at IS NULL OR status <> 'PENDING'),
    CONSTRAINT assets_expiry CHECK (expires_at > created_at)
);
CREATE INDEX assets_pending_expiry_idx ON assets (expires_at) WHERE status = 'PENDING';
CREATE INDEX assets_unpurged_idx ON assets (updated_at) WHERE status <> 'PENDING' AND temp_purged_at IS NULL;

-- 파일의 정체는 바뀌지 않고, PENDING 을 벗어난 상태는 되돌릴 수 없다. 권리 상태는 검수로 바뀔 수 있다
CREATE FUNCTION assets_keep_identity() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF (NEW.id, NEW.channel_id, NEW.kind, NEW.media_type, NEW.object_key, NEW.sha256, NEW.size_bytes, NEW.source_mode)
           IS DISTINCT FROM
       (OLD.id, OLD.channel_id, OLD.kind, OLD.media_type, OLD.object_key, OLD.sha256, OLD.size_bytes, OLD.source_mode)
       OR (OLD.status <> 'PENDING'
           AND (NEW.status <> OLD.status OR NEW.temp_key IS DISTINCT FROM OLD.temp_key)) THEN
        RAISE EXCEPTION 'asset identity is immutable: %', OLD.id USING ERRCODE = 'restrict_violation';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER assets_identity BEFORE UPDATE ON assets
    FOR EACH ROW EXECUTE FUNCTION assets_keep_identity();
