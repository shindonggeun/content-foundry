'use client';

import { useInfiniteQuery, useQuery } from '@tanstack/react-query';
import Link from 'next/link';
import { useSearchParams } from 'next/navigation';
import { useId } from 'react';
import { getStorageUsage, listChannelAssets, type Asset, type StorageUsage } from '@/api/client';
import { KIND_NAMES } from '@/files/formats';
import { useSession } from '@/session/auth-gate';
import { UUID } from './asset-view';
import { ErrorNotice } from './error-notice';
import { fileSize, localTime, Rights, RIGHTS } from './file-parts';
import { Meta } from './meta';
import { seconds } from './sound-parts';
import { button, choiceButton, heading, row, rowLink, rows, section, sectionHeading } from './styles';
import { useChannelName } from './use-channels';

/** 주소는 사람이 고칠 수 있다. 모르는 값은 전체로 본다. */
export function known<T extends string>(names: Record<T, string>, value: string | null | undefined): T | null {
  return value && Object.hasOwn(names, value) ? (value as T) : null;
}

export function FileLibrary() {
  const search = useSearchParams();
  const channelId = search?.get('id') ?? '';
  return (
    <>
      {UUID.test(channelId) ? (
        <Library
          key={channelId}
          channelId={channelId}
          kind={known(KIND_NAMES, search?.get('kind'))}
          rightsStatus={known(RIGHTS, search?.get('rights'))}
        />
      ) : (
        <>
          <h1 className={heading}>파일 보관함</h1>
          <p>채널을 찾을 수 없습니다. 주소를 확인하세요</p>
        </>
      )}
      <Link href="/files" className={button}>
        파일 가져오기
      </Link>
      <Link href="/channels" className={button}>
        채널 목록
      </Link>
    </>
  );
}

/** 주소가 원본이라 파일을 열어 보고 뒤로 와도 찾던 조건이 남는다. router.replace 는 누를 때마다 화면 서버에 다녀온다. */
export function filterBy(name: 'kind' | 'rights' | 'group', value: string | null) {
  const query = new URLSearchParams(window.location.search);
  if (value) query.set(name, value);
  else query.delete(name);
  window.history.replaceState(null, '', `?${query}`);
}

type Props = { channelId: string; kind: Asset['kind'] | null; rightsStatus: Asset['rightsStatus'] | null };

function Library({ channelId, kind, rightsStatus }: Props) {
  const { user } = useSession();
  const nameOfChannel = useChannelName(channelId);
  const assets = useInfiniteQuery({
    queryKey: ['assets', user.userId, channelId, kind, rightsStatus],
    queryFn: ({ pageParam, signal }) => listChannelAssets(channelId, { kind, rightsStatus, cursor: pageParam }, signal),
    initialPageParam: null as string | null,
    getNextPageParam: (last) => last.nextCursor,
  });
  const usage = useQuery({
    queryKey: ['storage-usage', user.userId, channelId],
    queryFn: ({ signal }) => getStorageUsage(channelId, signal),
  });
  const items = assets.data?.pages.flatMap((loaded) => loaded.items);
  let result = '';
  if (assets.isPending) result = '파일을 불러오는 중입니다';
  else if (items?.length === 0) result = kind || rightsStatus ? '조건에 맞는 파일이 없습니다' : '확정한 파일이 없습니다';
  else if (items) result = `불러온 파일 ${items.length}개${assets.hasNextPage ? ', 더 있습니다' : ''}`;
  // 없는 채널이면 둘 다 404 다. 같은 말을 두 번 하지 않는다
  const sameNotFound = assets.error?.status === 404 && usage.error?.status === 404;

  return (
    <>
      <h1 className={heading}>
        파일 보관함 <span className="font-normal wrap-anywhere text-muted">{nameOfChannel}</span>
      </h1>
      {usage.isPending && <p role="status">저장 용량을 불러오는 중입니다</p>}
      {usage.data && <Usage usage={usage.data} />}
      {usage.error && !sameNotFound && (
        <ErrorNotice error={usage.error}>
          {usage.error.status !== 404 && (
            <button type="button" className={button} onClick={() => void usage.refetch()}>
              저장 용량 다시 시도
            </button>
          )}
        </ErrorNotice>
      )}
      <Filter label="종류" names={KIND_NAMES} value={kind} onChange={(value) => filterBy('kind', value)} />
      <Filter label="이용 권리" names={RIGHTS} value={rightsStatus} onChange={(value) => filterBy('rights', value)} />
      <p className="text-sm text-muted">
        소리의 이용 기한이 지났는지는 이용 권리에 반영되지 않습니다. 기한은{' '}
        <Link href={`/channels/sounds?id=${channelId}`} className="underline decoration-line underline-offset-4 hover:decoration-ink">
          음악과 효과음
        </Link>
        에서 확인하세요.
      </p>
      <p className="text-sm text-muted">
        기한을 적어 확인한 영상은 목록에 &ldquo;확인 안 됨&rdquo;으로 보입니다. 지금 권리는 파일을 열어 확인하세요.
      </p>
      <p className="text-sm text-muted">쓰지 않는 파일은 열어서 지울 수 있습니다. 채널 소유자만 지울 수 있습니다.</p>
      {/* 늘 있어야 거른 결과가 바뀐 것을 화면 낭독기가 읽는다 */}
      <p role="status" className="empty:hidden">
        {result}
      </p>
      {items && items.length > 0 && (
        <ul className={rows}>
          {items.map((asset) => (
            <FileItem key={asset.assetId} asset={asset} />
          ))}
        </ul>
      )}
      {assets.error && (
        <ErrorNotice error={assets.error}>
          {!assets.isFetchNextPageError && assets.error.status !== 404 && (
            <button type="button" className={button} onClick={() => void assets.refetch()}>
              다시 시도
            </button>
          )}
        </ErrorNotice>
      )}
      {assets.hasNextPage && (
        <button
          type="button"
          className={button}
          disabled={assets.isFetchingNextPage}
          onClick={() => void assets.fetchNextPage()}
        >
          {assets.isFetchingNextPage ? '불러오는 중' : '더 보기'}
        </button>
      )}
    </>
  );
}

function Usage({ usage }: { usage: StorageUsage }) {
  const amount = ({ fileCount, totalBytes }: { fileCount: number; totalBytes: number }) =>
    `${fileCount}개, ${fileSize(totalBytes)}`;
  return (
    <section aria-label="저장 용량" className={section}>
      <h2 className={sectionHeading}>채널 전체 저장 용량</h2>
      <p>전체 {amount(usage)}</p>
      <dl className="grid grid-cols-[auto_1fr] gap-x-4 text-sm">
        {usage.byKind.map((of) => (
          <div key={of.kind} className="contents">
            <dt className="text-muted">{KIND_NAMES[of.kind]}</dt>
            <dd className="min-w-0 break-words">{amount(of)}</dd>
          </div>
        ))}
      </dl>
      <p className="text-sm text-muted">확정한 파일만 셉니다. 올리는 중인 파일은 들어가지 않습니다</p>
    </section>
  );
}

export function Filter<T extends string>({
  label,
  names,
  value,
  onChange,
}: {
  label: string;
  names: Record<T, string>;
  value: T | null;
  onChange: (value: T | null) => void;
}) {
  const choices: [T | null, string][] = [[null, '전체'], ...(Object.entries(names) as [T, string][])];
  return (
    <div role="group" aria-label={label} className="flex flex-wrap items-center gap-2">
      <span aria-hidden="true" className="w-full text-sm text-muted">
        {label}
      </span>
      {choices.map(([choice, name]) => (
        <button
          key={name}
          type="button"
          className={choiceButton}
          aria-pressed={value === choice}
          onClick={() => onChange(choice)}
        >
          {name}
        </button>
      ))}
    </div>
  );
}

/** 미리보기는 받지 않는다. 이미지 하나가 20MiB 까지라 한 쪽에 수백 MB 가 될 수 있다. */
function FileItem({ asset }: { asset: Asset }) {
  const id = useId();
  const { assetId, kind, mediaType, sizeBytes, durationMs, readyAt, rightsStatus, sourceNote } = asset;
  const title = sourceNote ?? '출처 메모 없음';
  return (
    <li className={row}>
      <div className="flex flex-wrap items-start justify-between gap-x-3 gap-y-1">
        <Link
          href={`/files/view?id=${assetId}`}
          aria-label={`${title} 열기`}
          aria-describedby={`${id}-traits`}
          className={rowLink}
        >
          {title}
        </Link>
        <Rights status={rightsStatus} />
      </div>
      <Meta
        id={`${id}-traits`}
        items={[
          KIND_NAMES[kind],
          mediaType,
          fileSize(sizeBytes),
          durationMs !== null && seconds(durationMs),
          readyAt && (
            <>
              확정 <time dateTime={readyAt}>{localTime(readyAt)}</time>
            </>
          ),
        ]}
      />
      {kind === 'AUDIO' && rightsStatus === 'CLEARED' && (
        <p className="text-sm text-muted">이용 기한은 반영되지 않습니다</p>
      )}
    </li>
  );
}
