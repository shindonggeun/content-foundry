-- 채널 파일 목록(최근에 확정한 것부터)과 종류별 용량 합계.
-- kind 와 rights_status 는 거르기를, size_bytes 는 합계를 테이블을 읽지 않고 인덱스 안에서 하려고 넣는다.
CREATE INDEX assets_channel_ready_idx ON assets (channel_id, ready_at DESC, id DESC, kind, rights_status)
    INCLUDE (size_bytes) WHERE status = 'READY';
