-- 조사 회차의 주장·근거·원문 검토를 하나의 불변 묶음으로 저장한다.
SET LOCAL lock_timeout = '5s';

CREATE TABLE claim_packs (
    channel_id UUID NOT NULL REFERENCES channels (id),
    topic_id UUID NOT NULL,
    research_revision INTEGER NOT NULL CHECK (research_revision > 0),
    PRIMARY KEY (channel_id, topic_id, research_revision),
    FOREIGN KEY (channel_id, topic_id) REFERENCES topics (channel_id, id)
);

CREATE TABLE claim_pack_seals (
    channel_id UUID NOT NULL,
    topic_id UUID NOT NULL,
    research_revision INTEGER NOT NULL,
    PRIMARY KEY (channel_id, topic_id, research_revision),
    FOREIGN KEY (channel_id, topic_id, research_revision) REFERENCES claim_packs
);

-- 같은 트랜잭션에서 묶음을 봉인해야 한다. 봉인 행이 없으면 커밋할 수 없다.
ALTER TABLE claim_packs ADD CONSTRAINT claim_packs_seal_fk
    FOREIGN KEY (channel_id, topic_id, research_revision) REFERENCES claim_pack_seals
    DEFERRABLE INITIALLY DEFERRED;

-- 데이터베이스의 로캘과 무관하게 Kotlin isBlank가 공백으로 취급하는 문자만 있는 값은 거절한다.
CREATE FUNCTION claim_has_text(value TEXT) RETURNS BOOLEAN LANGUAGE sql IMMUTABLE STRICT AS $$
    SELECT value COLLATE "C" ~ U&'[^\0009-\000D\001C-\0020\00A0\1680\2000-\200A\2028\2029\202F\205F\3000]'
$$;

CREATE TABLE claim_pack_claims (
    channel_id UUID NOT NULL,
    topic_id UUID NOT NULL,
    research_revision INTEGER NOT NULL,
    claim_position SMALLINT NOT NULL CHECK (claim_position BETWEEN 1 AND 200),
    claim_id UUID NOT NULL,
    claim_version INTEGER NOT NULL CHECK (claim_version > 0),
    statement VARCHAR(2000) NOT NULL CHECK (claim_has_text(statement)),
    scope VARCHAR(1000) NOT NULL CHECK (claim_has_text(scope)),
    claim_type VARCHAR(16) NOT NULL CHECK (claim_type IN ('FACT', 'QUESTION', 'OPINION', 'ASSUMPTION', 'ANALOGY')),
    PRIMARY KEY (channel_id, topic_id, research_revision, claim_position),
    UNIQUE (channel_id, topic_id, research_revision, claim_id),
    FOREIGN KEY (channel_id, topic_id, research_revision) REFERENCES claim_packs
);

CREATE TABLE claim_pack_evidence (
    channel_id UUID NOT NULL,
    topic_id UUID NOT NULL,
    research_revision INTEGER NOT NULL,
    claim_position SMALLINT NOT NULL,
    evidence_position SMALLINT NOT NULL CHECK (evidence_position BETWEEN 1 AND 50),
    source_version_id UUID NOT NULL,
    locator VARCHAR(1000) NOT NULL CHECK (claim_has_text(locator)),
    relation VARCHAR(8) NOT NULL CHECK (relation IN ('SUPPORTS', 'REFUTES', 'CONTEXT')),
    url VARCHAR(2048) CHECK (url ~ '^https?://[A-Za-z0-9._-]+(:[0-9]{1,5})?([/?#][!-~]*)?$'),
    PRIMARY KEY (channel_id, topic_id, research_revision, claim_position, evidence_position),
    UNIQUE (channel_id, topic_id, research_revision, claim_position, evidence_position, source_version_id),
    FOREIGN KEY (channel_id, topic_id, research_revision, claim_position) REFERENCES claim_pack_claims,
    FOREIGN KEY (channel_id, source_version_id) REFERENCES web_page_versions (channel_id, id)
);

-- 원천은 같은 원문 버전에 대해 모든 조사 회차에서 같다. 교체 여부는 회차별 판단이다.
CREATE TABLE claim_source_origins (
    channel_id UUID NOT NULL,
    source_version_id UUID NOT NULL,
    origin_id UUID NOT NULL,
    PRIMARY KEY (channel_id, source_version_id),
    UNIQUE (channel_id, source_version_id, origin_id),
    FOREIGN KEY (channel_id, source_version_id) REFERENCES web_page_versions (channel_id, id)
);

CREATE TABLE claim_pack_sources (
    channel_id UUID NOT NULL,
    topic_id UUID NOT NULL,
    research_revision INTEGER NOT NULL,
    source_version_id UUID NOT NULL,
    origin_id UUID NOT NULL,
    superseded BOOLEAN NOT NULL,
    PRIMARY KEY (channel_id, topic_id, research_revision, source_version_id),
    FOREIGN KEY (channel_id, topic_id, research_revision) REFERENCES claim_packs,
    FOREIGN KEY (channel_id, source_version_id, origin_id) REFERENCES claim_source_origins (channel_id, source_version_id, origin_id)
);

CREATE TABLE claim_evidence_reviews (
    channel_id UUID NOT NULL,
    topic_id UUID NOT NULL,
    research_revision INTEGER NOT NULL,
    claim_position SMALLINT NOT NULL,
    evidence_position SMALLINT NOT NULL,
    source_version_id UUID NOT NULL,
    locator_confirmed BOOLEAN NOT NULL,
    rights_confirmed BOOLEAN NOT NULL,
    expires_at TIMESTAMPTZ,
    finding VARCHAR(16) NOT NULL CHECK (finding IN ('UNCHECKED', 'DIRECT', 'AUTHORITATIVE', 'PARTIAL', 'REFUTES', 'CONTEXT')),
    PRIMARY KEY (channel_id, topic_id, research_revision, claim_position, evidence_position),
    FOREIGN KEY (channel_id, topic_id, research_revision, claim_position, evidence_position, source_version_id)
        REFERENCES claim_pack_evidence (channel_id, topic_id, research_revision, claim_position, evidence_position, source_version_id),
    FOREIGN KEY (channel_id, topic_id, research_revision, source_version_id) REFERENCES claim_pack_sources
);

CREATE FUNCTION require_open_claim_pack() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    -- 커밋된 묶음에는 반드시 봉인이 있다. 행을 추가할 수 있는 것은 이 트랜잭션이 만드는 묶음뿐이다.
    IF NOT EXISTS (
        SELECT FROM claim_packs
        WHERE (channel_id, topic_id, research_revision) = (NEW.channel_id, NEW.topic_id, NEW.research_revision)
    ) OR EXISTS (
        SELECT FROM claim_pack_seals
        WHERE (channel_id, topic_id, research_revision) = (NEW.channel_id, NEW.topic_id, NEW.research_revision)
    ) THEN
        RAISE EXCEPTION 'claim pack is absent or sealed' USING ERRCODE = 'restrict_violation';
    END IF;
    RETURN NEW;
END;
$$;

CREATE FUNCTION check_claim_pack_seal() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NOT EXISTS (
        SELECT FROM claim_pack_claims
        WHERE (channel_id, topic_id, research_revision) = (NEW.channel_id, NEW.topic_id, NEW.research_revision)
    ) THEN
        RAISE EXCEPTION 'claim pack requires at least one claim' USING ERRCODE = 'check_violation';
    END IF;

    -- 같은 위치가 근거 배열에 여러 번 있어도 검토는 하나다. 긴 locator에는 인덱스를 만들지 않는다.
    IF EXISTS (
        SELECT
        FROM claim_evidence_reviews r
        JOIN claim_pack_evidence e USING (channel_id, topic_id, research_revision, claim_position, evidence_position, source_version_id)
        WHERE (channel_id, topic_id, research_revision) = (NEW.channel_id, NEW.topic_id, NEW.research_revision)
        GROUP BY claim_position, source_version_id, locator
        HAVING count(*) > 1
    ) THEN
        RAISE EXCEPTION 'duplicate claim evidence review' USING ERRCODE = 'unique_violation';
    END IF;
    RETURN NEW;
END;
$$;

CREATE FUNCTION require_http_claim_source() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NOT EXISTS (
        SELECT FROM web_page_versions WHERE channel_id = NEW.channel_id AND id = NEW.source_version_id AND provider = 'HTTP'
    ) THEN
        RAISE EXCEPTION 'claim evidence review requires a saved HTTP page' USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER active_claim_pack BEFORE INSERT ON claim_packs
    FOR EACH ROW EXECUTE FUNCTION check_archive_on_start();
CREATE TRIGGER active_claim_source BEFORE INSERT ON claim_source_origins
    FOR EACH ROW EXECUTE FUNCTION check_archive_on_start();
CREATE TRIGGER claim_source_http BEFORE INSERT ON claim_source_origins
    FOR EACH ROW EXECUTE FUNCTION require_http_claim_source();
CREATE TRIGGER claim_pack_seal_valid BEFORE INSERT ON claim_pack_seals
    FOR EACH ROW EXECUTE FUNCTION check_claim_pack_seal();
CREATE TRIGGER claim_pack_claims_open BEFORE INSERT ON claim_pack_claims
    FOR EACH ROW EXECUTE FUNCTION require_open_claim_pack();
CREATE TRIGGER claim_pack_evidence_open BEFORE INSERT ON claim_pack_evidence
    FOR EACH ROW EXECUTE FUNCTION require_open_claim_pack();
CREATE TRIGGER claim_pack_sources_open BEFORE INSERT ON claim_pack_sources
    FOR EACH ROW EXECUTE FUNCTION require_open_claim_pack();
CREATE TRIGGER claim_evidence_reviews_open BEFORE INSERT ON claim_evidence_reviews
    FOR EACH ROW EXECUTE FUNCTION require_open_claim_pack();

DO $$
DECLARE
    table_name TEXT;
BEGIN
    FOREACH table_name IN ARRAY ARRAY[
        'claim_packs', 'claim_pack_seals', 'claim_pack_claims', 'claim_pack_evidence',
        'claim_source_origins', 'claim_pack_sources', 'claim_evidence_reviews'
    ] LOOP
        EXECUTE format('CREATE TRIGGER append_only BEFORE UPDATE OR DELETE ON %I
                        FOR EACH ROW EXECUTE FUNCTION reject_row_change()', table_name);
        EXECUTE format('CREATE TRIGGER no_truncate BEFORE TRUNCATE ON %I
                        FOR EACH STATEMENT EXECUTE FUNCTION reject_row_change()', table_name);
    END LOOP;
END;
$$;
