'use client';

import { useInfiniteQuery } from '@tanstack/react-query';
import Link from 'next/link';
import { listChannels, type Channel } from '@/api/client';
import { useSession } from '@/session/auth-gate';
import { ErrorNotice } from './error-notice';
import { button, heading, primaryButton } from './styles';

function localTime(instant: string): string {
  const date = new Date(instant);
  return Number.isNaN(date.getTime())
    ? instant
    : date.toLocaleString('ko-KR', { dateStyle: 'medium', timeStyle: 'short' });
}

export function ChannelList() {
  const { user } = useSession();
  const channels = useInfiniteQuery({
    queryKey: ['channels', user.userId],
    queryFn: ({ pageParam, signal }) => listChannels(pageParam, signal),
    initialPageParam: null as string | null,
    getNextPageParam: (last) => last.nextCursor,
  });
  const items = channels.data?.pages.flatMap((loaded) => loaded.items);

  return (
    <>
      <div className="flex flex-wrap items-center justify-between gap-2">
        <h1 className={heading}>채널</h1>
        {user.admin && (
          <Link href="/channels/new" className={primaryButton}>
            채널 등록
          </Link>
        )}
      </div>
      {channels.isPending && <p role="status">채널을 불러오는 중입니다</p>}
      {items?.length === 0 && <p>볼 수 있는 채널이 없습니다</p>}
      {items && items.length > 0 && (
        <ul className="flex flex-col gap-3">
          {items.map((channel) => (
            <ChannelItem key={channel.channelId} channel={channel} />
          ))}
        </ul>
      )}
      {channels.error && (
        <ErrorNotice error={channels.error}>
          {!channels.isFetchNextPageError && (
            <button type="button" className={button} onClick={() => void channels.refetch()}>
              다시 시도
            </button>
          )}
        </ErrorNotice>
      )}
      {channels.hasNextPage && (
        <button
          type="button"
          className={button}
          disabled={channels.isFetchingNextPage}
          onClick={() => void channels.fetchNextPage()}
        >
          {channels.isFetchingNextPage ? '불러오는 중' : '더 보기'}
        </button>
      )}
    </>
  );
}

function ChannelItem({ channel }: { channel: Channel }) {
  return (
    <li className="rounded-lg border border-line bg-panel p-4">
      <p className="font-semibold break-all">{channel.slug}</p>
      <p className="text-sm break-words text-muted">
        {channel.locale} · {channel.zoneId}
      </p>
      <p className="text-sm text-muted">
        등록 <time dateTime={channel.createdAt}>{localTime(channel.createdAt)}</time>
      </p>
    </li>
  );
}
