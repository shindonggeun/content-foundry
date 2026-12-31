import { useInfiniteQuery } from '@tanstack/react-query';
import { useRef, useState } from 'react';
import { flushSync } from 'react-dom';
import { listChannelAssets, type Asset } from '@/api/client';
import { useSession } from '@/session/auth-gate';
import { ErrorNotice } from './error-notice';
import type { Evidence } from './evidence-picker';
import { fileSize, localTime } from './file-parts';
import { button } from './styles';

/** 이 채널에 사람이 가져와서 확정한 파일. 보관함의 같은 목록과 캐시를 함께 쓴다. */
export function useImportedAssets(channelId: string, kind: Asset['kind'], enabled: boolean) {
  const { user } = useSession();
  const { data, ...query } = useInfiniteQuery({
    queryKey: ['assets', user.userId, channelId, kind, null],
    queryFn: ({ pageParam, signal }) => listChannelAssets(channelId, { kind, cursor: pageParam }, signal),
    initialPageParam: null as string | null,
    getNextPageParam: (last) => last.nextCursor,
    enabled,
  });
  const items = data?.pages
    .flatMap((loaded) => loaded.items)
    .filter(({ sourceMode, status }) => sourceMode === 'MANUAL_IMPORT' && status === 'READY');
  return { items, ...query };
}

type Query = ReturnType<typeof useImportedAssets>;

/** 목록의 상태와 이어서 불러오는 버튼. */
export function MoreAssets({ query, name, empty }: { query: Query; name: string; empty: string }) {
  const { items, error, isFetching, isFetchNextPageError, hasNextPage, fetchNextPage, refetch } = query;
  return (
    <>
      {isFetching && <p role="status">{name} 목록을 불러오는 중입니다</p>}
      {error && (
        <ErrorNotice error={error}>
          <button type="button" className={button} onClick={() => void (isFetchNextPageError ? fetchNextPage() : refetch())}>
            {name} 목록 다시 시도
          </button>
        </ErrorNotice>
      )}
      {items && hasNextPage && !error && (
        <button type="button" className={button} disabled={isFetching} onClick={() => void fetchNextPage()}>
          {name} 더 보기
        </button>
      )}
      {items && !hasNextPage && !isFetching && (
        <p className="text-sm text-muted">{items.length === 0 ? empty : `${name} 목록을 모두 불러왔습니다`}</p>
      )}
    </>
  );
}

/** 증빙으로 고를 수 있는, 앞서 가져온 이미지. 사람이 눌러야 불러온다. */
export function useLibraryImages(channelId: string) {
  const [open, setOpen] = useState(false);
  const query = useImportedAssets(channelId, 'IMAGE', open);
  const panel = useRef<HTMLDivElement>(null);
  // 보관함에서 읽어 둔 목록이 캐시에 있어도 누르기 전에는 보이지 않는다
  const images: Evidence[] = (open ? (query.items ?? []) : []).map(({ assetId, sourceNote, sizeBytes, readyAt }) => ({
    assetId,
    label: [sourceNote ?? '출처 메모 없음', `(${fileSize(sizeBytes)})`, readyAt && `· ${localTime(readyAt)}`].filter(Boolean).join(' '),
  }));
  const more = open ? (
    <div ref={panel} tabIndex={-1} className="flex flex-col gap-2">
      <MoreAssets query={query} name="이미지" empty="가져온 이미지가 없습니다" />
    </div>
  ) : (
    <button
      type="button"
      className={button}
      onClick={() => {
        // 누른 버튼이 사라지므로 초점을 옮긴다
        flushSync(() => setOpen(true));
        panel.current?.focus();
      }}
    >
      이 채널에 가져온 이미지 불러오기
    </button>
  );
  return { images, more };
}
