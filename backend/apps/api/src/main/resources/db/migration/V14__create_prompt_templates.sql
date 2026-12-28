-- 채널마다 버전으로 저장하는 프롬프트 템플릿과 말투(ADR-053). 본문의 변수와 글자 규칙은 앱이 본다.
-- FK 와 새 컬럼이 channels, users, conversation_messages 를 잠근다. 긴 트랜잭션을 기다리는 동안 이전 앱의
-- 답변 저장이 줄을 서지 않게, 5초 안에 잠그지 못하면 실패한다. 다시 기동하면 된다
SET LOCAL lock_timeout = '5s';

CREATE TABLE prompt_templates (
    id UUID PRIMARY KEY,
    channel_id UUID NOT NULL REFERENCES channels (id),
    -- NULL 이면 채널을 만들 때 함께 넣은 기본 템플릿이다
    created_by UUID REFERENCES users (id),
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    archived_at TIMESTAMPTZ,
    CONSTRAINT prompt_templates_channel_id_id_key UNIQUE (channel_id, id)
);
CREATE INDEX prompt_templates_channel_created_idx ON prompt_templates (channel_id, created_at DESC, id DESC);

-- 저장할 때마다 다음 version 의 행을 더하고 가장 큰 version 이 현재 값이다
CREATE TABLE prompt_template_versions (
    channel_id UUID NOT NULL,
    template_id UUID NOT NULL,
    version INTEGER NOT NULL,
    name VARCHAR(100) NOT NULL,
    body VARCHAR(6000) NOT NULL,
    created_by UUID REFERENCES users (id),
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (channel_id, template_id, version),
    CONSTRAINT prompt_template_versions_template_fk
        FOREIGN KEY (channel_id, template_id) REFERENCES prompt_templates (channel_id, id),
    CONSTRAINT prompt_template_versions_version CHECK (version >= 1),
    CONSTRAINT prompt_template_versions_not_blank CHECK (name ~ '\S' AND body ~ '\S')
);

-- 저장한 적이 없는 채널에는 행이 없다. 말투는 기본값으로 채우지 않는다
CREATE TABLE channel_writing_styles (
    channel_id UUID NOT NULL REFERENCES channels (id),
    version INTEGER NOT NULL,
    tone VARCHAR(1000) NOT NULL,
    audience VARCHAR(500) NOT NULL,
    -- 피할 표현. 비어 있을 수 있다. 표현마다의 글자 규칙과 중복은 앱이 본다
    avoid TEXT[] NOT NULL,
    created_by UUID NOT NULL REFERENCES users (id),
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (channel_id, version),
    CONSTRAINT channel_writing_styles_version CHECK (version >= 1),
    CONSTRAINT channel_writing_styles_not_blank CHECK (tone ~ '\S' AND audience ~ '\S'),
    -- 빈 배열의 array_ndims 는 NULL 이다
    CONSTRAINT channel_writing_styles_avoid CHECK (
        cardinality(avoid) <= 20 AND COALESCE(array_ndims(avoid), 1) = 1 AND num_nulls(VARIADIC avoid) = 0)
);

-- 이 메시지를 만든 템플릿 버전. 직접 쓴 메시지와 답변에는 없다.
-- 채운 뒤의 글은 body 에 있고, 나중에 바꾸는 것은 V12 의 conversation_messages_fixed 가 막는다
ALTER TABLE conversation_messages
    ADD COLUMN template_id UUID,
    ADD COLUMN template_version INTEGER,
    ADD CONSTRAINT conversation_messages_template_fk FOREIGN KEY (channel_id, template_id, template_version)
        REFERENCES prompt_template_versions (channel_id, template_id, version),
    ADD CONSTRAINT conversation_messages_template CHECK (
        num_nonnulls(template_id, template_version) = 0
        OR (role = 'USER' AND num_nulls(template_id, template_version) = 0));

-- 템플릿은 보관하고 되살리는 것만 바뀐다
CREATE TRIGGER prompt_templates_fixed BEFORE UPDATE ON prompt_templates
    FOR EACH ROW WHEN ((OLD.id, OLD.channel_id, OLD.created_by, OLD.created_at)
        IS DISTINCT FROM (NEW.id, NEW.channel_id, NEW.created_by, NEW.created_at))
    EXECUTE FUNCTION reject_row_change();
CREATE TRIGGER prompt_templates_no_delete BEFORE DELETE ON prompt_templates
    FOR EACH ROW EXECUTE FUNCTION reject_row_change();
CREATE TRIGGER prompt_templates_no_truncate BEFORE TRUNCATE ON prompt_templates
    FOR EACH STATEMENT EXECUTE FUNCTION reject_row_change();
CREATE TRIGGER prompt_template_versions_append_only BEFORE UPDATE OR DELETE ON prompt_template_versions
    FOR EACH ROW EXECUTE FUNCTION reject_row_change();
CREATE TRIGGER prompt_template_versions_no_truncate BEFORE TRUNCATE ON prompt_template_versions
    FOR EACH STATEMENT EXECUTE FUNCTION reject_row_change();
CREATE TRIGGER channel_writing_styles_append_only BEFORE UPDATE OR DELETE ON channel_writing_styles
    FOR EACH ROW EXECUTE FUNCTION reject_row_change();
CREATE TRIGGER channel_writing_styles_no_truncate BEFORE TRUNCATE ON channel_writing_styles
    FOR EACH STATEMENT EXECUTE FUNCTION reject_row_change();

-- 기본 템플릿 다섯 개. 목록은 최근에 만든 것부터라 뒤의 것을 1마이크로초씩 앞선 시각으로 넣어 이 순서로 보이게 한다.
-- 본문은 앱에서 저장할 때와 같은 변수 규칙을 지켜야 한다
CREATE FUNCTION add_default_prompt_templates(channel UUID) RETURNS void LANGUAGE sql AS $$
    WITH defaults AS MATERIALIZED (
        SELECT gen_random_uuid() AS id, now() - place * INTERVAL '1 microsecond' AS created_at, name, body
        FROM (VALUES
        (0, '소재 뽑기', '아래 주제로 짧은 세로 영상의 소재 후보를 10개 뽑아 주세요.

주제: {{주제}}
시청자: {{채널_시청자}}

- 후보마다 한 줄 제목, 시청자가 궁금해할 질문, 확인해야 할 사실을 적습니다.
- 서로 겹치지 않게 하고, 다른 채널의 제목이나 구성을 따라 하지 않습니다.
- 확인하지 못한 사실은 "확인 필요"라고 적고, 숫자와 출처를 지어내지 않습니다.'),
        (1, '도입부', '아래 소재로 영상의 첫 3초에 쓸 도입부를 5개 써 주세요.

소재: {{소재}}
말투: {{채널_말투}}
시청자: {{채널_시청자}}
피할 표현:
{{채널_피할표현}}

- 하나는 짧은 한 문장이고, 소리 내어 읽어 3초 안에 끝나야 합니다.
- 질문, 뜻밖의 사실, 흔한 오해처럼 서로 다른 방식으로 씁니다.
- 본문에서 답하지 않을 내용으로 관심을 끌지 않습니다.'),
        (2, '45초 대본', '아래 소재와 근거로 세로 영상의 내레이션 대본을 써 주세요.

소재: {{소재}}
근거:
{{근거}}

목표 길이: {{채널_목표길이}}초
말투: {{채널_말투}}
시청자: {{채널_시청자}}
피할 표현:
{{채널_피할표현}}

- 도입, 설명, 마무리 순서로 쓰고 소리 내어 읽어 목표 길이에 맞춥니다.
- 근거에 없는 사실, 숫자, 인용은 쓰지 않습니다. 근거가 모자라면 무엇이 더 필요한지 대본 뒤에 적습니다.
- 한 문장은 짧게 쓰고, 화면을 보지 않아도 이해되게 합니다.'),
        (3, '장면 나누기', '아래 대본을 장면으로 나눠 주세요.

대본:
{{대본}}

장면 수: {{채널_장면수}}
목표 길이: {{채널_목표길이}}초

- 장면마다 번호, 내레이션, 자막, 예상 길이(초), 화면 설명을 적습니다.
- 내레이션은 대본의 문장을 순서대로 옮기고 새 사실을 더하지 않습니다.
- 예상 길이의 합은 목표 길이에 맞춥니다.'),
        (4, '글자 없는 이미지·영상 프롬프트', '아래 장면마다 이미지 생성 프롬프트와 영상 생성 프롬프트를 하나씩 영어로 써 주세요.

장면:
{{장면}}

화풍: {{화풍}}

- 세로 9:16 화면이고, 자막이 들어갈 아래쪽은 단순하게 비웁니다.
- 글자, 숫자, 로고, 워터마크가 화면에 나오지 않게 프롬프트에 적습니다.
- 실제 인물, 특정 작가나 작품, 다른 채널의 화면을 따라 하라고 적지 않습니다.
- 영상 프롬프트에는 카메라와 사물의 움직임을 한 가지씩만 적습니다.')
        ) AS v (place, name, body)
    ), templates AS (
        INSERT INTO prompt_templates (id, channel_id, created_at) SELECT id, channel, created_at FROM defaults
    )
    INSERT INTO prompt_template_versions (channel_id, template_id, version, name, body, created_at)
    SELECT channel, id, 1, name, body, created_at FROM defaults;
$$;

-- 이 migration 을 모르는 이전 버전의 앱이 채널을 만들어도 들어가도록 트리거로 넣는다
DO $$ BEGIN PERFORM add_default_prompt_templates(id) FROM channels; END $$;

CREATE FUNCTION add_default_prompt_templates_to_new_channel() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    PERFORM add_default_prompt_templates(NEW.id);
    RETURN NULL;
END;
$$;
CREATE TRIGGER channels_default_prompt_templates AFTER INSERT ON channels
    FOR EACH ROW EXECUTE FUNCTION add_default_prompt_templates_to_new_channel();
