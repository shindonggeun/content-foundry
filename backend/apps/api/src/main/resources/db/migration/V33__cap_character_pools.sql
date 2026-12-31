-- CHARACTERS 한도의 앱 상한을 한 달 500,000 으로 막는다 (#51, ADR-073). 첫 행은 SQL 로 넣으므로 앱 검사만으로는 막지 못한다.
-- 값은 앱의 MAX_CHARACTERS_LIMIT 와 같다. 다음 기간 행은 app_limit 을 그대로 이어받아 함께 지켜진다.
-- 하루 단위 한도는 날마다 새로 차서 한 달 상한이 되지 못하므로 받지 않는다.
SET LOCAL lock_timeout = '5s';

-- 검사한 뒤 제약을 걸기 전에 한도가 바뀌지 않게 한다
LOCK TABLE quota_pools IN ACCESS EXCLUSIVE MODE;

-- 이미 정한 한도를 말없이 낮추지 않는다. 지난 기간의 행도 센다
DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM quota_pools WHERE unit = 'CHARACTERS' AND (app_limit > 500000 OR period_unit = 'DAY')) THEN
        RAISE EXCEPTION 'V33: 500000 을 넘거나 하루 단위인 CHARACTERS 한도를 정리한 뒤 다시 실행한다'
            USING ERRCODE = 'object_not_in_prerequisite_state';
    END IF;
END;
$$;

ALTER TABLE quota_pools
    ADD CONSTRAINT quota_pools_characters_cap
        CHECK (unit <> 'CHARACTERS' OR (app_limit <= 500000 AND period_unit <> 'DAY'));
