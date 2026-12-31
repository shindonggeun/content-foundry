-- 읽기의 시각을 적지 않는 이전 앱(#336 앞)도 저장하는 시각을 남기게 한다. 성공한 읽기는 주소를 잠근 뒤에 저장하므로 순서가
-- 맞는다. 전에는 트랜잭션을 시작한 시각이라 겹친 읽기의 순서가 뒤바뀌었다(#48, ADR-079). 있던 행은 바꾸지 않는다.
-- 테이블을 다시 쓰지 않지만 읽기까지 잠깐 막는다. 잠금을 5초 넘게 기다리면 되돌리고 앱이 뜨지 않는다. 다시 기동하면 된다
SET LOCAL lock_timeout = '5s';
ALTER TABLE web_page_reads ALTER COLUMN created_at SET DEFAULT clock_timestamp();
