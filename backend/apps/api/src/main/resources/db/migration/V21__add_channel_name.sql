-- 채널의 표시 이름(#156). slug 는 주소에 쓰는 영문 이름으로 그대로 두고, 이름은 겹쳐도 된다. 글자 규칙은 앱이 본다.
-- channels 를 잠근다. 긴 트랜잭션을 기다리는 동안 이전 앱의 요청이 줄을 서지 않게, 5초 안에 잠그지 못하면 실패한다.
-- 다시 기동하면 된다
SET LOCAL lock_timeout = '5s';

ALTER TABLE channels ADD COLUMN name VARCHAR(100);

-- 이 migration 을 모르는 이전 버전의 앱은 name 을 적지 않는다. 그 INSERT 에도 이름이 있도록 slug 로 채운다.
-- slug 는 영문 소문자, 숫자, 하이픈 80자까지라 아래 제약을 항상 지킨다
CREATE FUNCTION use_slug_as_channel_name() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    NEW.name := NEW.slug;
    RETURN NEW;
END;
$$;
CREATE TRIGGER channels_default_name BEFORE INSERT ON channels
    FOR EACH ROW WHEN (NEW.name IS NULL) EXECUTE FUNCTION use_slug_as_channel_name();

UPDATE channels SET name = slug;

ALTER TABLE channels
    ALTER COLUMN name SET NOT NULL,
    ADD CONSTRAINT channels_name_not_blank CHECK (name ~ '\S');
