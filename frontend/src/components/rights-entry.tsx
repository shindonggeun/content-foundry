import { useQuery } from '@tanstack/react-query';
import Link from 'next/link';
import { getAssetRights, type Asset } from '@/api/client';
import { useSession } from '@/session/auth-gate';
import { rightsState, type RightsState } from '@/sounds/track';
import { Rights } from './file-parts';
import { button } from './styles';
import { useRightsRole } from './use-channels';
import { useNow } from './use-now';

export function useAssetRights(asset: Asset) {
  const { user } = useSession();
  const queryKey = ['asset-rights', user.userId, asset.assetId];
  return { queryKey, ...useQuery({ queryKey, queryFn: ({ signal }) => getAssetRights(asset.assetId, signal) }) };
}

const ACTIONS: Record<RightsState['is'], string> = {
  none: '이용 권리 확인하기',
  blocked: '이용 권리 보기',
  expired: '이용 권리 다시 확인하기',
  soon: '이용 권리 보기',
  cleared: '이용 권리 보기',
};

/** 파일 화면의 권리 표시. 기한이 있는 확인은 파일의 값에 나타나지 않아 기록을 읽는다. 읽지 못하면 파일의 값을 보인다. */
export function VideoRights({ asset }: { asset: Asset }) {
  const { data, isPending } = useAssetRights(asset);
  const { is } = rightsState(data?.rights ?? null, useNow());
  if (isPending) return <p role="status">이용 권리를 불러오는 중입니다</p>;
  const status = is === 'expired' ? 'REVIEW_REQUIRED' : (data?.rightsStatus ?? asset.rightsStatus);
  return (
    <p>
      <Rights status={status} />
    </p>
  );
}

/** 권리 기록으로 가는 링크. 폰에서 영상과 조작 버튼을 밀어 내리지 않게 미리보기 아래에 둔다. */
export function RightsLink({ asset }: { asset: Asset }) {
  const { data, isPending } = useAssetRights(asset);
  const { cannotRecord } = useRightsRole(asset.channelId);
  const { is } = rightsState(data?.rights ?? null, useNow());
  if (isPending) return null;
  return (
    <Link href={`/files/rights?id=${asset.assetId}`} className={button}>
      {cannotRecord ? '이용 권리 보기' : ACTIONS[is]}
    </Link>
  );
}
