SET LOCAL lock_timeout = '5s';

ALTER TABLE scenes ADD CONSTRAINT scenes_channel_id_id_key UNIQUE (channel_id, id);

-- 도구 선택과 별도로 실제 가져온 영상과 운영자가 확인한 값을 기록한다.
CREATE TABLE scene_videos (
    scene_id UUID PRIMARY KEY,
    channel_id UUID NOT NULL,
    asset_id UUID NOT NULL,
    tool TEXT NOT NULL,
    visible_watermark BOOLEAN NOT NULL,
    width INTEGER NOT NULL,
    height INTEGER NOT NULL,
    duration_ms INTEGER NOT NULL,
    CONSTRAINT scene_videos_scene_fk FOREIGN KEY (channel_id, scene_id) REFERENCES scenes (channel_id, id),
    CONSTRAINT scene_videos_asset_fk FOREIGN KEY (channel_id, asset_id) REFERENCES assets (channel_id, id),
    CONSTRAINT scene_videos_tool CHECK (tool IN ('MUSE', 'GOOGLE_FLOW')),
    CONSTRAINT scene_videos_display_size CHECK (
        width > 0 AND height > 0 AND width::bigint * 16 = height::bigint * 9),
    CONSTRAINT scene_videos_duration CHECK (duration_ms > 0)
);
CREATE INDEX scene_videos_asset_idx ON scene_videos (channel_id, asset_id);

-- 다음 제작 경로가 직접 연결할 때도 같은 조건을 적용한다.
CREATE FUNCTION check_scene_video_source() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM scenes s JOIN assets a ON a.channel_id = s.channel_id
        WHERE s.channel_id = NEW.channel_id AND s.id = NEW.scene_id AND a.id = NEW.asset_id
          AND a.kind = 'VIDEO' AND a.status = 'READY'
          AND a.duration_ms >= s.duration_ms AND NEW.duration_ms >= s.duration_ms
    ) THEN
        RAISE EXCEPTION 'scene video requires a ready video covering the scene' USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER scene_video_source BEFORE INSERT OR UPDATE ON scene_videos
    FOR EACH ROW EXECUTE FUNCTION check_scene_video_source();
