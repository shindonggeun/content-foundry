-- GPT 대화의 도구가 검색하고 읽은 기록(ADR-055). 네 테이블 모두 추가만 한다.
-- 검색 결과는 근거가 아니다. 근거 후보는 본문을 읽어 저장한 web_page_versions 뿐이다.

CREATE TABLE web_searches (
    id UUID PRIMARY KEY,
    channel_id UUID NOT NULL,
    -- 검색을 시킨 답변
    message_id UUID NOT NULL,
    provider VARCHAR(16) NOT NULL,
    -- 검색 서버에 보낸 그대로
    query VARCHAR(200) NOT NULL,
    outcome VARCHAR(8) NOT NULL,
    -- 값의 목록은 openapi 가 정본이다. 이유가 늘어도 migration 이 필요 없게 형식만 본다
    reason VARCHAR(32),
    http_status SMALLINT,
    result_count SMALLINT NOT NULL,
    -- 답하지 않은 검색 엔진. [{"engine","message"}]
    unresponsive JSONB NOT NULL DEFAULT '[]'::jsonb,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT web_searches_message_fk FOREIGN KEY (channel_id, message_id)
        REFERENCES conversation_messages (channel_id, id),
    CONSTRAINT web_searches_channel_id_id_key UNIQUE (channel_id, id),
    CONSTRAINT web_searches_provider CHECK (provider IN ('FAKE', 'SEARXNG')),
    CONSTRAINT web_searches_query_not_blank CHECK (query ~ '\S'),
    CONSTRAINT web_searches_outcome CHECK (
        outcome IN ('OK', 'FAILED')
        AND (outcome = 'FAILED') = (reason IS NOT NULL)
        AND (reason IS NULL OR reason ~ '^[A-Z][A-Z0-9_]+$')),
    CONSTRAINT web_searches_http_status CHECK (http_status BETWEEN 100 AND 999),
    CONSTRAINT web_searches_result_count CHECK (result_count BETWEEN 0 AND 8 AND (outcome = 'OK' OR result_count = 0)),
    CONSTRAINT web_searches_unresponsive_array CHECK (jsonb_typeof(unresponsive) = 'array')
);
CREATE INDEX web_searches_message_idx ON web_searches (channel_id, message_id);

CREATE TABLE web_search_results (
    search_id UUID NOT NULL,
    channel_id UUID NOT NULL,
    seq SMALLINT NOT NULL,
    url VARCHAR(2048) NOT NULL,
    -- url 의 SHA-256. 긴 주소 대신 찾는 키로 쓴다
    url_hash VARCHAR(64) NOT NULL,
    title VARCHAR(200) NOT NULL,
    snippet VARCHAR(300) NOT NULL,
    engine VARCHAR(64),
    PRIMARY KEY (search_id, seq),
    CONSTRAINT web_search_results_search_fk FOREIGN KEY (channel_id, search_id) REFERENCES web_searches (channel_id, id),
    CONSTRAINT web_search_results_seq CHECK (seq BETWEEN 1 AND 8),
    CONSTRAINT web_search_results_url_format CHECK (url ~ '^https?://[!-~]+$'),
    CONSTRAINT web_search_results_url_hash_format CHECK (url_hash ~ '^[0-9a-f]{64}$')
);
CREATE INDEX web_search_results_url_idx ON web_search_results (channel_id, url_hash);

-- 읽어서 저장한 본문. 내용이 바뀌면 새 버전이고, 같으면 있던 버전을 다시 가리킨다
CREATE TABLE web_page_versions (
    id UUID PRIMARY KEY,
    channel_id UUID NOT NULL REFERENCES channels (id),
    -- 읽으려던 주소. 옮겨 간 주소는 final_url 이다
    url VARCHAR(2048) NOT NULL,
    url_hash VARCHAR(64) NOT NULL,
    version_no INTEGER NOT NULL,
    -- body 의 UTF-8 SHA-256
    content_hash VARCHAR(64) NOT NULL,
    -- FAKE 는 근거 후보가 될 수 없다
    provider VARCHAR(16) NOT NULL,
    final_url VARCHAR(2048) NOT NULL,
    media_type VARCHAR(32) NOT NULL,
    title VARCHAR(300),
    published_at TIMESTAMPTZ,
    body TEXT NOT NULL,
    -- 뒤를 잘라 저장했다
    truncated BOOLEAN NOT NULL,
    fetched_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT web_page_versions_channel_id_id_key UNIQUE (channel_id, id),
    CONSTRAINT web_page_versions_version_key UNIQUE (channel_id, url_hash, version_no),
    CONSTRAINT web_page_versions_content_key UNIQUE (channel_id, url_hash, content_hash),
    CONSTRAINT web_page_versions_url_format CHECK (url ~ '^https?://[!-~]+$' AND final_url ~ '^https?://[!-~]+$'),
    CONSTRAINT web_page_versions_hash_format CHECK (url_hash ~ '^[0-9a-f]{64}$' AND content_hash ~ '^[0-9a-f]{64}$'),
    CONSTRAINT web_page_versions_version_no CHECK (version_no >= 1),
    CONSTRAINT web_page_versions_provider CHECK (provider IN ('FAKE', 'HTTP')),
    CONSTRAINT web_page_versions_body CHECK (body ~ '\S' AND char_length(body) <= 100000)
);

CREATE TABLE web_page_reads (
    id UUID PRIMARY KEY,
    channel_id UUID NOT NULL,
    -- 읽기를 시킨 답변
    message_id UUID NOT NULL,
    url VARCHAR(2048) NOT NULL,
    url_hash VARCHAR(64) NOT NULL,
    outcome VARCHAR(8) NOT NULL,
    reason VARCHAR(32),
    http_status SMALLINT,
    version_id UUID,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT web_page_reads_message_fk FOREIGN KEY (channel_id, message_id)
        REFERENCES conversation_messages (channel_id, id),
    CONSTRAINT web_page_reads_version_fk FOREIGN KEY (channel_id, version_id)
        REFERENCES web_page_versions (channel_id, id),
    CONSTRAINT web_page_reads_url_format CHECK (url ~ '^https?://[!-~]+$'),
    CONSTRAINT web_page_reads_url_hash_format CHECK (url_hash ~ '^[0-9a-f]{64}$'),
    CONSTRAINT web_page_reads_outcome CHECK (
        outcome IN ('OK', 'FAILED')
        AND (outcome = 'OK') = (version_id IS NOT NULL)
        AND (outcome = 'FAILED') = (reason IS NOT NULL)
        AND (reason IS NULL OR reason ~ '^[A-Z][A-Z0-9_]+$')),
    CONSTRAINT web_page_reads_http_status CHECK (http_status BETWEEN 100 AND 999)
);
CREATE INDEX web_page_reads_message_idx ON web_page_reads (channel_id, message_id);

-- V2 의 reject_row_change() 를 그대로 쓴다
CREATE TRIGGER web_searches_append_only BEFORE UPDATE OR DELETE ON web_searches
    FOR EACH ROW EXECUTE FUNCTION reject_row_change();
CREATE TRIGGER web_searches_no_truncate BEFORE TRUNCATE ON web_searches
    FOR EACH STATEMENT EXECUTE FUNCTION reject_row_change();
CREATE TRIGGER web_search_results_append_only BEFORE UPDATE OR DELETE ON web_search_results
    FOR EACH ROW EXECUTE FUNCTION reject_row_change();
CREATE TRIGGER web_search_results_no_truncate BEFORE TRUNCATE ON web_search_results
    FOR EACH STATEMENT EXECUTE FUNCTION reject_row_change();
CREATE TRIGGER web_page_versions_append_only BEFORE UPDATE OR DELETE ON web_page_versions
    FOR EACH ROW EXECUTE FUNCTION reject_row_change();
CREATE TRIGGER web_page_versions_no_truncate BEFORE TRUNCATE ON web_page_versions
    FOR EACH STATEMENT EXECUTE FUNCTION reject_row_change();
CREATE TRIGGER web_page_reads_append_only BEFORE UPDATE OR DELETE ON web_page_reads
    FOR EACH ROW EXECUTE FUNCTION reject_row_change();
CREATE TRIGGER web_page_reads_no_truncate BEFORE TRUNCATE ON web_page_reads
    FOR EACH STATEMENT EXECUTE FUNCTION reject_row_change();
