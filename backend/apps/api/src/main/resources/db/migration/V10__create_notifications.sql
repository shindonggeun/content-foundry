-- 알림함, 웹 푸시 구독과 전송, 사용자별 알림 설정 (ADR-043).
-- V1, V2 의 테이블만 가리킨다. subject_id 가 가리키는 콘텐츠·작업에는 FK 를 걸지 않는다.
-- FK 를 만들 때 users 와 channels 를 잠근다. 긴 트랜잭션을 기다리는 동안 뒤의 사용자·채널 변경이 줄을 서지 않게,
-- 5초 안에 잠그지 못하면 실패한다. 다시 기동하면 된다
SET LOCAL lock_timeout = '5s';

CREATE TABLE notifications (
    id UUID PRIMARY KEY,
    -- 알림을 만든 요청. Kafka 로 온 알림은 봉투의 eventId 다. 같은 요청이 다시 와도 행은 하나다
    event_id UUID NOT NULL,
    -- NULL 이면 계정 단위 알림이고 관리자만 받고 본다
    channel_id UUID REFERENCES channels (id),
    kind VARCHAR(32) NOT NULL,
    -- 눌렀을 때 열 대상. 화면 경로는 화면이 정한다
    subject_type VARCHAR(16) NOT NULL,
    subject_id UUID,
    occurred_at TIMESTAMPTZ NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT notifications_event_id_key UNIQUE (event_id),
    -- NotificationKind 와 같다. 종류를 더하면 notification_mutes_kind 도 함께 넓힌다
    CONSTRAINT notifications_kind CHECK (kind IN (
        'FIRST_REVIEW_READY', 'SECOND_REVIEW_READY', 'PRODUCTION_STOPPED',
        'RELOGIN_REQUIRED', 'QUOTA_OR_CREDIT', 'PUBLISHED')),
    -- 채널 없이 보낼 수 있는 종류는 둘뿐이다
    CONSTRAINT notifications_scope CHECK (channel_id IS NOT NULL OR kind IN ('RELOGIN_REQUIRED', 'QUOTA_OR_CREDIT')),
    -- 계정 단위 알림은 채널의 자원을 가리키지 않는다. 종류마다 쓸 수 있는 대상은 코드가 검사한다(NotificationKind.subjects)
    CONSTRAINT notifications_subject CHECK (
        subject_type IN ('NONE', 'CONTENT', 'JOB')
        AND (subject_type = 'NONE') = (subject_id IS NULL)
        AND (channel_id IS NOT NULL OR subject_type = 'NONE'))
);
-- 알림함 목록: 최근 것부터, 같은 시각은 id 로 가른다
CREATE INDEX notifications_created_idx ON notifications (created_at DESC, id DESC);

-- 읽음은 사용자마다 따로다. 행이 없으면 읽지 않은 것이다
CREATE TABLE notification_reads (
    notification_id UUID NOT NULL REFERENCES notifications (id) ON DELETE CASCADE,
    user_id UUID NOT NULL REFERENCES users (id),
    read_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (notification_id, user_id)
);

-- 푸시를 끈 종류. 알림함에는 그대로 남는다
CREATE TABLE notification_mutes (
    user_id UUID NOT NULL REFERENCES users (id),
    kind VARCHAR(32) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (user_id, kind),
    CONSTRAINT notification_mutes_kind CHECK (kind IN (
        'FIRST_REVIEW_READY', 'SECOND_REVIEW_READY', 'PRODUCTION_STOPPED',
        'RELOGIN_REQUIRED', 'QUOTA_OR_CREDIT', 'PUBLISHED'))
);

-- 조용한 시간. zone_id 의 벽시계로 start_minute 부터 end_minute 전까지 푸시를 미룬다. 값은 자정부터 센 분이고,
-- start_minute 가 더 크면 자정을 넘는다
CREATE TABLE notification_quiet_hours (
    user_id UUID PRIMARY KEY REFERENCES users (id),
    start_minute SMALLINT NOT NULL,
    end_minute SMALLINT NOT NULL,
    zone_id VARCHAR(80) NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT notification_quiet_hours_minutes CHECK (
        start_minute BETWEEN 0 AND 1439 AND end_minute BETWEEN 0 AND 1439),
    -- 같으면 종일인지 꺼짐인지 알 수 없다
    CONSTRAINT notification_quiet_hours_range CHECK (start_minute <> end_minute)
);

-- 기기(브라우저)마다 한 행. endpoint 는 그 자체가 보낼 권한이라 응답과 로그에 내보내지 않는다
CREATE TABLE push_subscriptions (
    id UUID PRIMARY KEY,
    user_id UUID NOT NULL REFERENCES users (id),
    endpoint VARCHAR(2048) NOT NULL,
    -- endpoint 의 SHA-256. 긴 주소 대신 유일 키로 쓴다
    endpoint_hash VARCHAR(64) NOT NULL,
    -- 브라우저의 P-256 공개 키(65바이트)와 인증 비밀값(16바이트)의 base64url
    p256dh VARCHAR(87) NOT NULL,
    auth VARCHAR(22) NOT NULL,
    -- 구독할 때 쓴 VAPID 공개 키의 지문. 지금 키와 다르면 보내지 않는다
    vapid_key_id VARCHAR(16) NOT NULL,
    -- 등록한 요청의 User-Agent. 기기 목록에서 구분하는 데만 쓴다(user_sessions.user_agent 와 같은 규칙)
    user_agent VARCHAR(200),
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT push_subscriptions_endpoint_hash_key UNIQUE (endpoint_hash),
    -- 허용하는 host 는 코드가 등록과 전송 때 검사한다(PushEndpoints)
    CONSTRAINT push_subscriptions_endpoint_format CHECK (endpoint ~ '^https://[!-~]+$'),
    CONSTRAINT push_subscriptions_endpoint_hash_format CHECK (endpoint_hash ~ '^[0-9a-f]{64}$'),
    CONSTRAINT push_subscriptions_p256dh_format CHECK (p256dh ~ '^[A-Za-z0-9_-]{87}$'),
    CONSTRAINT push_subscriptions_auth_format CHECK (auth ~ '^[A-Za-z0-9_-]{22}$'),
    CONSTRAINT push_subscriptions_vapid_key_id_format CHECK (vapid_key_id ~ '^[0-9a-f]{16}$')
);
CREATE INDEX push_subscriptions_user_idx ON push_subscriptions (user_id);

-- 알림 하나를 구독 하나로 보내는 일. 푸시 서비스로 나가는 outbox 다.
-- 구독이나 알림을 지우면 함께 지워진다.
CREATE TABLE push_deliveries (
    notification_id UUID NOT NULL REFERENCES notifications (id) ON DELETE CASCADE,
    subscription_id UUID NOT NULL REFERENCES push_subscriptions (id) ON DELETE CASCADE,
    status VARCHAR(16) NOT NULL DEFAULT 'PENDING',
    -- 전송을 잡을 때마다 1 씩 오른다. 조용한 시간으로 미루면 되돌린다
    attempt INTEGER NOT NULL DEFAULT 0,
    available_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    -- 이 시각이 지나면 보내지 않는다
    expires_at TIMESTAMPTZ NOT NULL,
    claim_token UUID,
    claim_until TIMESTAMPTZ,
    last_error VARCHAR(64),
    finished_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (notification_id, subscription_id),
    CONSTRAINT push_deliveries_status CHECK (status IN ('PENDING', 'SENT', 'FAILED', 'SKIPPED', 'EXPIRED')),
    CONSTRAINT push_deliveries_attempt CHECK (attempt >= 0),
    CONSTRAINT push_deliveries_finished CHECK ((status = 'PENDING') = (finished_at IS NULL)),
    CONSTRAINT push_deliveries_claim CHECK (
        (claim_token IS NULL) = (claim_until IS NULL) AND (status = 'PENDING' OR claim_token IS NULL)),
    CONSTRAINT push_deliveries_error_format CHECK (last_error ~ '^[A-Z][A-Za-z0-9_]*$')
);
CREATE INDEX push_deliveries_due_idx ON push_deliveries (available_at, created_at) WHERE status = 'PENDING';
-- 구독을 지울 때 그 구독의 전송 행을 찾는다
CREATE INDEX push_deliveries_subscription_idx ON push_deliveries (subscription_id);
