-- 2단계 인증(TOTP, 복구 코드), 로그인 시도 제한, 기기 목록 (ADR-037).
-- 이미 있는 세션은 mfa_verified_at 이 NULL 이다. 필수 설정이거나 TOTP 를 켠 사용자의 세션은 확인 전까지 대기다.
-- 긴 조회를 기다리는 동안 뒤의 세션 조회가 모두 줄을 서지 않게, 5초 안에 잠그지 못하면 실패한다. 다시 기동하면 된다
SET LOCAL lock_timeout = '5s';
ALTER TABLE user_sessions
    ADD COLUMN mfa_verified_at TIMESTAMPTZ,
    ADD COLUMN user_agent VARCHAR(200),
    ADD COLUMN client_address VARCHAR(45);

-- 사용자당 한 행. enabled_at 이 NULL 이면 등록 대기이고 updated_at 부터 10분 안에 확인해야 한다.
-- secret_ciphertext 는 nonce 12 + 비밀값 20 + tag 16 바이트(AES-256-GCM), key_id 는 암호화한 키의 지문이다.
CREATE TABLE user_mfa (
    user_id UUID PRIMARY KEY REFERENCES users (id),
    key_id VARCHAR(16) NOT NULL,
    secret_ciphertext BYTEA NOT NULL,
    -- 마지막으로 받은 30초 단계. 이 값 이하의 코드는 다시 받지 않는다
    last_used_step BIGINT NOT NULL DEFAULT 0,
    enabled_at TIMESTAMPTZ,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT user_mfa_key_id_format CHECK (key_id ~ '^[0-9a-f]{16}$'),
    CONSTRAINT user_mfa_secret_length CHECK (octet_length(secret_ciphertext) = 48),
    CONSTRAINT user_mfa_step CHECK (last_used_step >= 0)
);

-- 코드 원문은 저장하지 않는다. TOTP 를 해제하면 함께 지워진다.
CREATE TABLE mfa_recovery_codes (
    user_id UUID NOT NULL REFERENCES user_mfa (user_id) ON DELETE CASCADE,
    code_hash VARCHAR(64) NOT NULL,
    used_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (user_id, code_hash),
    CONSTRAINT mfa_recovery_codes_hash_format CHECK (code_hash ~ '^[0-9a-f]{64}$')
);

-- 시도를 먼저 세고 성공하면 되돌린다. key_hash 는 로그인 ID, 접속 주소(IPv6 는 /64), 사용자 ID 의 해시다.
-- window_started_at 에서 24시간이 지난 행은 다음 시도에서 1부터 다시 세므로 정리로 지워도 결과가 같다.
CREATE TABLE auth_throttles (
    scope VARCHAR(8) NOT NULL,
    key_hash VARCHAR(64) NOT NULL,
    failures INTEGER NOT NULL,
    blocked_until TIMESTAMPTZ NOT NULL,
    window_started_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (scope, key_hash),
    CONSTRAINT auth_throttles_scope CHECK (scope IN ('ACCOUNT', 'ADDRESS', 'MFA')),
    CONSTRAINT auth_throttles_key_format CHECK (key_hash ~ '^[0-9a-f]{64}$'),
    CONSTRAINT auth_throttles_failures CHECK (failures >= 0)
);
CREATE INDEX auth_throttles_window_idx ON auth_throttles (window_started_at);
