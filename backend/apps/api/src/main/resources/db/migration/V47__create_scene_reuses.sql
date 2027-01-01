-- 장면 하나만 다시 만든 제작이 앞 제작에서 가져다 쓰는 장면 영상 (#53, ADR-103). 파일과 scene_assets 행은 복사하지 않고 가리킨다.
-- 이전 앱은 이 표를 모른다. 이전 worker 는 다시 쓰는 장면에 영상이 없다고 합성을 거절하므로, API 와 worker 를 모두 올린 뒤에
-- 다시 만들기를 받는다.
-- 잠금 하나를 5초 넘게 기다리거나 이전 앱의 요청과 교착하면 되돌리고 앱이 뜨지 않는다. 다시 기동하면 된다. 교착에서 앱의 요청이
-- 되돌아갈 수도 있다. 그 요청은 같은 멱등 키로 다시 보내면 된다.
-- scene_assets 는 읽기까지 막히므로 나중에 잠근다
SET LOCAL lock_timeout = '5s';
LOCK TABLE productions IN SHARE ROW EXCLUSIVE MODE;

-- 아래 FK 가 채널과 장면까지 맞추게 한다. id 가 이미 유일해 있는 행이 어길 수 없다
ALTER TABLE scene_assets ADD CONSTRAINT scene_assets_channel_id_scene_id_id_key UNIQUE (channel_id, scene_id, id);

-- 기본 키가 제작의 장면마다 하나로 막는다
CREATE TABLE scene_reuses (
    production_id UUID NOT NULL,
    scene_id UUID NOT NULL,
    channel_id UUID NOT NULL,
    -- 처음 만든 결과. 다시 쓴 것을 또 다시 써도 그 제작을 거치지 않는다
    scene_asset_id UUID NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (production_id, scene_id),
    CONSTRAINT scene_reuses_production_fk FOREIGN KEY (channel_id, production_id) REFERENCES productions (channel_id, id),
    CONSTRAINT scene_reuses_scene_asset_fk FOREIGN KEY (channel_id, scene_id, scene_asset_id)
        REFERENCES scene_assets (channel_id, scene_id, id)
);

-- 사람이 확인한 내용이 같은 제작의 영상만 다시 쓰게 한다. 제작 승인의 해시에는 대본, 연결한 영상, 자막 모양, 줄 계획이 들어 있다.
-- 결과는 추가만 하므로 한 번 맞으면 달라지지 않는다. 앞 제작이 지금도 유효한지는 contents 와 topics 를 잠근 앱이 본다
CREATE FUNCTION check_scene_reuse() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM productions p
        JOIN approvals seen ON seen.channel_id = p.channel_id AND seen.id = p.production_approval_id
        JOIN scene_assets a ON a.channel_id = p.channel_id AND a.id = NEW.scene_asset_id
        JOIN productions made ON made.channel_id = a.channel_id AND made.id = a.production_id
        JOIN approvals seen_then ON seen_then.channel_id = made.channel_id AND seen_then.id = made.production_approval_id
        WHERE p.channel_id = NEW.channel_id AND p.id = NEW.production_id AND a.scene_id = NEW.scene_id AND a.step = 'VIDEO'
          AND made.content_id = p.content_id AND made.production_no < p.production_no
          AND made.script_approval_id = p.script_approval_id AND seen_then.subject_hash = seen.subject_hash
    ) THEN
        RAISE EXCEPTION 'scene_reuses_follow_production: the video must be of this scene and of an earlier production that approved the same'
            USING ERRCODE = 'check_violation';
    END IF;
    IF EXISTS (
        SELECT 1 FROM scene_assets WHERE channel_id = NEW.channel_id AND production_id = NEW.production_id AND scene_id = NEW.scene_id
    ) THEN
        RAISE EXCEPTION 'scene_reuses_not_made: the production already made this scene' USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER scene_reuses_follow_production BEFORE INSERT ON scene_reuses
    FOR EACH ROW EXECUTE FUNCTION check_scene_reuse();

CREATE TRIGGER scene_reuses_append_only BEFORE UPDATE OR DELETE ON scene_reuses
    FOR EACH ROW EXECUTE FUNCTION reject_row_change();
CREATE TRIGGER scene_reuses_no_truncate BEFORE TRUNCATE ON scene_reuses
    FOR EACH STATEMENT EXECUTE FUNCTION reject_row_change();
