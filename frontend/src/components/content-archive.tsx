'use client';

import { useQuery, useQueryClient } from '@tanstack/react-query';
import Link from 'next/link';
import { useSearchParams } from 'next/navigation';
import { useState, type ReactNode } from 'react';
import { getContent, type Content } from '@/api/conversations';
import type { Snapshot } from '@/api/jobs';
import { readScript } from '@/api/revisions';
import { useSession } from '@/session/auth-gate';
import { UUID } from './asset-view';
import { ArchiveAction, useChannelArchiveState } from './channel-archive';
import { ErrorNotice } from './error-notice';
import { button } from './styles';

export function useContentArchive(content: Content) {
  const { user } = useSession();
  const client = useQueryClient();
  const channel = useChannelArchiveState(content.channelId);
  // 204에는 새 버전이 없다. 재조회가 끝나기 전에도 복원할 수 있게 마지막 성공만 기억한다.
  const key = ['archive-change', user.userId, content.contentId];
  const [change, setChange] = useState(() => client.getQueryData<{ version: number; archived: boolean }>(key));
  const archived = change?.version === content.version ? change.archived : !!content.archivedAt;
  const readOnly = archived || channel.archived || channel.unknown || channel.loading;

  function changed(next: boolean) {
    const result = { version: content.version, archived: next };
    client.setQueryData(key, result);
    setChange(result);
    for (const key of [
      ['content', user.userId, content.contentId],
      ['contents', user.userId, content.channelId],
      ['content-history', user.userId, content.contentId],
      ['edit-script', user.userId, content.contentId],
    ]) void client.invalidateQueries({ queryKey: key });
  }
  return { channel, archived, readOnly, changed };
}

export function ContentArchive({ content, state, jobs }: {
  content: Content; state: ReturnType<typeof useContentArchive>; jobs?: Snapshot['jobs'];
}) {
  const { channel, archived, changed } = state;
  if (channel.loading) return <p role="status">채널 상태를 확인하고 있습니다.</p>;
  if (channel.unknown) return <p role="alert">채널 상태를 확인할 수 없어 읽기만 가능합니다.</p>;
  if (channel.archived) return <p>보관한 채널입니다. 읽기만 가능합니다. 채널 목록에서 먼저 복원하세요.</p>;
  const active = Object.entries(jobs ?? {}).some(([status, count]) =>
    count > 0 && !['SUCCEEDED', 'CANCELLED', 'FAILED'].includes(status));
  return (
    <section aria-label="콘텐츠 보관 관리">
      {archived && <p role="status">보관한 콘텐츠입니다. 복원하기 전에는 읽기만 가능합니다.</p>}
      {!archived && active && <p role="status">{jobs?.NEEDS_RECONCILIATION
        ? '결과를 대조해야 하는 작업이 있습니다. 작업 내역에서 대조를 마친 뒤 보관하세요.'
        : '진행 중인 작업이 있습니다. 작업 내역에서 완료를 확인하거나 취소한 뒤 보관하세요.'}</p>}
      <ArchiveAction kind="콘텐츠" id={content.contentId} archived={archived} onSuccess={changed} />
    </section>
  );
}

// 목록을 통하지 않고 이전 주소로 들어오는 경우에도 쓰기 화면을 열기 전에 상태를 확인한다.
export function ChannelWriteGuard({ children, param = 'id' }: { children: ReactNode; param?: string }) {
  const params = useSearchParams();
  const id = params?.get(param) ?? '';
  return UUID.test(id) ? <ActiveChannel key={id} id={id}>{children}</ActiveChannel> : children;
}

function ActiveChannel({ id, children }: { id: string; children: ReactNode }) {
  const channel = useChannelArchiveState(id);
  const blocked = channel.loading || channel.archived || channel.unknown;
  // 다른 탭에서 보관해도 작성 중인 대본을 버리지 않고 저장만 막는다.
  const [opened, setOpened] = useState(false);
  if (!blocked && !opened) setOpened(true);
  return <>
    {channel.loading ? <p role="status">채널 상태를 확인하고 있습니다.</p> : blocked && (
      <>
        <p>{channel.archived ? '보관한 채널입니다. 읽기만 가능합니다.' : '채널 상태를 확인할 수 없습니다.'}</p>
        <Link className={button} href={`/channels/contents?id=${id}`}>이 채널의 콘텐츠</Link>
        <Link className={button} href="/channels">채널 목록</Link>
      </>
    )}
    {(opened || channel.unknown) && <fieldset className="contents" disabled={blocked}>{children}</fieldset>}
  </>;
}

export function ContentWriteGuard({ children, edit = false }: { children: ReactNode; edit?: boolean }) {
  const id = useSearchParams()?.get(edit ? 'id' : 'content') ?? '';
  return UUID.test(id) ? <ActiveContent key={id} id={id} edit={edit}>{children}</ActiveContent> : children;
}

function ActiveContent({ id, edit, children }: { id: string; edit: boolean; children: ReactNode }) {
  const { user } = useSession();
  // 편집 화면과 동일한 스냅샷을 공유한다. 입력 중 기준 버전을 교체하지 않는다.
  const script = useQuery({
    queryKey: ['edit-script', user.userId, id],
    queryFn: ({ signal }) => readScript(id, signal),
    enabled: edit, staleTime: Infinity, gcTime: 0,
  });
  const target = useQuery({
    queryKey: ['content', user.userId, id],
    queryFn: ({ signal }) => getContent(id, signal),
    enabled: !edit,
  });
  const content = edit ? script.data?.content : target.data;
  const query = edit ? script : target;
  if (!content) return query.error ? (
    <ErrorNotice error={query.error}>
      <button className={button} onClick={() => void query.refetch()}>다시 시도</button>
    </ErrorNotice>
  ) : <p role="status">콘텐츠를 확인하고 있습니다.</p>;
  if (content.archivedAt) return (
    <>
      <p>보관한 콘텐츠입니다. 읽기만 가능합니다.</p>
      <Link className={button} href={`/contents/view?id=${id}`}>콘텐츠 보기</Link>
    </>
  );
  return edit ? <ActiveChannel id={content.channelId}>{children}</ActiveChannel> : children;
}
