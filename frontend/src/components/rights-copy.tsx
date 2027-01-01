import { useMutation } from '@tanstack/react-query';
import { useId, useState } from 'react';
import { getAssetRights, type Asset, type AssetRightsRecord } from '@/api/client';
import { copyOf } from '@/files/rights';
import type { RightsDraft } from '@/sounds/track';
import { ErrorNotice } from './error-notice';
import { localTime, RIGHTS } from './file-parts';
import { MoreAssets, useImportedAssets } from './library-images';
import { Choices, seconds } from './sound-parts';
import { button } from './styles';

type Props = {
  asset: Asset;
  /** 이번에 기록한 영상. 먼저 골라 둔다. */
  recent: Asset | null;
  now: number;
  /** 이미 적은 칸이 있다. */
  filled: boolean;
  onCopy: (values: Partial<RightsDraft>) => void;
};

/** 같은 도구로 만든 영상이 여럿일 때 다시 적지 않게 한다. 판정과 확인은 채우지 않는다. */
export function RightsCopy({ asset, recent, now, filled, onCopy }: Props) {
  const id = useId();
  const [open, setOpen] = useState(false);
  const [picked, setPicked] = useState(recent?.assetId ?? '');
  const query = useImportedAssets(asset.channelId, 'VIDEO', open);
  const listed = (query.items ?? []).filter(({ assetId }) => assetId !== asset.assetId && assetId !== recent?.assetId);
  const videos = [...(recent ? [recent] : []), ...listed];
  const load = useMutation({ mutationFn: () => getAssetRights(picked) });
  const record = load.data?.rights;

  return (
    <div className="flex flex-col items-start gap-3 rounded-lg border border-line p-4">
      <button type="button" className={button} aria-expanded={open} aria-controls={id} onClick={() => setOpen(!open)}>
        다른 영상의 기록 불러오기
      </button>
      <div id={id} hidden={!open} className="flex w-full min-w-0 flex-col items-start gap-3">
        <p className="text-sm text-muted">
          이 채널에 가져온 다른 영상의 마지막 기록으로 아래 칸을 채웁니다. 판정과 메모는 채우지 않습니다.
          {filled && ' 이미 적은 칸은 불러온 내용으로 바뀝니다.'}
        </p>
        {videos.length > 0 && (
          <Choices
            legend="불러올 영상"
            name="copyFrom"
            value={picked}
            onChange={(assetId) => {
              setPicked(assetId);
              load.reset();
            }}
            options={videos.map((video) => ({ value: video.assetId, label: labelOf(video, video === recent) }))}
          />
        )}
        <MoreAssets query={query} name="영상" empty="가져온 영상이 없습니다" />
        <button
          type="button"
          className={`${button} aria-disabled:opacity-60`}
          aria-disabled={!picked || load.isPending}
          onClick={() => {
            if (!picked || load.isPending) return;
            load.mutate(undefined, {
              onSuccess: ({ rights }) => {
                if (rights?.decision === 'CLEARED') onCopy(copyOf(rights, now));
              },
            });
          }}
        >
          {load.isPending ? '불러오는 중' : '고른 영상의 기록으로 채우기'}
        </button>
        {load.error && <ErrorNotice error={load.error} />}
        <p role="status" className="empty:hidden">
          {load.data && resultOf(record ?? null, now)}
        </p>
      </div>
    </div>
  );
}

function resultOf(rights: AssetRightsRecord | null, now: number): string {
  if (!rights) return '이 영상에는 권리 기록이 없어 채울 것이 없습니다.';
  if (rights.decision !== 'CLEARED') return '사용 불가로 기록한 영상이라 채울 것이 없습니다.';
  const lost = rights.expiresAt !== null && !copyOf(rights, now).lastDay;
  return [
    '칸을 채웠습니다. 이 영상에도 맞는지 하나씩 확인하세요.',
    lost && '불러온 기록은 기한이 지났거나 오늘 끝나 마지막 날을 비웠습니다. 비워 두면 기한 없음으로 기록되니 이용 조건을 다시 보고 적으세요.',
  ]
    .filter(Boolean)
    .join(' ');
}

/**
 * 목록의 값에는 기한이 있는 확인이 나타나지 않는다. 확인 안 됨은 그대로 보이면 틀릴 수 있어 적지 않는다. 방금 기록한
 * 영상에는 기록하기 전의 값이 남아 있어 아예 적지 않는다.
 */
function labelOf({ sourceNote, durationMs, readyAt, rightsStatus }: Asset, justRecorded: boolean): string {
  return [
    sourceNote ?? '출처 메모 없음',
    durationMs !== null && seconds(durationMs),
    readyAt && localTime(readyAt),
    !justRecorded && rightsStatus !== 'REVIEW_REQUIRED' && RIGHTS[rightsStatus],
  ]
    .filter(Boolean)
    .join(' · ');
}
