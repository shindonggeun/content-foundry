-- 접수한 삭제와 저장소 정리의 결과를 따로 기록한다. assets 행과 함께 트랜잭션으로 변경한다.
CREATE TABLE asset_deletions (
    asset_id UUID PRIMARY KEY,
    channel_id UUID NOT NULL REFERENCES channels (id),
    object_key VARCHAR(128) NOT NULL UNIQUE,
    deleted_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    purge_after TIMESTAMPTZ NOT NULL,
    purged_at TIMESTAMPTZ,
    CONSTRAINT asset_deletions_key_format CHECK (
        object_key ~ ('^channels/' || channel_id::text || '/assets/' || asset_id::text || '/original[.][a-z0-9]{1,8}$')
    ),
    CONSTRAINT asset_deletions_purge_order CHECK (purge_after >= deleted_at AND purged_at >= deleted_at)
);

CREATE INDEX asset_deletions_unpurged_idx ON asset_deletions (purge_after, asset_id) WHERE purged_at IS NULL;
