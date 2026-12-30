'use client';

import { useInfiniteQuery, useQueryClient } from '@tanstack/react-query';
import { useId, useRef, useState } from 'react';
import { listContents } from '@/api/conversations';
import { STATES } from '@/contents/states';
import Link from 'next/link';
import { channelLabels } from '@/api/channel-names';
import { useSession } from '@/session/auth-gate';
import { ArchiveAction, useArchivedChannels } from './channel-archive';
import { RenameChannelForm } from './channel-rename-form';
import { ErrorNotice } from './error-notice';
import { localTime } from './file-parts';
import { Meta } from './meta';
import { button, heading, rows, primaryButton, row } from './styles';
import { useChannels } from './use-channels';

export function ChannelList() {
  const { user } = useSession();
  const client = useQueryClient();
  const [archived, setArchived] = useState(false);
  const [notice, setNotice] = useState<{ id: string; label: string; archived: boolean } | null>(null);
  const active = useChannels();
  const stored = useArchivedChannels(archived);
  const channels = archived ? stored : active;

  function changed(id: string, label: string, next: boolean) {
    setNotice({ id, label, archived: next });
    // 재조회가 늦거나 실패해도 방금 보관한 채널에서 새 작업을 시작하지 못하게 한다.
    const queryKey = [next ? 'channels' : 'archived-channels', user.userId];
    void client.cancelQueries({ queryKey });
    client.setQueryData<typeof active.data>(queryKey, (cached) => cached && ({
      ...cached,
      pages: cached.pages.map((page) => ({
        ...page,
        items: page.items.filter((item) => item.channelId !== id),
      })),
    }));
    void client.invalidateQueries({ queryKey: ['channels', user.userId] });
    void client.invalidateQueries({ queryKey: ['archived-channels', user.userId] });
  }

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
      <button type="button" className={button} onClick={() => {
        setNotice(null);
        setArchived(!archived);
      }}>{archived ? '사용 중인 것 보기' : '보관한 것 보기'}</button>
      {notice && (
        <div className="rounded-xl bg-surface p-4 wrap-anywhere">
          <p role="status">{notice.label} 채널을 {notice.archived ? '보관했습니다.' : '복원했습니다.'}</p>
          {notice.archived && (
            <ArchiveAction key={notice.id} kind="채널" id={notice.id} archived onSuccess={(next) => changed(notice.id, notice.label, next)} />
          )}
        </div>
      )}
      {archived && <h2 className="text-lg font-semibold">보관한 채널</h2>}
      {archived && items?.length === 0 && !channels.error && <p>보관한 채널이 없습니다.</p>}
      {channels.isPending && <p role="status">채널을 불러오는 중입니다</p>}
      {!archived && items && !channels.error && (
        <section className="rounded-xl bg-surface p-4">
          <h2 className="text-lg font-semibold">첫 영상 만들기</h2>
          {items.length === 0 ? (
            <>
              <p>볼 수 있는 채널이 없습니다</p>
              <p>{user.admin
                ? '채널 등록을 눌러 영상을 만들 공간을 먼저 마련하세요. 등록 후 주제를 입력할 수 있습니다.'
                : '관리자에게 작업할 채널에 초대해 달라고 요청하세요. 주제를 저장하려면 편집 권한이 필요합니다.'}</p>
            </>
          ) : (
            <p>아래 채널에서 주제를 입력하세요. 이미 시작했다면 이어하기에서 저장한 영상을 고르세요.</p>
          )}
        </section>
      )}
      {items && items.length > 0 && (
        <ul className={rows}>
          {channelLabels(items).map((item) => (
            <ChannelItem
              key={item.channel.channelId}
              {...item}
              archived={archived}
              onSuccess={(next) => changed(item.channel.channelId, item.label, next)}
            />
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

type ItemProps = ReturnType<typeof channelLabels>[number] & {
  archived: boolean;
  onSuccess: (next: boolean) => void;
};

function ChannelItem({ channel, name, sharesName, label, archived, onSuccess }: ItemProps) {
  const nameId = useId();
  const addressId = useId();
  const renameButton = useRef<HTMLButtonElement>(null);
  const [open, setOpen] = useState(false);
  const [editing, setEditing] = useState(false);
  const [saved, setSaved] = useState(false);
  const showAddress = name !== channel.slug;

  function closeEditor(saved: boolean) {
    setEditing(false);
    setSaved(saved);
    renameButton.current?.focus();
  }

  return (
    <li className={row}>
      <h2 id={nameId} className="text-lg font-semibold wrap-anywhere">{name}</h2>
      {showAddress && <p id={addressId} className="text-sm wrap-anywhere text-muted">{channel.slug}</p>}
      <Meta
        items={[
          channel.locale,
          channel.zoneId,
          <>
            등록 <time dateTime={channel.createdAt}>{localTime(channel.createdAt)}</time>
          </>,
        ]}
      />
      <div className="mt-3 flex flex-wrap gap-2">
        <Link href={`/channels/contents?id=${channel.channelId}`} aria-label={`${label} 콘텐츠`} className={button}>
          콘텐츠
        </Link>
      </div>
      {!archived && (
        <>
          <div className="flex flex-wrap gap-2">
            <a href={`/contents/new?channel=${channel.channelId}`} aria-label={`${label} 주제 입력`} className={primaryButton}>
              주제 입력
            </a>
            <button className={button} aria-label={`${label} 이어하기`} aria-expanded={open} onClick={() => setOpen(!open)}>
              이어하기
            </button>
          </div>
          {open && <Resume channelId={channel.channelId} />}
          <div className="mt-3 flex flex-wrap gap-2">
            <Link href={`/channels/settings?id=${channel.channelId}`} aria-label={`${label} 제작 설정`} className={button}>
              제작 설정
            </Link>
            <Link href={`/channels/files?id=${channel.channelId}`} aria-label={`${label} 파일 보관함`} className={button}>
              파일 보관함
            </Link>
            <Link href={`/channels/sounds?id=${channel.channelId}`} aria-label={`${label} 음악과 효과음`} className={button}>
              음악과 효과음
            </Link>
            <Link href={`/channels/conversations?id=${channel.channelId}`} aria-label={`${label} GPT 작업실`} className={button}>
              GPT 작업실
            </Link>
            <button
              type="button"
              ref={renameButton}
              className={button}
              aria-describedby={sharesName && showAddress ? `${nameId} ${addressId}` : nameId}
              aria-expanded={editing}
              aria-disabled={editing}
              onClick={() => {
                if (editing) return;
                setSaved(false);
                setEditing(true);
              }}
            >
              채널 이름 바꾸기
            </button>
          </div>
          {editing && <RenameChannelForm channel={channel} onClose={closeEditor} />}
          {saved && <p role="status" className="text-sm text-muted">채널 이름을 저장했습니다.</p>}
        </>
      )}
      <ArchiveAction kind="채널" id={channel.channelId} archived={archived} onSuccess={onSuccess} />
    </li>
  );
}

// 모든 채널을 한꺼번에 조회하지 않고 사용자가 연 채널만 읽는다.
function Resume({ channelId }: { channelId: string }) {
  const { user } = useSession();
  const list = useInfiniteQuery({
    queryKey: ['contents', user.userId, channelId, 'resume'],
    queryFn: ({ pageParam, signal }) => listContents(channelId, pageParam, signal),
    initialPageParam: null as string | null,
    getNextPageParam: (page) => page.nextCursor,
    gcTime: 0,
  });
  if (list.isPending) return <p role="status">저장한 영상을 찾고 있습니다</p>;
  if (list.error) return (
    <ErrorNotice error={list.error}>
      <button className={button} onClick={() => void list.refetch()}>다시 확인</button>
    </ErrorNotice>
  );
  const items = list.data.pages.flatMap((page) => page.items)
    .filter(({ state }) => state !== 'PUBLISHED' && state !== 'CANCELLED');
  return (
    <section aria-label="제작 중인 영상" className="mt-2 flex flex-col divide-y divide-line rounded-lg bg-surface px-4">
      {items.map(({ contentId, topic, state, updatedAt }) => (
        <Link key={contentId} href={`/contents/view?id=${contentId}`} className="flex flex-col gap-1 py-3 break-words hover:text-accent">
          <strong>{topic.title}</strong>
          <span className="text-sm text-muted">{STATES[state].name} · {localTime(updatedAt)}</span>
        </Link>
      ))}
      {list.hasNextPage ? (
        <button className={button} disabled={list.isFetching} onClick={() => void list.fetchNextPage()}>이전 영상 더 보기</button>
      ) : !items.length && <p className="py-3">제작 중인 영상이 없습니다. 주제 입력으로 시작하세요.</p>}
    </section>
  );
}
