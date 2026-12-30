-- 기존 대화와 생성 응답은 보관하지 않은 상태로 시작한다. 메시지와 초안 출처의 FK는 그대로 둔다.
SET LOCAL lock_timeout = '5s';
ALTER TABLE conversations ADD COLUMN archived_at TIMESTAMPTZ;
