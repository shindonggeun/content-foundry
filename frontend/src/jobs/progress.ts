import { useEffect, useState } from 'react';
import type { Job, Snapshot } from '@/api/jobs';

export const statuses: Record<Job['status'], string> = {
  READY: '실행 대기', RUNNING: '실행 중', FAILED: '실패', SUCCEEDED: '완료',
  CANCELLED: '취소됨', BLOCKED: '차단됨', NEEDS_RECONCILIATION: '결과 대조 필요',
  RETRY_WAIT: '자동 재시도 대기', AWAITING_INPUT: '입력 대기', WAITING_DEPENDENCY: '선행 작업 대기',
};

const names: Record<string, string> = { DISCOVERY_RUN: '소재 발굴', RENDER_FINAL: '완성본 합성', SCENE_ASSET: '장면 만들기' };
export const jobName = ({ type }: Job) => names[type] ?? type;

// EventSource 가 retry 와 Last-Event-ID 를 관리한다. id 는 버전이 아니며 같은 버전에서도 작업 수는 바뀐다.
export function useProgress(contentId: string | null, refresh: () => unknown, block: (blocked: true) => void) {
  const [snapshot, setSnapshot] = useState<Snapshot>();
  useEffect(() => {
    if (!contentId || typeof EventSource === 'undefined') return;
    const path = `/api/v1/contents/${contentId}/events`;
    let source: EventSource;
    let timer: ReturnType<typeof setTimeout>;
    const controller = new AbortController();

    function connect() {
      const current = new EventSource(path);
      source = current;
      source.addEventListener('snapshot', (event) => {
        let next: Snapshot;
        try {
          next = JSON.parse(event.data);
        } catch {
          void refresh();
          return;
        }
        if (next?.contentId !== contentId || !Number.isInteger(next.version)) return;
        setSnapshot((last) => last && last.version > next.version ? last : next);
        void refresh();
      });
      source.onerror = async () => {
        // HTTP 오류는 자동 재접속이 끝난다. 같은 경로의 HEAD 로 권한 상실과 일시 장애를 구분한다.
        if (source.readyState !== EventSource.CLOSED) {
          void refresh();
          return;
        }
        const response = await fetch(path, { method: 'HEAD', signal: controller.signal }).catch(() => null);
        if (controller.signal.aborted || source !== current) return;
        if (response && [401, 403, 404].includes(response.status)) {
          block(true);
          return;
        }
        void refresh();
        timer = setTimeout(connect, 3000);
      };
    }

    function resume() {
      if (document.visibilityState !== 'visible') return;
      // 잠든 동안 같은 버전의 작업 수만 달라졌을 수 있다. 새 연결로 전체 상태를 받는다.
      source.close();
      clearTimeout(timer);
      connect();
      void refresh();
    }
    connect();
    document.addEventListener('visibilitychange', resume);
    window.addEventListener('pageshow', resume);
    return () => {
      controller.abort();
      source.close();
      clearTimeout(timer);
      document.removeEventListener('visibilitychange', resume);
      window.removeEventListener('pageshow', resume);
    };
  }, [contentId, block, refresh]);
  return snapshot;
}
