-- 공급사 예산: 계정, 가격, 한도, 관측, 요청, 예약, 원장 (#23, ADR-007, ADR-059).
-- 금액은 NUMERIC(21,9) 다. 계약의 10진 문자열(정수 12자리, 소수 9자리)과 범위가 같다. NaN 은 모든 수보다 커서 따로 막는다.
-- 한도별 예약과 사용의 합은 열로 두지 않고 budget_ledger 를 더해 구한다. 값이 한 곳에만 있어 어긋나지 않는다.
-- 이미 있는 테이블을 가리키는 FK 가 없어 기존 테이블을 잠그지 않는다. 초기 행도 넣지 않는다.

CREATE TABLE provider_accounts (
    id UUID PRIMARY KEY,
    provider VARCHAR(40) NOT NULL,
    -- 같은 공급사의 계정을 화면에서 구분하는 이름. 외부 계정 식별자나 비밀 값을 넣지 않는다
    label VARCHAR(60) NOT NULL,
    source_mode VARCHAR(20) NOT NULL,
    -- 꺼진 채로 만든다. 켜야 예약할 수 있다
    enabled BOOLEAN NOT NULL DEFAULT false,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT provider_accounts_label_key UNIQUE (provider, label),
    CONSTRAINT provider_accounts_provider_format CHECK (provider ~ '^[A-Z][A-Z0-9_]*$'),
    CONSTRAINT provider_accounts_label_not_blank CHECK (label ~ '\S'),
    CONSTRAINT provider_accounts_source_mode
        CHECK (source_mode IN ('MOCK', 'MANUAL_IMPORT', 'LOCAL', 'OFFICIAL_API'))
);
-- 관측이 필요한지와 영수증 대조가 source_mode 를 따른다. 요청이 생긴 뒤에 바뀌면 안 된다
CREATE TRIGGER provider_accounts_fixed BEFORE UPDATE ON provider_accounts
    FOR EACH ROW WHEN ((OLD.id, OLD.provider, OLD.source_mode) IS DISTINCT FROM (NEW.id, NEW.provider, NEW.source_mode))
    EXECUTE FUNCTION reject_row_change();

-- 가격이 바뀌면 새 행을 넣는다. 요청은 예약할 때의 행을 가리킨다
CREATE TABLE provider_price_versions (
    id UUID PRIMARY KEY,
    provider VARCHAR(40) NOT NULL,
    model VARCHAR(80) NOT NULL,
    capability VARCHAR(40) NOT NULL,
    unit VARCHAR(20) NOT NULL,
    -- 현금이 들지 않는다(모의, 무료 한도). 가격을 빠뜨린 행이 무료로 읽히지 않게 직접 적는다
    cash_free BOOLEAN NOT NULL,
    -- 현금이 들지 않으면 둘 다 NULL 이다. 0 으로 적지 않는다
    price_per_unit NUMERIC(21, 9),
    currency VARCHAR(3),
    effective_at TIMESTAMPTZ NOT NULL,
    checked_at TIMESTAMPTZ NOT NULL,
    source_url VARCHAR(500),
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT provider_price_versions_key UNIQUE (provider, model, capability, unit, effective_at),
    CONSTRAINT provider_price_versions_provider_format CHECK (provider ~ '^[A-Z][A-Z0-9_]*$'),
    CONSTRAINT provider_price_versions_model_not_blank CHECK (model ~ '\S'),
    CONSTRAINT provider_price_versions_capability_format CHECK (capability ~ '^[A-Z][A-Z0-9_]*$'),
    CONSTRAINT provider_price_versions_unit
        CHECK (unit IN ('USD', 'CREDITS', 'CHARACTERS', 'IMAGES', 'SECONDS', 'QUOTA_UNITS')),
    CONSTRAINT provider_price_versions_cash CHECK ((price_per_unit IS NULL) = (currency IS NULL)),
    CONSTRAINT provider_price_versions_cash_free CHECK (cash_free = (currency IS NULL)),
    CONSTRAINT provider_price_versions_price_positive CHECK (price_per_unit > 0 AND price_per_unit <> 'NaN'),
    CONSTRAINT provider_price_versions_currency_format CHECK (currency ~ '^[A-Z]{3}$'),
    CONSTRAINT provider_price_versions_source_url CHECK (source_url ~ '^https://')
);
CREATE TRIGGER provider_price_versions_append_only BEFORE UPDATE OR DELETE ON provider_price_versions
    FOR EACH ROW EXECUTE FUNCTION reject_row_change();
CREATE TRIGGER provider_price_versions_no_truncate BEFORE TRUNCATE ON provider_price_versions
    FOR EACH STATEMENT EXECUTE FUNCTION reject_row_change();

-- 한도 한 줄(account_id, pool_kind, unit)의 기간 하나가 한 행이다. 기간이 바뀌면 새 행을 만들고 앞 행은 그대로 둔다
CREATE TABLE quota_pools (
    id UUID PRIMARY KEY,
    account_id UUID NOT NULL REFERENCES provider_accounts (id),
    pool_kind VARCHAR(40) NOT NULL,
    unit VARCHAR(20) NOT NULL,
    period_key VARCHAR(32) NOT NULL,
    starts_at TIMESTAMPTZ NOT NULL,
    ends_at TIMESTAMPTZ NOT NULL,
    -- 다음 기간 행을 만드는 규칙. NONE 은 만들지 않는다. 끝나면 예약할 수 없다
    period_unit VARCHAR(8) NOT NULL,
    -- MONTH 의 시작일. 29~31 일은 달마다 길이가 달라 받지 않는다
    anchor_day SMALLINT NOT NULL DEFAULT 1,
    reset_timezone VARCHAR(80) NOT NULL,
    -- 앱이 정한 상한. 기본 0 이라 정하기 전에는 아무것도 예약되지 않는다
    app_limit NUMERIC(21, 9) NOT NULL DEFAULT 0,
    -- NULL 이 아니면 새 예약을 받지 않는다. 다음 기간 행이 이어받는다
    blocked_reason VARCHAR(20),
    -- 이 기간에 이미 남긴 사용률 경고. app_limit 을 바꾸면 0 으로 돌아간다
    alerted_percent SMALLINT NOT NULL DEFAULT 0,
    -- app_limit 과 blocked_reason 의 버전. If-Match 에 쓴다
    version INTEGER NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT quota_pools_period_key UNIQUE (account_id, pool_kind, unit, period_key),
    CONSTRAINT quota_pools_period_start_key UNIQUE (account_id, pool_kind, unit, starts_at),
    -- 예약이 계정과 단위까지 함께 가리킨다
    CONSTRAINT quota_pools_id_unit_key UNIQUE (id, account_id, unit),
    CONSTRAINT quota_pools_kind_format CHECK (pool_kind ~ '^[A-Z][A-Z0-9_]*$'),
    CONSTRAINT quota_pools_unit CHECK (unit IN ('USD', 'CREDITS', 'CHARACTERS', 'IMAGES', 'SECONDS', 'QUOTA_UNITS')),
    CONSTRAINT quota_pools_period_key_format CHECK (period_key ~ '^[!-~]+$'),
    CONSTRAINT quota_pools_period_order CHECK (ends_at > starts_at),
    CONSTRAINT quota_pools_period_unit CHECK (period_unit IN ('DAY', 'MONTH', 'NONE')),
    CONSTRAINT quota_pools_anchor_day CHECK (anchor_day BETWEEN 1 AND 28),
    -- 첫 행은 손으로 넣는다. 규칙과 어긋나면 다음 기간을 여는 예약이 예외로 끝난다
    -- 'KST' 나 'asia/seoul' 은 PostgreSQL 만 읽고 앱은 읽지 못한다
    CONSTRAINT quota_pools_reset_timezone_format
        CHECK (reset_timezone ~ '^(UTC|[A-Z][A-Za-z0-9_]*(/[A-Z][A-Za-z0-9_+-]*)+)$'),
    -- 하루의 시작은 날짜가 막 바뀐 시각이다. 시계가 자정에 바뀌는 날은 0시가 없거나 두 번이라 시각으로 비교하지 않는다
    CONSTRAINT quota_pools_period_rule CHECK (
        CASE WHEN period_unit = 'NONE' THEN (starts_at AT TIME ZONE reset_timezone) IS NOT NULL
        ELSE (starts_at AT TIME ZONE reset_timezone)::date
                > ((starts_at - INTERVAL '1 microsecond') AT TIME ZONE reset_timezone)::date
            AND (ends_at AT TIME ZONE reset_timezone)::date
                > ((ends_at - INTERVAL '1 microsecond') AT TIME ZONE reset_timezone)::date
            AND (period_unit <> 'MONTH' OR EXTRACT(DAY FROM starts_at AT TIME ZONE reset_timezone) = anchor_day)
            AND (ends_at AT TIME ZONE reset_timezone)::date = (starts_at AT TIME ZONE reset_timezone)::date
                + CASE period_unit WHEN 'DAY' THEN INTERVAL '1 day' ELSE INTERVAL '1 month' END
        END),
    CONSTRAINT quota_pools_app_limit CHECK (app_limit >= 0 AND app_limit <> 'NaN'),
    CONSTRAINT quota_pools_blocked_reason CHECK (blocked_reason IN ('UNEXPECTED_USAGE', 'CASH_CHARGED', 'MANUAL')),
    CONSTRAINT quota_pools_alerted_percent CHECK (alerted_percent IN (0, 50, 80, 95, 100)),
    CONSTRAINT quota_pools_version CHECK (version >= 1)
);
CREATE TRIGGER quota_pools_fixed BEFORE UPDATE ON quota_pools
    FOR EACH ROW WHEN (
        (OLD.id, OLD.account_id, OLD.pool_kind, OLD.unit, OLD.period_key, OLD.starts_at, OLD.ends_at,
         OLD.period_unit, OLD.anchor_day, OLD.reset_timezone, OLD.created_at)
        IS DISTINCT FROM
        (NEW.id, NEW.account_id, NEW.pool_kind, NEW.unit, NEW.period_key, NEW.starts_at, NEW.ends_at,
         NEW.period_unit, NEW.anchor_day, NEW.reset_timezone, NEW.created_at))
    EXECUTE FUNCTION reject_row_change();

-- 공급사 화면에서 본 남은 양. 고치지 않고 새로 넣는다
CREATE TABLE quota_observations (
    id UUID PRIMARY KEY,
    pool_id UUID NOT NULL REFERENCES quota_pools (id),
    provider_remaining NUMERIC(21, 9) NOT NULL,
    -- 그 값의 기준 시각
    observed_at TIMESTAMPTZ NOT NULL,
    -- observed_at 까지 이 pool 에 정산한 사용량의 합. 이 뒤에 정산한 양만 남은 양에서 뺀다
    settled_watermark NUMERIC(30, 9) NOT NULL,
    recorded_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT quota_observations_as_of_key UNIQUE (pool_id, observed_at),
    CONSTRAINT quota_observations_remaining CHECK (provider_remaining >= 0 AND provider_remaining <> 'NaN'),
    CONSTRAINT quota_observations_watermark CHECK (settled_watermark >= 0 AND settled_watermark <> 'NaN'),
    CONSTRAINT quota_observations_not_future CHECK (observed_at <= recorded_at)
);
CREATE TRIGGER quota_observations_append_only BEFORE UPDATE OR DELETE ON quota_observations
    FOR EACH ROW EXECUTE FUNCTION reject_row_change();
CREATE TRIGGER quota_observations_no_truncate BEFORE TRUNCATE ON quota_observations
    FOR EACH STATEMENT EXECUTE FUNCTION reject_row_change();

CREATE TABLE provider_requests (
    id UUID PRIMARY KEY,
    -- 작업이 낸 요청은 <jobId>:<generation>
    request_key VARCHAR(200) NOT NULL,
    -- 요청을 낸 작업. FK 를 걸지 않는다. 사람이 낸 요청은 NULL 이고, 테스트가 jobs 를 TRUNCATE 한다
    job_id UUID,
    account_id UUID NOT NULL REFERENCES provider_accounts (id),
    price_version_id UUID NOT NULL REFERENCES provider_price_versions (id),
    model VARCHAR(80) NOT NULL,
    capability VARCHAR(40) NOT NULL,
    unit VARCHAR(20) NOT NULL,
    estimated_max NUMERIC(21, 9) NOT NULL,
    input_hash VARCHAR(64) NOT NULL,
    state VARCHAR(12) NOT NULL DEFAULT 'RESERVED',
    -- submit 을 부르기 직전에 적는다. 값이 있으면 보냈을 수 있다
    submit_started_at TIMESTAMPTZ,
    -- 공급사가 준 참조. 접수를 확인한 뒤에만 있다
    external_id VARCHAR(200),
    -- 닫을 때 적는다. 해제는 0 이다
    actual NUMERIC(21, 9),
    -- 영수증이 알려 준 현금. NULL 은 모른다는 뜻이다
    cash_amount NUMERIC(21, 9),
    cash_currency VARCHAR(3),
    closed_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT provider_requests_key UNIQUE (request_key),
    -- 예약이 계정, 단위, 예상 최대치까지 함께 가리킨다
    CONSTRAINT provider_requests_id_unit_key UNIQUE (id, account_id, unit, estimated_max),
    CONSTRAINT provider_requests_key_format CHECK (request_key ~ '^[!-~]+$'),
    CONSTRAINT provider_requests_model_not_blank CHECK (model ~ '\S'),
    CONSTRAINT provider_requests_capability_format CHECK (capability ~ '^[A-Z][A-Z0-9_]*$'),
    CONSTRAINT provider_requests_unit CHECK (unit IN ('USD', 'CREDITS', 'CHARACTERS', 'IMAGES', 'SECONDS', 'QUOTA_UNITS')),
    CONSTRAINT provider_requests_estimated_max CHECK (estimated_max > 0 AND estimated_max <> 'NaN'),
    CONSTRAINT provider_requests_input_hash_format CHECK (input_hash ~ '^[0-9a-f]{64}$'),
    CONSTRAINT provider_requests_state CHECK (state IN ('RESERVED', 'SUBMITTED', 'UNKNOWN', 'SETTLED', 'RELEASED')),
    CONSTRAINT provider_requests_submit_mark CHECK (state IN ('RESERVED', 'RELEASED') OR submit_started_at IS NOT NULL),
    CONSTRAINT provider_requests_reserved_unsent CHECK (state <> 'RESERVED' OR submit_started_at IS NULL),
    CONSTRAINT provider_requests_external_id CHECK (external_id IS NULL OR submit_started_at IS NOT NULL),
    CONSTRAINT provider_requests_external_id_format CHECK (external_id ~ '^[!-~]+$'),
    CONSTRAINT provider_requests_closed CHECK (
        (state IN ('SETTLED', 'RELEASED')) = (closed_at IS NOT NULL)
        AND (state IN ('SETTLED', 'RELEASED')) = (actual IS NOT NULL)),
    CONSTRAINT provider_requests_released_unused CHECK (state <> 'RELEASED' OR (actual = 0 AND COALESCE(cash_amount, 0) = 0)),
    CONSTRAINT provider_requests_actual CHECK (actual >= 0 AND actual <> 'NaN'),
    CONSTRAINT provider_requests_cash CHECK (
        (cash_amount IS NULL) = (cash_currency IS NULL) AND (cash_amount IS NULL OR closed_at IS NOT NULL)),
    CONSTRAINT provider_requests_cash_amount CHECK (cash_amount >= 0 AND cash_amount <> 'NaN'),
    CONSTRAINT provider_requests_cash_currency_format CHECK (cash_currency ~ '^[A-Z]{3}$')
);
CREATE INDEX provider_requests_job_idx ON provider_requests (job_id) WHERE job_id IS NOT NULL;
-- 작업 하나에 끝나지 않은 요청은 하나다. 앞 요청을 닫기 전에는 새로 예약하지 못한다
CREATE UNIQUE INDEX provider_requests_open_job_key ON provider_requests (job_id)
    WHERE state IN ('RESERVED', 'SUBMITTED', 'UNKNOWN');
-- 끝나지 않은 요청을 계정별로 보여 주는 조회(#23 의 둘째 PR)
CREATE INDEX provider_requests_open_idx ON provider_requests (account_id, created_at)
    WHERE state IN ('RESERVED', 'SUBMITTED', 'UNKNOWN');
-- 닫힌 요청과, 요청이 무엇을 어느 계정·가격으로 보내는지는 바꾸지 못한다. 제출 표시와 공급사의 참조는 한 번만 적는다
CREATE TRIGGER provider_requests_fixed BEFORE UPDATE ON provider_requests
    FOR EACH ROW WHEN (
        OLD.state IN ('SETTLED', 'RELEASED')
        OR (OLD.submit_started_at IS NOT NULL AND NEW.submit_started_at IS DISTINCT FROM OLD.submit_started_at)
        OR (OLD.external_id IS NOT NULL AND NEW.external_id IS DISTINCT FROM OLD.external_id)
        OR (OLD.id, OLD.request_key, OLD.job_id, OLD.account_id, OLD.price_version_id, OLD.model,
            OLD.capability, OLD.unit, OLD.estimated_max, OLD.input_hash, OLD.created_at)
           IS DISTINCT FROM
           (NEW.id, NEW.request_key, NEW.job_id, NEW.account_id, NEW.price_version_id, NEW.model,
            NEW.capability, NEW.unit, NEW.estimated_max, NEW.input_hash, NEW.created_at))
    EXECUTE FUNCTION reject_row_change();
CREATE TRIGGER provider_requests_no_delete BEFORE DELETE ON provider_requests
    FOR EACH ROW EXECUTE FUNCTION reject_row_change();

-- 요청이 잡은 한도. 계정과 단위는 요청과 pool 모두와, 양은 요청과 같아야 들어간다
CREATE TABLE budget_reservations (
    request_id UUID NOT NULL,
    pool_id UUID NOT NULL,
    account_id UUID NOT NULL,
    unit VARCHAR(20) NOT NULL,
    estimated_max NUMERIC(21, 9) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (request_id, pool_id),
    CONSTRAINT budget_reservations_request_unit_fkey FOREIGN KEY (request_id, account_id, unit, estimated_max)
        REFERENCES provider_requests (id, account_id, unit, estimated_max),
    CONSTRAINT budget_reservations_pool_unit_fkey FOREIGN KEY (pool_id, account_id, unit)
        REFERENCES quota_pools (id, account_id, unit),
    CONSTRAINT budget_reservations_estimated_max CHECK (estimated_max > 0 AND estimated_max <> 'NaN')
);
CREATE INDEX budget_reservations_pool_idx ON budget_reservations (pool_id);
CREATE TRIGGER budget_reservations_append_only BEFORE UPDATE OR DELETE ON budget_reservations
    FOR EACH ROW EXECUTE FUNCTION reject_row_change();
CREATE TRIGGER budget_reservations_no_truncate BEFORE TRUNCATE ON budget_reservations
    FOR EACH STATEMENT EXECUTE FUNCTION reject_row_change();

-- 한도의 예약과 사용을 바꾸는 기록. 추가만 한다
CREATE TABLE budget_ledger (
    id UUID PRIMARY KEY,
    request_id UUID NOT NULL,
    pool_id UUID NOT NULL,
    event_kind VARCHAR(8) NOT NULL,
    -- 예약 하나에 RESERVE 한 번, 닫는 기록(RELEASE 나 SETTLE) 한 번
    event_key VARCHAR(90) NOT NULL,
    delta_reserved NUMERIC(21, 9) NOT NULL,
    delta_settled NUMERIC(21, 9) NOT NULL DEFAULT 0,
    created_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT budget_ledger_event_key UNIQUE (event_key),
    CONSTRAINT budget_ledger_reservation_fkey
        FOREIGN KEY (request_id, pool_id) REFERENCES budget_reservations (request_id, pool_id),
    CONSTRAINT budget_ledger_kind CHECK (event_kind IN ('RESERVE', 'RELEASE', 'SETTLE')),
    CONSTRAINT budget_ledger_event_key_derived CHECK (
        event_key = request_id::text || ':' || pool_id::text || ':'
            || CASE event_kind WHEN 'RESERVE' THEN 'RESERVE' ELSE 'CLOSE' END),
    CONSTRAINT budget_ledger_deltas CHECK (
        'NaN' NOT IN (delta_reserved, delta_settled) AND (
            (event_kind = 'RESERVE' AND delta_reserved > 0 AND delta_settled = 0)
            OR (event_kind = 'RELEASE' AND delta_reserved < 0 AND delta_settled = 0)
            OR (event_kind = 'SETTLE' AND delta_reserved < 0 AND delta_settled >= 0)))
);
CREATE INDEX budget_ledger_pool_idx ON budget_ledger (pool_id, created_at);
CREATE TRIGGER budget_ledger_append_only BEFORE UPDATE OR DELETE ON budget_ledger
    FOR EACH ROW EXECUTE FUNCTION reject_row_change();
CREATE TRIGGER budget_ledger_no_truncate BEFORE TRUNCATE ON budget_ledger
    FOR EACH STATEMENT EXECUTE FUNCTION reject_row_change();
