-- 사람이 다른 서비스에서 받아 붙여 넣은 답변(ADR-054). imported_from 이 있으면 수동 입력이고 값은 사용자가 고른 서비스다.
-- 그런 답변의 공급사, 모델, 보내지 않은 메시지 수는 모르는 값이라 NULL 로 둔다. 값의 목록은 openapi 가 정본이다.
-- conversation_messages 를 잠근다. 긴 트랜잭션을 기다리는 동안 이전 앱의 답변 저장이 줄을 서지 않게,
-- 5초 안에 잠그지 못하면 실패한다. 다시 기동하면 된다
SET LOCAL lock_timeout = '5s';

ALTER TABLE conversation_messages ADD COLUMN imported_from VARCHAR(32);

-- V12 의 조건에서 "공급사, 모델, 보내지 않은 메시지 수가 반드시 있다" 만 가져온 답변에 한해 푼다. 나머지 줄은 V12 와 같다.
-- conversation_messages_fixed 는 그대로다. 가져온 답변은 끝난 상태로 들어오므로 모든 UPDATE 가 거절된다
ALTER TABLE conversation_messages
    DROP CONSTRAINT conversation_messages_answer,
    ADD CONSTRAINT conversation_messages_answer CHECK (role <> 'ASSISTANT' OR (
        state IS NOT NULL
        AND (imported_from IS NOT NULL OR num_nulls(provider, model, omitted_messages) = 0)
        AND state IN ('STREAMING', 'COMPLETED', 'STOPPED', 'INTERRUPTED', 'FAILED')
        AND provider IN ('FAKE', 'CHATGPT')
        AND model ~ '^[A-Za-z0-9][A-Za-z0-9._:-]{0,63}$'
        AND omitted_messages >= 0
        AND char_length(body) <= 100000
        AND (state = 'STREAMING') = (alive_until IS NOT NULL)
        AND (state = 'STREAMING') = (finished_at IS NULL)
        AND (state IN ('INTERRUPTED', 'FAILED')) = (reason IS NOT NULL)
        AND (reason IS NULL OR reason ~ '^[A-Z][A-Z0-9_]+$')
        -- 중지를 요청해도 완료가 먼저 처리될 수 있어 반대 방향은 두지 않는다
        AND (state <> 'STOPPED' OR stop_requested_at IS NOT NULL)
        AND (state <> 'COMPLETED' OR body ~ '\S')
        AND (state <> 'FAILED' OR body = ''))),
    ADD CONSTRAINT conversation_messages_import CHECK (imported_from IS NULL OR (
        role = 'ASSISTANT'
        AND state = 'COMPLETED'
        AND num_nonnulls(provider, model, omitted_messages) = 0
        AND stop_requested_at IS NULL
        AND imported_from ~ '^[A-Z][A-Z0-9_]+$'));
