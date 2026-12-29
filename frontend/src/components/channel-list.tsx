'use client';

import Link from 'next/link';
import type { Channel } from '@/api/client';
import { useSession } from '@/session/auth-gate';
import { ErrorNotice } from './error-notice';
import { localTime } from './file-parts';
import { button, heading, primaryButton } from './styles';
import { useChannels } from './use-channels';

export function ChannelList() {
  const { user } = useSession();
  const channels = useChannels();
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
      <div className="mt-2 flex flex-wrap gap-2">
        <Link href={`/channels/contents?id=${channel.channelId}`} aria-label={`${channel.slug} 콘텐츠`} className={button}>
          콘텐츠
        </Link>
        <Link href={`/channels/settings?id=${channel.channelId}`} aria-label={`${channel.slug} 제작 설정`} className={button}>
          제작 설정
        </Link>
        <Link href={`/channels/files?id=${channel.channelId}`} aria-label={`${channel.slug} 파일 보관함`} className={button}>
          파일 보관함
        </Link>
        <Link href={`/channels/sounds?id=${channel.channelId}`} aria-label={`${channel.slug} 음악과 효과음`} className={button}>
          음악과 효과음
        </Link>
        <Link href={`/channels/conversations?id=${channel.channelId}`} aria-label={`${channel.slug} GPT 작업실`} className={button}>
          GPT 작업실
        </Link>
      </div>
    </li>
  );
}
