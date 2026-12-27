-- 채널별 제작 설정. 저장할 때마다 다음 version 의 행을 더하고 가장 큰 version 이 현재 값이다.
-- 이전 행은 바꾸지 않으므로 제작을 기록하는 테이블은 (channel_id, version) 복합 FK 로 그때의 설정을 가리킨다.
-- 시각은 channels.zone_id 의 벽시계 시각이다. 시간대를 이 테이블에 따로 두지 않는다.

CREATE TABLE channel_production_settings (
    channel_id UUID NOT NULL REFERENCES channels (id),
    version INTEGER NOT NULL,
    -- 고르지 않았으면 NULL. 등록된 음색인지는 앱이 확인한다
    voice_id VARCHAR(64),
    -- workers/render/src/caption-presets.json 의 id. 등록된 프리셋인지는 앱이 확인한다
    caption_preset_id VARCHAR(64) NOT NULL DEFAULT 'default',
    target_duration_seconds SMALLINT NOT NULL DEFAULT 45,
    target_scene_count SMALLINT NOT NULL DEFAULT 8,
    -- 앞에서부터 시도한다. 여기 없는 방식은 쓰지 않는다
    production_mode_priority TEXT[] NOT NULL DEFAULT ARRAY['IMAGE_CENTRIC'],
    -- 정하지 않았으면 NULL 이고 예약 수집을 하지 않는다
    discovery_time TIME,
    daily_topic_count SMALLINT NOT NULL DEFAULT 1,
    -- 정하지 않았으면 NULL 이고 공개 시각을 2차 확인에서 직접 고른다
    default_publish_time TIME,
    -- NULL 이면 운영자가 저장한 적 없는 기본값이다
    created_by UUID REFERENCES users (id),
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (channel_id, version),
    CONSTRAINT channel_production_settings_version CHECK (version >= 1),
    CONSTRAINT channel_production_settings_voice_format CHECK (voice_id ~ '^[a-z0-9]+(-[a-z0-9]+)*$'),
    CONSTRAINT channel_production_settings_preset_format CHECK (caption_preset_id ~ '^[a-z0-9]+(-[a-z0-9]+)*$'),
    CONSTRAINT channel_production_settings_duration CHECK (target_duration_seconds BETWEEN 30 AND 60),
    CONSTRAINT channel_production_settings_scene_count CHECK (target_scene_count BETWEEN 2 AND 20),
    -- 장면 하나의 평균 길이는 3~15초다
    CONSTRAINT channel_production_settings_scene_length CHECK (
        target_duration_seconds BETWEEN target_scene_count * 3 AND target_scene_count * 15),
    -- <@ 는 NULL 원소와 모르는 값을 거절한다. 방식이 둘이라 중복은 두 원소만 비교한다
    CONSTRAINT channel_production_settings_modes CHECK (
        array_ndims(production_mode_priority) = 1 AND array_lower(production_mode_priority, 1) = 1
        AND cardinality(production_mode_priority) BETWEEN 1 AND 2
        AND production_mode_priority <@ ARRAY['IMAGE_CENTRIC', 'AI_VIDEO_INCLUDED']
        AND (cardinality(production_mode_priority) = 1
            OR production_mode_priority[1] <> production_mode_priority[2])),
    CONSTRAINT channel_production_settings_daily_count CHECK (daily_topic_count BETWEEN 1 AND 3),
    -- 분 단위만 받는다. TIME 은 24:00 도 저장하지만 HH:mm 으로 읽히지 않는다
    CONSTRAINT channel_production_settings_minutes CHECK (
        EXTRACT(SECOND FROM discovery_time) = 0 AND discovery_time < '24:00'
        AND EXTRACT(SECOND FROM default_publish_time) = 0 AND default_publish_time < '24:00')
);

-- V2 의 reject_row_change() 를 그대로 쓴다. 행 트리거는 TRUNCATE 에 실행되지 않으므로 따로 막는다
CREATE TRIGGER channel_production_settings_append_only BEFORE UPDATE OR DELETE ON channel_production_settings
    FOR EACH ROW EXECUTE FUNCTION reject_row_change();
CREATE TRIGGER channel_production_settings_no_truncate BEFORE TRUNCATE ON channel_production_settings
    FOR EACH STATEMENT EXECUTE FUNCTION reject_row_change();

-- 모든 채널은 version 1 을 기본값으로 갖는다. 기본값은 위 컬럼의 DEFAULT 한 곳에만 있다.
-- 이 migration 을 모르는 이전 버전의 앱이 채널을 만들어도 행이 생기도록 트리거로 넣는다
INSERT INTO channel_production_settings (channel_id, version) SELECT id, 1 FROM channels;

CREATE FUNCTION add_default_production_settings() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    INSERT INTO channel_production_settings (channel_id, version) VALUES (NEW.id, 1);
    RETURN NULL;
END;
$$;
CREATE TRIGGER channels_default_production_settings AFTER INSERT ON channels
    FOR EACH ROW EXECUTE FUNCTION add_default_production_settings();
