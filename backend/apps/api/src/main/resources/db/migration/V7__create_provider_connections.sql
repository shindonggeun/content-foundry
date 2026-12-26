-- 외부 공급사 연결의 상태. 공급사마다 한 행이고, 새로 연결하면 connection_id 가 바뀐다.
-- 토큰은 저장소 밖 파일에만 있다. 토큰, client_id, 계정 정보를 담는 컬럼을 두지 않는다.
CREATE TABLE provider_connections (
    provider VARCHAR(16) PRIMARY KEY,
    connection_id UUID NOT NULL,
    status VARCHAR(16) NOT NULL,
    connected_by UUID NOT NULL REFERENCES users (id),
    connected_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    last_refreshed_at TIMESTAMPTZ,
    -- 예약 작업에 구독을 써도 된다고 동의한 시각. NULL 이면 꺼짐
    scheduled_use_consented_at TIMESTAMPTZ,
    remote_revocation VARCHAR(16),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT provider_connections_connection_id_key UNIQUE (connection_id),
    CONSTRAINT provider_connections_provider CHECK (provider IN ('CHATGPT')),
    CONSTRAINT provider_connections_status CHECK (status IN ('CONNECTED', 'RELOGIN_REQUIRED', 'DISCONNECTED')),
    CONSTRAINT provider_connections_consent CHECK (scheduled_use_consented_at IS NULL OR status = 'CONNECTED'),
    CONSTRAINT provider_connections_remote_revocation CHECK (remote_revocation IN ('CONFIRMED', 'UNCONFIRMED')),
    -- 해제했으면 원격 해지 결과가 반드시 있고, 다시 연결하면 지운다
    CONSTRAINT provider_connections_disconnected CHECK ((status = 'DISCONNECTED') = (remote_revocation IS NOT NULL))
);
