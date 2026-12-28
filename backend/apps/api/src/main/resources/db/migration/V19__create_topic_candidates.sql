-- 소재 출처, 후보, 신호, 예약 실행(ADR-060). 묶기와 점수의 규칙은 앱이 본다.
-- FK 가 channels, users, topics, jobs 를 잠근다. 긴 트랜잭션을 기다리는 동안 이전 앱의 쓰기가 줄을 서지 않게,
-- 5초 안에 잠그지 못하면 실패한다. 다시 기동하면 된다
SET LOCAL lock_timeout = '5s';

-- 등록한 RSS·Atom 주소. 보관하면 더 읽지 않는다. 채널당 20개 한도는 앱이 본다
CREATE TABLE topic_sources (
    id UUID PRIMARY KEY,
    channel_id UUID NOT NULL REFERENCES channels (id),
    name VARCHAR(100) NOT NULL,
    url VARCHAR(2048) NOT NULL,
    url_hash VARCHAR(64) NOT NULL,
    archived_at TIMESTAMPTZ,
    created_by UUID NOT NULL REFERENCES users (id),
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT topic_sources_channel_id_id_key UNIQUE (channel_id, id),
    CONSTRAINT topic_sources_name_not_blank CHECK (name ~ '\S'),
    CONSTRAINT topic_sources_url_format CHECK (url ~ '^https://\S+$'),
    CONSTRAINT topic_sources_hash_format CHECK (url_hash ~ '^[0-9a-f]{64}$')
);
CREATE UNIQUE INDEX topic_sources_active_url_key ON topic_sources (channel_id, url_hash) WHERE archived_at IS NULL;

-- 예약 실행. 작업보다 먼저 넣어 채널의 하루에 하나만 생기게 한다. 사람이 접수한 실행은 작업만 있다
CREATE TABLE discovery_runs (
    -- 작업의 ID 와 같다
    id UUID PRIMARY KEY,
    channel_id UUID NOT NULL REFERENCES channels (id),
    -- 채널 시간대의 날짜
    run_date DATE NOT NULL,
    -- 고르기가 끝나기 전에는 NULL 이다
    pick_outcome VARCHAR(16),
    -- 고를 때 확인을 기다리던 수. SUPERSEDED 는 세지 않는다
    waiting_count INTEGER,
    picked_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT discovery_runs_channel_id_id_key UNIQUE (channel_id, id),
    CONSTRAINT discovery_runs_channel_date_key UNIQUE (channel_id, run_date),
    CONSTRAINT discovery_runs_job_fk FOREIGN KEY (channel_id, id) REFERENCES jobs (channel_id, id)
        DEFERRABLE INITIALLY DEFERRED,
    CONSTRAINT discovery_runs_outcome CHECK (
        pick_outcome IN ('PICKED', 'WAITING_LIMIT', 'NO_CANDIDATE', 'SUPERSEDED')),
    CONSTRAINT discovery_runs_picked CHECK (
        CASE WHEN pick_outcome IS NULL THEN num_nonnulls(waiting_count, picked_at) = 0
        ELSE picked_at IS NOT NULL AND (waiting_count IS NULL) = (pick_outcome = 'SUPERSEDED') END),
    CONSTRAINT discovery_runs_waiting CHECK (waiting_count >= 0)
);

CREATE TABLE topic_candidates (
    id UUID PRIMARY KEY,
    channel_id UUID NOT NULL REFERENCES channels (id),
    -- 처음 들어온 문장. 뒤에 묶인 문장은 신호에 있다
    question VARCHAR(200) NOT NULL,
    question_hash VARCHAR(64) NOT NULL,
    memo VARCHAR(2000),
    status VARCHAR(16) NOT NULL DEFAULT 'OPEN',
    score_version VARCHAR(16) NOT NULL,
    score_components JSONB NOT NULL,
    -- 확인한 항목의 점수와 만점의 합
    known_points INTEGER NOT NULL,
    known_maximum INTEGER NOT NULL,
    -- 순서에만 쓴다. 확인하지 못한 항목을 만점의 40% 로 보고 정수로 두려고 5를 곱했다
    rank_points INTEGER NOT NULL GENERATED ALWAYS AS (5 * known_points + 2 * (100 - known_maximum)) STORED,
    -- 아래 넷은 선택할 때 함께 정해지고, 뒤에 제외해도 남는다
    topic_id UUID,
    selected_at TIMESTAMPTZ,
    -- 사람이 골랐으면 selected_by, 예약 실행이 골랐으면 selected_run_id
    selected_by UUID REFERENCES users (id),
    selected_run_id UUID,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT topic_candidates_channel_id_id_key UNIQUE (channel_id, id),
    CONSTRAINT topic_candidates_question_key UNIQUE (channel_id, question_hash),
    CONSTRAINT topic_candidates_topic_key UNIQUE (topic_id),
    CONSTRAINT topic_candidates_topic_fk FOREIGN KEY (channel_id, topic_id) REFERENCES topics (channel_id, id),
    CONSTRAINT topic_candidates_run_fk
        FOREIGN KEY (channel_id, selected_run_id) REFERENCES discovery_runs (channel_id, id),
    CONSTRAINT topic_candidates_text_not_blank CHECK (question ~ '\S' AND memo ~ '\S'),
    CONSTRAINT topic_candidates_hash_format CHECK (question_hash ~ '^[0-9a-f]{64}$'),
    CONSTRAINT topic_candidates_status CHECK (status IN ('OPEN', 'HOLD', 'REJECTED', 'SELECTED')),
    CONSTRAINT topic_candidates_score CHECK (
        jsonb_typeof(score_components) = 'object'
        AND known_points BETWEEN 0 AND known_maximum AND known_maximum <= 100),
    CONSTRAINT topic_candidates_selection CHECK (
        CASE WHEN topic_id IS NULL
            THEN status <> 'SELECTED' AND num_nonnulls(selected_at, selected_by, selected_run_id) = 0
        ELSE status IN ('SELECTED', 'REJECTED') AND selected_at IS NOT NULL
            AND num_nonnulls(selected_by, selected_run_id) = 1 END)
);
-- 채널의 후보 목록과 예약 선택의 순서
CREATE INDEX topic_candidates_rank_idx ON topic_candidates (channel_id, rank_points DESC, created_at, id);

-- 후보가 나온 자리. 피드의 요약과 본문은 저장하지 않는다
CREATE TABLE discovery_signals (
    id UUID PRIMARY KEY,
    channel_id UUID NOT NULL,
    candidate_id UUID NOT NULL,
    kind VARCHAR(16) NOT NULL,
    source_id UUID,
    item_hash VARCHAR(64),
    title VARCHAR(200) NOT NULL,
    -- 보여 주기만 하고 접속하지 않는다
    link VARCHAR(2048),
    published_at TIMESTAMPTZ,
    -- 사람이 매긴 항목별 0~5점. 매기지 않은 항목은 키가 없다
    ratings JSONB,
    -- 피드에서 왔으면 NULL 이다
    created_by UUID REFERENCES users (id),
    -- 후보를 잠근 뒤의 시각이다. 트랜잭션을 시작한 시각이면 나중에 매긴 점수가 앞선 것으로 보일 수 있다
    observed_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    CONSTRAINT discovery_signals_candidate_fk
        FOREIGN KEY (channel_id, candidate_id) REFERENCES topic_candidates (channel_id, id),
    CONSTRAINT discovery_signals_source_fk FOREIGN KEY (channel_id, source_id) REFERENCES topic_sources (channel_id, id),
    CONSTRAINT discovery_signals_item_key UNIQUE (channel_id, source_id, item_hash),
    CONSTRAINT discovery_signals_kind CHECK (kind IN ('RSS', 'CSV', 'MANUAL', 'IDEA')),
    CONSTRAINT discovery_signals_origin CHECK (
        CASE WHEN kind = 'RSS' THEN num_nulls(source_id, item_hash) = 0 AND created_by IS NULL
        ELSE num_nonnulls(source_id, item_hash, published_at) = 0 AND created_by IS NOT NULL END),
    CONSTRAINT discovery_signals_hash_format CHECK (item_hash ~ '^[0-9a-f]{64}$'),
    CONSTRAINT discovery_signals_title_not_blank CHECK (title ~ '\S'),
    CONSTRAINT discovery_signals_link_format CHECK (link ~ '^https?://\S+$'),
    -- strict 가 아니면 배열을 풀어 봐서 [3] 이 통과한다
    CONSTRAINT discovery_signals_ratings CHECK (
        ratings IS NULL OR (kind IN ('MANUAL', 'IDEA') AND jsonb_typeof(ratings) = 'object'
            AND NOT jsonb_path_exists(ratings, 'strict $.* ? (@.type() <> "number" || @ < 0 || @ > 5)')))
);
CREATE INDEX discovery_signals_candidate_idx ON discovery_signals (candidate_id, observed_at);
CREATE TRIGGER discovery_signals_append_only BEFORE UPDATE OR DELETE ON discovery_signals
    FOR EACH ROW EXECUTE FUNCTION reject_row_change();
CREATE TRIGGER discovery_signals_no_truncate BEFORE TRUNCATE ON discovery_signals
    FOR EACH STATEMENT EXECUTE FUNCTION reject_row_change();

-- 작업마다 출처를 읽은 결과. 다시 실행하면 SUCCEEDED 인 출처는 건너뛴다
CREATE TABLE discovery_source_results (
    channel_id UUID NOT NULL,
    job_id UUID NOT NULL,
    source_id UUID NOT NULL,
    status VARCHAR(16) NOT NULL,
    error_code VARCHAR(64),
    item_count INTEGER,
    finished_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (job_id, source_id),
    CONSTRAINT discovery_source_results_job_fk FOREIGN KEY (channel_id, job_id) REFERENCES jobs (channel_id, id),
    CONSTRAINT discovery_source_results_source_fk
        FOREIGN KEY (channel_id, source_id) REFERENCES topic_sources (channel_id, id),
    CONSTRAINT discovery_source_results_status CHECK (
        CASE status WHEN 'SUCCEEDED' THEN error_code IS NULL AND item_count IS NOT NULL
        WHEN 'FAILED' THEN error_code IS NOT NULL AND item_count IS NULL ELSE FALSE END),
    CONSTRAINT discovery_source_results_error_format CHECK (error_code ~ '^[A-Z][A-Z0-9_]{1,63}$'),
    CONSTRAINT discovery_source_results_items CHECK (item_count >= 0)
);
