'use client';

import { useQuery } from '@tanstack/react-query';
import Link from 'next/link';
import { useSearchParams } from 'next/navigation';
import { useRef, useState } from 'react';
import { assetContentPath, checkAssetContent, getAsset, type Asset } from '@/api/client';
import { KIND_NAMES } from '@/files/formats';
import { useSession } from '@/session/auth-gate';
import { ErrorNotice } from './error-notice';
import { fileSize, localTime, Rights, StorageHint } from './file-parts';
import { button, heading } from './styles';

export const UUID = /^[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}$/;

const STATUSES: Record<Asset['status'], string> = {
  PENDING: '확정 전',
  READY: '확정됨',
  EXPIRED: '기한이 지나 가져오지 못함',
};

const SOURCES: Record<Asset['sourceMode'], string> = {
  MOCK: '시험용 공급사',
  MANUAL_IMPORT: '직접 가져옴',
  LOCAL: '로컬에서 만듦',
  OFFICIAL_API: '공급사 API',
};

export function AssetView() {
  const assetId = useSearchParams()?.get('id') ?? '';
  return (
    <>
      <h1 className={heading}>파일</h1>
      {/* key 가 없으면 다른 파일로 옮겨도 앞 파일의 재생 실패가 남는다 */}
      {UUID.test(assetId) ? <Details key={assetId} assetId={assetId} /> : <p>파일을 찾을 수 없습니다. 주소를 확인하세요</p>}
      <Link href="/files" className={button}>
        파일 가져오기
      </Link>
    </>
  );
}

function Details({ assetId }: { assetId: string }) {
  const { user } = useSession();
  const { data: asset, error, refetch } = useQuery({
    queryKey: ['asset', user.userId, assetId],
    queryFn: ({ signal }) => getAsset(assetId, signal),
    // 탭을 옮겼다 돌아온 사이의 오류로 보던 영상이 사라지지 않게 한다
    refetchOnWindowFocus: false,
  });

  if (error) {
    return (
      <ErrorNotice error={error}>
        {error.status !== 404 && (
          <button type="button" className={button} onClick={() => void refetch()}>
            다시 시도
          </button>
        )}
      </ErrorNotice>
    );
  }
  if (!asset) return <p role="status">파일을 불러오는 중입니다</p>;

  const { status, readyAt, durationMs } = asset;
  const facts: [string, string][] = [
    ['상태', STATUSES[status]],
    ['종류', KIND_NAMES[asset.kind]],
    ['형식', asset.mediaType],
    ['크기', fileSize(asset.sizeBytes)],
    ...(durationMs === null ? [] : [['길이', `${durationMs / 1000}초 (가져올 때 적은 값)`] as [string, string]]),
    ['출처', SOURCES[asset.sourceMode]],
    ['출처 메모', asset.sourceNote ?? '없음'],
    ['접수', localTime(asset.createdAt)],
    ...(readyAt === null ? [] : [['확정', localTime(readyAt)] as [string, string]]),
    ...(status === 'PENDING' ? [['확정 기한', localTime(asset.expiresAt)] as [string, string]] : []),
  ];
  return (
    <>
      <p>
        <Rights status={asset.rightsStatus} />
      </p>
      {asset.kind === 'AUDIO' && asset.rightsStatus === 'CLEARED' && (
        <p className="text-sm text-muted">
          사람이 기록한 판정입니다. 이용 기한이 지났는지는 반영되지 않습니다. 음악과 효과음은 채널의 &ldquo;음악과 효과음&rdquo;에서 확인하세요.
        </p>
      )}
      {asset.kind === 'IMAGE' && asset.rightsStatus !== 'CLEARED' && (
        <p className="text-sm text-muted">
          이 이미지를 영상에 쓸 권리를 말합니다. 증빙으로 쓴 이미지라면 그 소리의 권리와는 상관없습니다.
        </p>
      )}
      {status === 'READY' ? <Preview asset={asset} /> : <p>확정한 파일만 볼 수 있습니다</p>}
      {status === 'READY' && asset.kind === 'AUDIO' && (
        <Link href={`/sounds/new?asset=${assetId}`} className={button}>
          음악·효과음으로 등록
        </Link>
      )}
      <dl className="flex flex-col gap-3 border-y border-line py-4">
        {facts.map(([name, value]) => (
          <div key={name} className="flex gap-3">
            <dt className="w-20 shrink-0 text-muted">{name}</dt>
            <dd className="min-w-0 break-words">{value}</dd>
          </div>
        ))}
      </dl>
      <Link href={`/channels/files?id=${asset.channelId}`} className={button}>
        이 채널의 파일 보관함
      </Link>
    </>
  );
}

function Preview({ asset }: { asset: Asset }) {
  const { user } = useSession();
  const [broken, setBroken] = useState(false);
  const { error, isPending, isFetching, refetch } = useQuery({
    queryKey: ['asset-content', user.userId, asset.assetId],
    queryFn: ({ signal }) => checkAssetContent(asset.assetId, signal),
    refetchOnWindowFocus: false,
  });
  const path = assetContentPath(asset.assetId);

  if (isPending || (broken && isFetching)) return <p role="status">파일을 볼 수 있는지 확인하는 중입니다</p>;

  const reopen = () => {
    setBroken(false);
    void refetch();
  };
  if (error) {
    return (
      <ErrorNotice error={error}>
        <StorageHint error={error} />
        <button type="button" className={button} onClick={reopen}>
          다시 시도
        </button>
      </ErrorNotice>
    );
  }

  const onError = () => {
    setBroken(true);
    void refetch();
  };
  return (
    <>
      {broken ? (
        <div role="alert" className="flex flex-col items-start gap-2">
          <p>파일은 받을 수 있지만 이 브라우저가 재생하지 못하는 형식입니다. 내려받아 확인하세요.</p>
          <button type="button" className={button} onClick={reopen}>
            다시 열기
          </button>
        </div>
      ) : (
        <Media kind={asset.kind} path={path} onError={onError} />
      )}
      {/* download 가 있으면 503 이 와도 화면이 오류 본문으로 바뀌지 않는다 */}
      <a href={`${path}?download`} download className={button}>
        내려받기
      </a>
    </>
  );
}

function Media({ kind, path, onError }: { kind: Asset['kind']; path: string; onError: () => void }) {
  switch (kind) {
    case 'IMAGE':
      // next/image 는 쿠키 없이 서버에서 다시 받아 캐시에 남긴다
      // eslint-disable-next-line @next/next/no-img-element
      return <img src={path} alt="미리보기" className="w-full max-h-[70dvh] rounded-lg object-contain" onError={onError} />;
    case 'VIDEO':
      return <VideoPreview path={path} onError={onError} />;
    case 'AUDIO':
      return <audio src={path} aria-label="미리듣기" className="w-full" onError={onError} controls preload="metadata" />;
    case 'CAPTION':
      return <p>자막은 내려받아 확인합니다</p>;
  }
}

function VideoPreview({ path, onError }: { path: string; onError: () => void }) {
  const video = useRef<HTMLVideoElement>(null);
  const [canSeek, setCanSeek] = useState(false);

  const updateCanSeek = () => {
    const media = video.current;
    setCanSeek(media !== null && media.readyState >= HTMLMediaElement.HAVE_METADATA && Number.isFinite(media.duration) && media.duration > 0);
  };
  const seek = (seconds: number) => {
    const media = video.current;
    if (media && canSeek && Number.isFinite(media.duration)) {
      media.currentTime = Math.min(media.duration, Math.max(0, media.currentTime + seconds));
    }
  };

  return (
    <div className="flex flex-col gap-2">
      {/* 70dvh 면 360×740 화면에서 세로 영상의 이동 막대가 첫 화면 아래로 잘린다 */}
      <video
        ref={video}
        src={path}
        aria-label="미리보기"
        className="w-full max-h-[60dvh] rounded-lg"
        onError={onError}
        onLoadedMetadata={updateCanSeek}
        onDurationChange={updateCanSeek}
        onEmptied={() => setCanSeek(false)}
        controls
        playsInline
        preload="metadata"
      />
      <div role="group" aria-label="영상 재생 위치" className="flex flex-wrap gap-2">
        <button type="button" className={`${button} flex-1 sm:flex-none`} disabled={!canSeek} onClick={() => seek(-10)}>
          10초 뒤로
        </button>
        <button type="button" className={`${button} flex-1 sm:flex-none`} disabled={!canSeek} onClick={() => seek(10)}>
          10초 앞으로
        </button>
      </div>
    </div>
  );
}
