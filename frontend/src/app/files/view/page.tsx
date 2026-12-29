import { Suspense } from 'react';
import { AssetView } from '@/components/asset-view';

export default function FilePage() {
  // 주소의 id 는 브라우저에서만 읽는다. Suspense 가 없으면 정적으로 빌드하지 못한다
  return (
    <Suspense>
      <AssetView />
    </Suspense>
  );
}
