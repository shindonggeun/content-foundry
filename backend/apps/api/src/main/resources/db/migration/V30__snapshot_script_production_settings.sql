SET LOCAL lock_timeout = '5s';

-- 기존 승인은 당시 설정을 알 수 없어 비워 둔다. 반려에도 제작 설정을 붙이지 않는다.
-- 채널 시간대는 설정 버전에 속하지 않으므로 승인 시점의 벽시계 시각과 함께 보존한다.
ALTER TABLE approvals
    ADD COLUMN production_settings_version INTEGER,
    ADD COLUMN production_zone_id VARCHAR(80),
    ADD COLUMN production_using_defaults BOOLEAN,
    ADD COLUMN voice_id VARCHAR(64),
    ADD COLUMN caption_preset_id VARCHAR(64),
    ADD COLUMN target_duration_seconds SMALLINT,
    ADD COLUMN target_scene_count SMALLINT,
    ADD COLUMN production_mode_priority TEXT[],
    ADD COLUMN discovery_time TIME,
    ADD COLUMN daily_topic_count SMALLINT,
    ADD COLUMN default_publish_time TIME,
    ADD COLUMN default_video_tool TEXT,
    ADD CONSTRAINT approvals_production_settings_complete CHECK (
        num_nonnulls(production_settings_version, production_zone_id, production_using_defaults, voice_id,
                     caption_preset_id, target_duration_seconds, target_scene_count, production_mode_priority,
                     discovery_time, daily_topic_count, default_publish_time, default_video_tool) = 0
        OR (kind = 'SCRIPT' AND decision = 'APPROVE'
            AND production_settings_version IS NOT NULL AND production_zone_id IS NOT NULL)
    );

-- V8이 설정의 수정·삭제·TRUNCATE를 막는다. 승인 INSERT 시 채널과 버전뿐 아니라
-- 선택하지 않은 음색과 시각까지 그 버전의 값과 같은지 확인한다.
CREATE FUNCTION check_approved_production_settings() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM channel_production_settings s
        WHERE s.channel_id = NEW.channel_id AND s.version = NEW.production_settings_version
          AND (s.created_by IS NULL, s.voice_id, s.caption_preset_id, s.target_duration_seconds,
               s.target_scene_count, s.production_mode_priority, s.discovery_time, s.daily_topic_count,
               s.default_publish_time, s.default_video_tool)
              IS NOT DISTINCT FROM
              (NEW.production_using_defaults, NEW.voice_id, NEW.caption_preset_id, NEW.target_duration_seconds,
               NEW.target_scene_count, NEW.production_mode_priority, NEW.discovery_time, NEW.daily_topic_count,
               NEW.default_publish_time, NEW.default_video_tool)
    ) THEN
        RAISE EXCEPTION 'approval does not match channel production settings' USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER approval_production_settings BEFORE INSERT ON approvals
    FOR EACH ROW WHEN (NEW.production_settings_version IS NOT NULL)
    EXECUTE FUNCTION check_approved_production_settings();
