-- 채널의 음성 방식과, 승인에 고정한 방식 (#320, ADR-080). 장면 영상의 소리를 기록할 컬럼도 함께 더한다.
-- NULL 은 고른 적이 없다는 뜻이다. 두 테이블이 수정을 막아 있던 행을 채우지 않고, 앱이 음색 유무로 읽는다
-- (ProductionSettingsValues.voiceSource). 이전 앱의 INSERT 는 이 컬럼들을 적지 않아, 방식을 고르지 않은 채널에서는 그대로 통과한다.
-- 잠금 하나를 5초 넘게 기다리면 모두 되돌리고 앱이 뜨지 않는다. 다시 기동하면 된다. 5초는 잠금마다 따로 센다.
-- 세 테이블 모두 커밋할 때까지 읽기까지 막힌다. 대본을 승인하는 쪽이 설정, 승인 순서로 잡으므로 여기서도 그 순서를 지킨다
SET LOCAL lock_timeout = '5s';

-- 소리가 있다고 적은 파일과 목소리를 듣고 확인한 파일. asset_id 와 다르면 옛 파일의 기록이다. 이 버전의 앱은 읽거나 쓰지 않고 다음 PR 이 쓴다.
-- 채널의 파일인지는 asset_id 의 FK 가 지킨다. 읽을 때는 반드시 asset_id 와 같은지 비교한다
ALTER TABLE scene_videos
    ADD COLUMN audio_asset_id UUID,
    ADD COLUMN voice_checked_asset_id UUID,
    -- = 로 비교하면 audio_asset_id 가 NULL 일 때 CHECK 가 통과한다
    ADD CONSTRAINT scene_videos_voice_needs_audio CHECK (
        voice_checked_asset_id IS NULL OR voice_checked_asset_id IS NOT DISTINCT FROM audio_asset_id);

ALTER TABLE channel_production_settings
    ADD COLUMN voice_source TEXT,
    ADD CONSTRAINT channel_production_settings_voice_source CHECK (voice_source IN ('SCENE_VIDEO', 'APP_SPEECH'));

-- 고른 방식을 지우는 저장은 거절한다. 방식을 모르는 이전 앱이 설정을 저장하면 다음 승인이 틀린 방식으로 고정된다
CREATE FUNCTION keep_chosen_voice_source() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF EXISTS (
        SELECT 1 FROM channel_production_settings
        WHERE channel_id = NEW.channel_id AND version < NEW.version AND voice_source IS NOT NULL
    ) THEN
        RAISE EXCEPTION 'channel_production_settings_keep_voice_source: the channel has already chosen a voice source'
            USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER channel_production_settings_keep_voice_source BEFORE INSERT ON channel_production_settings
    FOR EACH ROW WHEN (NEW.voice_source IS NULL) EXECUTE FUNCTION keep_chosen_voice_source();

ALTER TABLE approvals
    ADD COLUMN voice_source TEXT,
    ADD CONSTRAINT approvals_voice_source CHECK (voice_source IN ('SCENE_VIDEO', 'APP_SPEECH')),
    DROP CONSTRAINT approvals_production_settings_complete,
    -- V30 의 조건에 voice_source 만 더했다
    ADD CONSTRAINT approvals_production_settings_complete CHECK (
        num_nonnulls(production_settings_version, production_zone_id, production_using_defaults, voice_id,
                     caption_preset_id, target_duration_seconds, target_scene_count, production_mode_priority,
                     discovery_time, daily_topic_count, default_publish_time, default_video_tool, voice_source) = 0
        OR (kind = 'SCRIPT' AND decision = 'APPROVE'
            AND production_settings_version IS NOT NULL AND production_zone_id IS NOT NULL));

-- 고르지 않은 방식까지 그 버전의 값과 같아야 한다. 방식을 고른 채널에서 이전 앱이 한 승인은 여기서 거절된다
CREATE OR REPLACE FUNCTION check_approved_production_settings() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM channel_production_settings s
        WHERE s.channel_id = NEW.channel_id AND s.version = NEW.production_settings_version
          AND (s.created_by IS NULL, s.voice_id, s.caption_preset_id, s.target_duration_seconds,
               s.target_scene_count, s.production_mode_priority, s.discovery_time, s.daily_topic_count,
               s.default_publish_time, s.default_video_tool, s.voice_source)
              IS NOT DISTINCT FROM
              (NEW.production_using_defaults, NEW.voice_id, NEW.caption_preset_id, NEW.target_duration_seconds,
               NEW.target_scene_count, NEW.production_mode_priority, NEW.discovery_time, NEW.daily_topic_count,
               NEW.default_publish_time, NEW.default_video_tool, NEW.voice_source)
    ) THEN
        RAISE EXCEPTION 'approval does not match channel production settings' USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END;
$$;

-- 앱이 음성을 만들기로 한 승인만 줄 계획을 받는다. 음색이 같은 승인만 남으므로(NULL 과는 같을 수 없다), 방식을 고르지 않은
-- 승인은 여기서 언제나 음색이 있고 앱의 해석으로도 APP_SPEECH 다
CREATE OR REPLACE FUNCTION reject_narration_track_approval() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM approvals
        WHERE channel_id = NEW.channel_id AND id = NEW.script_approval_id
          AND decision = 'APPROVE' AND voice_id = NEW.voice_id
          AND COALESCE(voice_source, 'APP_SPEECH') = 'APP_SPEECH'
    ) THEN
        RAISE EXCEPTION 'narration_tracks_follow_approval: the track needs an approval of app speech that names the same voice'
            USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END;
$$;
