-- 시도가 실패한 이유와 고칠 장면 (#53, #320, ADR-099). NULL 은 적은 이유가 없다는 뜻이고 있던 행은 채우지 않는다.
-- 이전 앱은 이 컬럼을 적지 않는다. 그 앱의 INSERT 와 UPDATE 는 그대로 통과한다.
-- 테이블을 다시 쓰지 않지만, 있던 행을 한 번 훑는 동안 읽기까지 막는다. 잠금을 5초 넘게 기다리면 되돌리고 앱이 뜨지 않는다.
-- 다시 기동하면 된다
SET LOCAL lock_timeout = '5s';

ALTER TABLE job_attempts
    ADD COLUMN problems JSONB,
    -- 끝난 실패에만 있다. = 나 IN 만 쓰면 실행 중이라 outcome 이 NULL 일 때 CHECK 가 통과한다
    ADD CONSTRAINT job_attempts_problems_failed CHECK (
        problems IS NULL OR (outcome IS NOT NULL AND outcome IN ('RETRYABLE_ERROR', 'PERMANENT_ERROR'))),
    -- 앱의 한도(MAX_JOB_PROBLEMS)와 같다. 읽지 못하는 항목이 하나라도 들어가면 그 채널의 작업 목록이 계속 실패한다
    ADD CONSTRAINT job_attempts_problems_shape CHECK (
        CASE WHEN jsonb_typeof(problems) = 'array' THEN jsonb_array_length(problems) BETWEEN 1 AND 200
            AND jsonb_array_length(jsonb_path_query_array(problems, 'strict $[*] ? (
                @.code.type() == "string" && @.code like_regex "^[A-Z][A-Z0-9_]{1,63}$"
                && (@.sceneNo == null
                    || @.sceneNo.type() == "number" && @.sceneNo >= 1 && @.sceneNo <= 2147483647 && @.sceneNo % 1 == 0))',
                '{}', true)) = jsonb_array_length(problems)
            ELSE problems IS NULL END);
