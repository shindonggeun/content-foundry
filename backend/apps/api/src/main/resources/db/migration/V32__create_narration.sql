-- 채널의 발음 사전, 한 번 만든 줄 음성, 승인 하나로 고정한 줄 계획(트랙)과 그 줄 (#51, ADR-073).
-- 트랙은 음성을 만들기 전에 저장하는 계획이다. 줄은 FK 가 아니라 line_key 로 줄 음성과 이어진다.
-- 새 테이블만 만든다. FK 가 가리키는 테이블을 잠깐 잠그므로 5초 안에 잠그지 못하면 실패하고, 다시 기동하면 된다.
SET LOCAL lock_timeout = '5s';

CREATE TABLE pronunciation_dictionaries (
    channel_id UUID NOT NULL REFERENCES channels (id),
    version INTEGER NOT NULL,
    -- [{"written":"API","spoken":"에이피아이"}]. 표기와 읽기의 글자 규칙은 PronunciationDictionary 가 검사한다
    entries JSONB NOT NULL,
    created_by UUID NOT NULL REFERENCES users (id),
    trace_id VARCHAR(128) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (channel_id, version),
    CONSTRAINT pronunciation_dictionaries_version CHECK (version >= 1),
    -- 배열이 아닌 값에 jsonb_array_length 를 부르면 제약 이름 없는 오류가 난다
    CONSTRAINT pronunciation_dictionaries_entries CHECK (
        CASE WHEN jsonb_typeof(entries) = 'array' THEN jsonb_array_length(entries) <= 500 ELSE false END)
);

-- 한 번 만든 줄 음성. 어느 트랙에서 만들었는지 적지 않고 line_key 가 같은 모든 줄이 다시 쓴다
CREATE TABLE narration_lines (
    id UUID PRIMARY KEY,
    channel_id UUID NOT NULL,
    -- 이 행의 stableHash('narration-line-v1', provider, model, source_mode, commercial_use, voice_id, spoken_text).
    -- DB 는 형식만 본다. 쓰는 코드는 트랙의 값을 옮기지 않고 저장할 값에서 계산한다
    line_key VARCHAR(64) NOT NULL,
    voice_id VARCHAR(64) NOT NULL,
    provider VARCHAR(40) NOT NULL,
    model VARCHAR(80) NOT NULL,
    source_mode VARCHAR(16) NOT NULL,
    -- 음색과 요금제로 판정한 상업 이용 가능 여부. 요금제를 바꿔도 이미 만든 음성은 그대로다
    commercial_use BOOLEAN NOT NULL,
    spoken_text VARCHAR(1000) NOT NULL,
    character_count INTEGER NOT NULL,
    asset_id UUID NOT NULL,
    duration_ms INTEGER NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT narration_lines_key UNIQUE (channel_id, line_key),
    CONSTRAINT narration_lines_asset_key UNIQUE (asset_id),
    CONSTRAINT narration_lines_asset_fk FOREIGN KEY (channel_id, asset_id) REFERENCES assets (channel_id, id),
    CONSTRAINT narration_lines_key_format CHECK (line_key ~ '^[0-9a-f]{64}$'),
    CONSTRAINT narration_lines_source_mode CHECK (source_mode IN ('MOCK', 'OFFICIAL_API')),
    CONSTRAINT narration_lines_mock_not_commercial CHECK (source_mode <> 'MOCK' OR NOT commercial_use),
    -- \s 로 보는 글자는 앱의 공백(유니코드 White_Space)에 모두 들어 있어, 앱이 받은 문구를 여기서 거절하지 않는다
    CONSTRAINT narration_lines_spoken_not_blank CHECK (spoken_text ~ '\S'),
    -- char_length 는 코드 포인트를 센다. 이모지도 앱의 codePointCount 와 같은 수다
    CONSTRAINT narration_lines_character_count CHECK (character_count = char_length(spoken_text)),
    CONSTRAINT narration_lines_duration CHECK (duration_ms BETWEEN 1 AND 60000)
);

-- 렌더가 읽을 수 있는 음성만 연결한다. 다른 채널의 파일은 없는 파일과 같은 말로 거절한다.
-- FK 의 KEY SHARE 로는 권리 상태와 길이의 변경을 막지 못해 V31 처럼 FOR SHARE 로 잠그고 본다.
-- 저장할 때만 본다. 그 뒤 파일의 권리가 바뀔 수 있으므로 상업 이용은 commercial_use 와 그때의 권리를 함께 봐야 한다
CREATE FUNCTION reject_narration_line_asset() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    PERFORM 1 FROM assets
    WHERE channel_id = NEW.channel_id AND id = NEW.asset_id
      AND kind = 'AUDIO' AND media_type = 'audio/wav' AND status = 'READY'
      AND duration_ms = NEW.duration_ms AND source_mode = NEW.source_mode
      AND (NEW.commercial_use OR rights_status = 'NOT_PUBLISHABLE')
    FOR SHARE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'narration_lines_asset_is_speech: the line needs a READY WAV file of the same length and source'
            USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER narration_lines_asset_is_speech BEFORE INSERT ON narration_lines
    FOR EACH ROW EXECUTE FUNCTION reject_narration_line_asset();

-- 대본 승인 하나와 음색, 사전 버전으로 고정한 줄 계획. 음성은 아직 없을 수 있다
CREATE TABLE narration_tracks (
    id UUID PRIMARY KEY,
    channel_id UUID NOT NULL,
    revision_id UUID NOT NULL,
    script_approval_id UUID NOT NULL,
    voice_id VARCHAR(64) NOT NULL,
    -- NULL 이면 사전 없이 읽는다
    dictionary_version INTEGER,
    line_count INTEGER NOT NULL,
    -- stableHash('narration-track-v1', 승인 ID, 음색, 줄마다 scene_id · line_no · display_text · line_key).
    -- 사전 버전은 넣지 않는다. 읽는 문구가 같으면 새 버전에서도 이 트랙을 그대로 쓴다
    input_hash VARCHAR(64) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT narration_tracks_channel_id_id_key UNIQUE (channel_id, id),
    CONSTRAINT narration_tracks_input_key UNIQUE (channel_id, input_hash),
    CONSTRAINT narration_tracks_approval_fk FOREIGN KEY (channel_id, script_approval_id, revision_id)
        REFERENCES approvals (channel_id, id, revision_id),
    CONSTRAINT narration_tracks_dictionary_fk FOREIGN KEY (channel_id, dictionary_version)
        REFERENCES pronunciation_dictionaries (channel_id, version),
    CONSTRAINT narration_tracks_line_count CHECK (line_count BETWEEN 1 AND 200),
    CONSTRAINT narration_tracks_input_hash_format CHECK (input_hash ~ '^[0-9a-f]{64}$')
);
CREATE INDEX narration_tracks_revision_idx ON narration_tracks (channel_id, revision_id);

-- 반려한 결정과, 음색 없이 한 승인(NULL 과는 같을 수 없다)으로는 계획하지 못한다
CREATE FUNCTION reject_narration_track_approval() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM approvals
        WHERE channel_id = NEW.channel_id AND id = NEW.script_approval_id
          AND decision = 'APPROVE' AND voice_id = NEW.voice_id
    ) THEN
        RAISE EXCEPTION 'narration_tracks_follow_approval: the track needs an approval that names the same voice'
            USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER narration_tracks_follow_approval BEFORE INSERT ON narration_tracks
    FOR EACH ROW EXECUTE FUNCTION reject_narration_track_approval();

CREATE TABLE narration_track_lines (
    track_id UUID NOT NULL,
    -- 장면마다가 아니라 트랙 전체의 순서. 1..line_count 를 하나씩 채운다
    line_no INTEGER NOT NULL,
    channel_id UUID NOT NULL,
    scene_id UUID NOT NULL,
    -- 화면 문구. 자막 한 항목은 22자 두 줄과 줄바꿈이다
    display_text VARCHAR(45) NOT NULL,
    -- 승인한 읽기 원문의 그 줄
    narration_text VARCHAR(1000) NOT NULL,
    -- 사전을 적용해 공급사에 보내는 문구
    spoken_text VARCHAR(1000) NOT NULL,
    -- narration_lines.line_key 와 같은 계산. 계획할 때는 그 행이 없어 FK 를 걸지 않는다
    line_key VARCHAR(64) NOT NULL,
    PRIMARY KEY (track_id, line_no),
    CONSTRAINT narration_track_lines_track_fk FOREIGN KEY (channel_id, track_id) REFERENCES narration_tracks (channel_id, id),
    CONSTRAINT narration_track_lines_scene_fk FOREIGN KEY (channel_id, scene_id) REFERENCES scenes (channel_id, id),
    CONSTRAINT narration_track_lines_line_no CHECK (line_no >= 1),
    CONSTRAINT narration_track_lines_texts CHECK (display_text ~ '\S' AND narration_text ~ '\S' AND spoken_text ~ '\S'),
    CONSTRAINT narration_track_lines_key_format CHECK (line_key ~ '^[0-9a-f]{64}$')
);
CREATE INDEX narration_track_lines_key_idx ON narration_track_lines (channel_id, line_key);

-- 줄은 트랙이 정한 자리와 그 revision 의 장면에만 넣는다. 다른 채널의 트랙과 장면은 없는 것과 같은 말로 거절한다
CREATE FUNCTION reject_line_outside_narration_track() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM narration_tracks t
        JOIN scenes s ON s.channel_id = t.channel_id AND s.revision_id = t.revision_id
        WHERE t.channel_id = NEW.channel_id AND t.id = NEW.track_id AND s.id = NEW.scene_id
          AND NEW.line_no <= t.line_count
    ) THEN
        RAISE EXCEPTION 'narration_track_lines_fit_track: the line needs a place and a scene of its own track'
            USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER narration_track_lines_fit_track BEFORE INSERT ON narration_track_lines
    FOR EACH ROW EXECUTE FUNCTION reject_line_outside_narration_track();

-- 트랙을 만든 트랜잭션이 커밋할 때 줄이 모두 있고 줄 없는 장면이 없어야 한다. 커밋된 트랙은 1..line_count 가
-- 모두 차 있으므로, 나중에 줄을 더하면 앞의 트리거나 기본 키가 막는다
CREATE FUNCTION reject_incomplete_narration_track() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF (SELECT (count(*), max(line_no)) FROM narration_track_lines WHERE track_id = NEW.id)
            IS DISTINCT FROM (NEW.line_count::bigint, NEW.line_count)
        OR EXISTS (
            SELECT 1 FROM scenes s
            WHERE s.channel_id = NEW.channel_id AND s.revision_id = NEW.revision_id
              AND NOT EXISTS (SELECT 1 FROM narration_track_lines l WHERE l.track_id = NEW.id AND l.scene_id = s.id)
        ) THEN
        RAISE EXCEPTION 'narration_tracks_lines_complete: track % needs % lines covering every scene', NEW.id, NEW.line_count
            USING ERRCODE = 'check_violation';
    END IF;
    RETURN NULL;
END;
$$;
CREATE CONSTRAINT TRIGGER narration_tracks_lines_complete AFTER INSERT ON narration_tracks
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION reject_incomplete_narration_track();

-- V2 의 reject_row_change() 를 그대로 쓴다. 행 트리거는 TRUNCATE 에 실행되지 않으므로 따로 막는다
CREATE TRIGGER pronunciation_dictionaries_append_only BEFORE UPDATE OR DELETE ON pronunciation_dictionaries
    FOR EACH ROW EXECUTE FUNCTION reject_row_change();
CREATE TRIGGER pronunciation_dictionaries_no_truncate BEFORE TRUNCATE ON pronunciation_dictionaries
    FOR EACH STATEMENT EXECUTE FUNCTION reject_row_change();
CREATE TRIGGER narration_lines_append_only BEFORE UPDATE OR DELETE ON narration_lines
    FOR EACH ROW EXECUTE FUNCTION reject_row_change();
CREATE TRIGGER narration_lines_no_truncate BEFORE TRUNCATE ON narration_lines
    FOR EACH STATEMENT EXECUTE FUNCTION reject_row_change();
CREATE TRIGGER narration_tracks_append_only BEFORE UPDATE OR DELETE ON narration_tracks
    FOR EACH ROW EXECUTE FUNCTION reject_row_change();
CREATE TRIGGER narration_tracks_no_truncate BEFORE TRUNCATE ON narration_tracks
    FOR EACH STATEMENT EXECUTE FUNCTION reject_row_change();
CREATE TRIGGER narration_track_lines_append_only BEFORE UPDATE OR DELETE ON narration_track_lines
    FOR EACH ROW EXECUTE FUNCTION reject_row_change();
CREATE TRIGGER narration_track_lines_no_truncate BEFORE TRUNCATE ON narration_track_lines
    FOR EACH STATEMENT EXECUTE FUNCTION reject_row_change();
