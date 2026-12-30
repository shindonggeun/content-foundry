ALTER TABLE channel_production_settings
    ADD COLUMN default_video_tool TEXT NOT NULL DEFAULT 'MUSE'
        CHECK (default_video_tool IN ('MUSE', 'GOOGLE_FLOW'));

-- scenes는 불변이다. 장면 ID가 revision과 채널을 하나로 정한다.
CREATE TABLE scene_video_tools (
    scene_id UUID PRIMARY KEY REFERENCES scenes (id),
    tool TEXT NOT NULL CHECK (tool IN ('MUSE', 'GOOGLE_FLOW')),
    version INTEGER NOT NULL CHECK (version > 0)
);
