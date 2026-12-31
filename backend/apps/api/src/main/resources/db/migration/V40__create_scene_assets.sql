-- 앱 음성으로 만드는 제작에서 장면마다 만든 그림과 영상, 자동으로 다시 만든 기록 (#53, ADR-088). 아직 이 행을 쓰는 작업을 만드는
-- 앱이 없다. 새 테이블만 만들지만 FK 가 가리키는 테이블의 쓰기를 커밋까지 막는다. 가장 바쁜 jobs 부터 잠근다.
-- 잠금 하나를 5초 넘게 기다리거나 이전 앱의 요청과 교착하면 되돌리고 앱이 뜨지 않는다. 다시 기동하면 된다. 교착에서 앱의 요청이
-- 되돌아갈 수도 있다. 그 요청은 같은 멱등 키로 다시 보내면 된다
SET LOCAL lock_timeout = '5s';
LOCK TABLE jobs, productions, scenes, assets IN SHARE ROW EXCLUSIVE MODE;

-- 성공한 것만 적고, 실패는 jobs 에 남는다. 새 제작은 앞 제작의 결과를 쓰지 않는다
CREATE TABLE scene_assets (
    id UUID PRIMARY KEY,
    channel_id UUID NOT NULL,
    production_id UUID NOT NULL,
    scene_id UUID NOT NULL,
    step VARCHAR(8) NOT NULL,
    -- 결과를 기록한 작업
    job_id UUID NOT NULL,
    asset_id UUID NOT NULL,
    -- 공급사에 요청한 크기. 길이는 assets.duration_ms 에 있다
    width INTEGER NOT NULL,
    height INTEGER NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT scene_assets_step_key UNIQUE (production_id, scene_id, step),
    CONSTRAINT scene_assets_job_key UNIQUE (job_id),
    CONSTRAINT scene_assets_asset_key UNIQUE (asset_id),
    CONSTRAINT scene_assets_step CHECK (step IN ('IMAGE', 'VIDEO')),
    CONSTRAINT scene_assets_size CHECK (width > 0 AND height > 0),
    CONSTRAINT scene_assets_production_fk FOREIGN KEY (channel_id, production_id) REFERENCES productions (channel_id, id),
    CONSTRAINT scene_assets_scene_fk FOREIGN KEY (channel_id, scene_id) REFERENCES scenes (channel_id, id),
    CONSTRAINT scene_assets_job_fk FOREIGN KEY (channel_id, job_id) REFERENCES jobs (channel_id, id),
    CONSTRAINT scene_assets_asset_fk FOREIGN KEY (channel_id, asset_id) REFERENCES assets (channel_id, id)
);

-- 다른 제작, 장면, 단계의 작업이 만든 결과나 확정하지 않은 파일을 적지 못하게 한다. 파일을 지우는 중이면 기다렸다가 바뀐 상태로 본다.
-- 실제 공급사의 결과는 권리와 비용의 규칙을 정한 뒤 새 migration 으로 연다
CREATE FUNCTION check_scene_asset_source() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM productions p
        JOIN scenes s ON s.channel_id = p.channel_id AND s.revision_id = p.revision_id
        JOIN jobs j ON j.channel_id = p.channel_id
        WHERE p.channel_id = NEW.channel_id AND p.id = NEW.production_id AND s.id = NEW.scene_id AND j.id = NEW.job_id
          AND j.type = 'SCENE_ASSET' AND j.revision_id = p.revision_id AND j.script_approval_id = p.script_approval_id
          AND j.input ->> 'productionId' = p.id::text AND j.input ->> 'sceneId' = s.id::text AND j.input ->> 'step' = NEW.step
    ) THEN
        RAISE EXCEPTION 'scene_assets_follow_production: the job does not make this step of this scene' USING ERRCODE = 'check_violation';
    END IF;
    PERFORM 1 FROM assets
    WHERE channel_id = NEW.channel_id AND id = NEW.asset_id AND status = 'READY' AND source_mode = 'MOCK'
      AND media_type = CASE NEW.step WHEN 'IMAGE' THEN 'image/png' ELSE 'video/mp4' END
    FOR KEY SHARE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'scene_assets_asset_is_generated: the step needs a READY mock file of its kind' USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER scene_assets_follow_production BEFORE INSERT ON scene_assets
    FOR EACH ROW EXECUTE FUNCTION check_scene_asset_source();

-- 공급사가 실패로 끝내 자동으로 다시 만들기로 한 장면. 기본 키가 제작의 장면마다 한 번으로 막는다
CREATE TABLE scene_regenerations (
    production_id UUID NOT NULL,
    scene_id UUID NOT NULL,
    channel_id UUID NOT NULL,
    -- 실패한 작업. 그림과 영상 중 어느 것인지는 작업의 입력에 있다
    job_id UUID NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (production_id, scene_id),
    CONSTRAINT scene_regenerations_production_fk FOREIGN KEY (channel_id, production_id) REFERENCES productions (channel_id, id),
    CONSTRAINT scene_regenerations_scene_fk FOREIGN KEY (channel_id, scene_id) REFERENCES scenes (channel_id, id),
    CONSTRAINT scene_regenerations_job_fk FOREIGN KEY (channel_id, job_id) REFERENCES jobs (channel_id, id)
);

CREATE TRIGGER scene_assets_append_only BEFORE UPDATE OR DELETE ON scene_assets
    FOR EACH ROW EXECUTE FUNCTION reject_row_change();
CREATE TRIGGER scene_assets_no_truncate BEFORE TRUNCATE ON scene_assets
    FOR EACH STATEMENT EXECUTE FUNCTION reject_row_change();
CREATE TRIGGER scene_regenerations_append_only BEFORE UPDATE OR DELETE ON scene_regenerations
    FOR EACH ROW EXECUTE FUNCTION reject_row_change();
CREATE TRIGGER scene_regenerations_no_truncate BEFORE TRUNCATE ON scene_regenerations
    FOR EACH STATEMENT EXECUTE FUNCTION reject_row_change();
