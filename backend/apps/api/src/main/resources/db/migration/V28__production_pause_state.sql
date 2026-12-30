-- 재개 후에도 같은 범위와 감사 대상 ID를 유지한다. 최초 상태는 재개(0)다.
CREATE TABLE production_pause_state (
    id UUID PRIMARY KEY,
    scope VARCHAR(16) NOT NULL,
    channel_id UUID REFERENCES channels (id),
    provider VARCHAR(40),
    paused BOOLEAN NOT NULL,
    revision BIGINT NOT NULL,
    UNIQUE NULLS NOT DISTINCT (scope, channel_id, provider),
    CHECK (revision >= 0 AND paused = (revision % 2 = 1)),
    CHECK (
        (scope IN ('GLOBAL', 'PUBLICATION') AND channel_id IS NULL AND provider IS NULL)
        OR (scope = 'CHANNEL' AND channel_id IS NOT NULL AND provider IS NULL)
        OR (scope = 'PROVIDER' AND channel_id IS NULL AND provider IS NOT NULL AND provider ~ '^[A-Z][A-Z0-9_]{0,39}$')
    )
);
