import { useInfiniteQuery, useQuery } from '@tanstack/react-query';
import { useEffect, useState } from 'react';
import { getRevision, type Revision } from '@/api/contents';
import { listHistory, type Edit } from '@/api/revisions';
import { denied } from '@/api/jobs';
import { ErrorNotice } from '@/components/error-notice';
import { localTime } from '@/components/file-parts';
import { button, sectionHeading } from '@/components/styles';
import { useSession } from '@/session/auth-gate';
import { fields, scriptOf } from './revisions';

// 저장 전 입력은 서버 diff에 보낼 수 없다. 저장된 버전도 같은 자리 기준으로 비교한다.
export function Changes({ before, after, left, right }: { before: Edit; after: Edit; left: string; right: string }) {
  const changes: [string, string | number, string | number][] = [];
  if (before.title !== after.title) changes.push(['대본 제목', before.title, after.title]);
  for (let i = 0; i < Math.max(before.scenes.length, after.scenes.length); i++) {
    const a = before.scenes[i];
    const b = after.scenes[i];
    const name = `장면 ${i + 1}${!a ? ' 추가' : !b ? ' 삭제' : ''}`;
    for (const [key, label] of [['durationMs', '길이(ms)'], ...fields] as const) {
      if ((a?.[key] ?? null) !== (b?.[key] ?? null)) changes.push([`${name} · ${label}`, a?.[key] ?? '없음', b?.[key] ?? '없음']);
    }
  }
  return changes.length === 0 ? <p>제목과 장면이 같습니다.</p> : (
    <ul className="flex flex-col gap-3">
      {changes.map(([name, a, b]) => (
        <li key={name} className="grid min-w-0 gap-2 rounded-lg bg-surface p-3 sm:grid-cols-2">
          <strong className="sm:col-span-2">{name}</strong>
          {[[left, a], [right, b]].map(([label, value]) => (
            <div key={label} className="min-w-0">
              <p className="text-sm text-muted">{label}</p>
              <p className="wrap-anywhere whitespace-pre-wrap">{value || '비어 있음'}</p>
            </div>
          ))}
        </li>
      ))}
    </ul>
  );
}

const events: Record<string, string> = {
  CONTENT_CREATED: '콘텐츠 생성', CONTENT_REVISION_CREATED: '대본 저장',
  REVISION_CLAIMS_SAVED: '주장 연결 저장', SCRIPT_REVIEW_REQUESTED: '대본 검수 요청',
  SCRIPT_APPROVED: '대본 승인', SCRIPT_REAPPROVED: '대본 재승인', SCRIPT_REJECTED: '대본 반려',
  FINAL_VIDEO_APPROVED: '완성본 승인', FINAL_VIDEO_REJECTED: '완성본 반려',
};

export function History({ current, onCopy, onDenied }: { current: Revision; onDenied: () => void; onCopy?: (revision: Revision) => void }) {
  const { user } = useSession();
  const { contentId, revisionNo } = current;
  const [selected, select] = useState<number>();
  const history = useInfiniteQuery({
    queryKey: ['content-history', user.userId, contentId, revisionNo],
    initialPageParam: null as string | null,
    queryFn: ({ pageParam, signal }) => listHistory(contentId, pageParam, signal),
    getNextPageParam: page => page.nextCursor,
    gcTime: 0,
  });
  const old = useQuery({
    queryKey: ['content-revision', user.userId, contentId, selected],
    queryFn: ({ signal }) => getRevision(contentId, selected!, signal),
    enabled: !!selected,
    staleTime: Infinity,
  });
  const blocked = denied(history.error) || denied(old.error);
  useEffect(() => {
    if (blocked) onDenied();
  }, [blocked, onDenied]);
  if (blocked) return null;
  return (
    <div className="flex min-w-0 flex-col gap-3">
      {history.isPending && <p role="status">이력을 불러오는 중입니다.</p>}
      {history.error && <ErrorNotice error={history.error}><button className={button} onClick={() => void history.refetch()}>이력 다시 읽기</button></ErrorNotice>}
      <ol className="max-h-64 divide-y divide-line overflow-y-auto">
        {history.data?.pages.flatMap(page => page.items).map(event => (
          <li key={event.eventId} className="flex flex-wrap items-center justify-between gap-2 py-2">
            <div>
              <p>{event.revisionNo && `버전 ${event.revisionNo} · `}{events[event.type] ?? event.type}</p>
              <time className="text-sm text-muted">{localTime(event.occurredAt)}</time>
            </div>
            {event.type === 'CONTENT_REVISION_CREATED' && event.revisionNo && event.revisionNo < revisionNo && (
              <button className={button} aria-pressed={selected === event.revisionNo} onClick={() => select(event.revisionNo!)}>
                버전 {event.revisionNo} 비교
              </button>
            )}
          </li>
        ))}
      </ol>
      {history.hasNextPage && <button disabled={history.isFetchingNextPage} className={button} onClick={() => void history.fetchNextPage()}>이력 더 보기</button>}
      {selected && old.isPending && <p role="status">버전을 비교하는 중입니다.</p>}
      {old.error && <ErrorNotice error={old.error}><button className={button} onClick={() => void old.refetch()}>다시 비교</button></ErrorNotice>}
      {old.data && <>
        <h3 className={sectionHeading}>버전 {selected}과 버전 {revisionNo} 비교</h3>
        <p className="text-sm text-muted">장면 순서대로 비교합니다. 순서를 바꾸면 각 자리의 내용이 달라집니다.</p>
        <Changes before={scriptOf(old.data)} after={scriptOf(current)} left={`버전 ${selected}`} right={`버전 ${revisionNo}`} />
        {onCopy && <button className={button} onClick={() => onCopy(old.data)}>버전 {selected}에서 새 버전 만들기</button>}
      </>}
    </div>
  );
}
