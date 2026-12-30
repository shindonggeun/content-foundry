-- 기존 검색 이력에 ChatGPT 인용도 저장한다. 원문 테이블은 바꾸지 않는다.
SET LOCAL lock_timeout = '5s';

ALTER TABLE web_searches
    DROP CONSTRAINT web_searches_provider,
    ADD CONSTRAINT web_searches_provider CHECK (provider IN ('FAKE', 'SEARXNG', 'CHATGPT'));
