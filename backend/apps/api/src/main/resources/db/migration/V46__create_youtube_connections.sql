-- 콘텐츠 채널의 YouTube 연결과 OAuth 시도 (#54, ADR-102). 새 테이블만 더한다.
-- FK 가 가리키는 channels 와 users 의 쓰기를 커밋까지 막는다. 잠금을 5초 넘게 기다리면 되돌리고 앱이 뜨지 않는다. 다시 기동하면 된다
SET LOCAL lock_timeout = '5s';

CREATE TABLE channel_connections (
    channel_id UUID NOT NULL REFERENCES channels (id),
    provider VARCHAR(16) NOT NULL,
    -- 승인을 새로 받을 때마다 바뀐다. 상태를 바꾸는 문장은 이 값이 그대로일 때만 적용한다
    connection_id UUID NOT NULL,
    status VARCHAR(24) NOT NULL,
    external_channel_id VARCHAR(24) NOT NULL,
    external_channel_title VARCHAR(200) NOT NULL,
    -- 운영자가 마지막으로 맞다고 한 채널. 해제하고 다시 연결해도 남아, 다른 채널이면 알린다
    last_confirmed_channel_id VARCHAR(24),
    scopes TEXT NOT NULL,
    -- nonce(12), 암호문, tag(16). 키는 설정에만 있고 여기에는 키의 지문을 둔다
    refresh_token_ciphertext BYTEA,
    key_id VARCHAR(16),
    remote_revocation VARCHAR(16),
    authorized_by UUID NOT NULL REFERENCES users (id),
    authorized_at TIMESTAMPTZ NOT NULL,
    confirmed_by UUID REFERENCES users (id),
    confirmed_at TIMESTAMPTZ,
    updated_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (channel_id, provider),
    CONSTRAINT channel_connections_connection_id_key UNIQUE (connection_id),
    CONSTRAINT channel_connections_provider CHECK (provider IN ('YOUTUBE')),
    CONSTRAINT channel_connections_status CHECK (status IN ('PENDING', 'CONNECTED', 'RECONNECT_REQUIRED', 'DISCONNECTED')),
    CONSTRAINT channel_connections_external_id CHECK (
        external_channel_id ~ '^UC[0-9A-Za-z_-]{22}$' AND last_confirmed_channel_id ~ '^UC[0-9A-Za-z_-]{22}$'),
    CONSTRAINT channel_connections_title CHECK (external_channel_title ~ '\S'),
    CONSTRAINT channel_connections_scopes CHECK (scopes ~ '\S'),
    -- 해제했거나 다시 연결해야 하면 토큰이 남지 않는다
    CONSTRAINT channel_connections_token CHECK (
        (status IN ('PENDING', 'CONNECTED')) = (refresh_token_ciphertext IS NOT NULL)
        AND num_nonnulls(refresh_token_ciphertext, key_id) IN (0, 2)),
    CONSTRAINT channel_connections_token_length CHECK (octet_length(refresh_token_ciphertext) BETWEEN 29 AND 4124),
    CONSTRAINT channel_connections_key_id CHECK (key_id ~ '^[0-9a-f]{16}$'),
    CONSTRAINT channel_connections_remote_revocation CHECK (remote_revocation IN ('CONFIRMED', 'UNCONFIRMED')),
    CONSTRAINT channel_connections_disconnected CHECK ((status = 'DISCONNECTED') = (remote_revocation IS NOT NULL)),
    -- 확인하지 않고 해제할 수 있어 DISCONNECTED 는 어느 쪽도 된다
    CONSTRAINT channel_connections_confirmed CHECK (
        num_nonnulls(confirmed_at, confirmed_by) IN (0, 2)
        AND (status <> 'PENDING' OR confirmed_at IS NULL)
        AND (status NOT IN ('CONNECTED', 'RECONNECT_REQUIRED')
            OR (confirmed_at IS NOT NULL AND last_confirmed_channel_id IS NOT DISTINCT FROM external_channel_id)))
);

-- 토큰이 있는 연결끼리는 같은 YouTube 채널을 나눠 갖지 못한다. 한쪽을 해제하면 Google 이 다른 쪽의 승인까지 지울 수 있다
CREATE UNIQUE INDEX channel_connections_live_external_key
    ON channel_connections (provider, external_channel_id) WHERE status IN ('PENDING', 'CONNECTED');

CREATE TABLE youtube_oauth_attempts (
    id UUID PRIMARY KEY,
    state_hash VARCHAR(64) NOT NULL,
    channel_id UUID NOT NULL REFERENCES channels (id),
    user_id UUID NOT NULL REFERENCES users (id),
    -- user_sessions.id 는 비밀번호를 바꿀 때 바뀐다. FK 를 걸면 그 UPDATE 가 막혀 값만 둔다
    session_id UUID NOT NULL,
    verifier_ciphertext BYTEA NOT NULL,
    key_id VARCHAR(16) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    expires_at TIMESTAMPTZ NOT NULL,
    consumed_at TIMESTAMPTZ,
    CONSTRAINT youtube_oauth_attempts_state_hash_key UNIQUE (state_hash),
    CONSTRAINT youtube_oauth_attempts_state_hash CHECK (state_hash ~ '^[0-9a-f]{64}$'),
    CONSTRAINT youtube_oauth_attempts_verifier_length CHECK (octet_length(verifier_ciphertext) BETWEEN 29 AND 256),
    CONSTRAINT youtube_oauth_attempts_key_id CHECK (key_id ~ '^[0-9a-f]{16}$'),
    CONSTRAINT youtube_oauth_attempts_expiry CHECK (expires_at > created_at)
);
CREATE INDEX youtube_oauth_attempts_owner_idx ON youtube_oauth_attempts (channel_id, user_id);
