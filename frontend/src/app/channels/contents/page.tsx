import { Suspense } from 'react';
import { ContentList } from '@/components/content-list';

export default function ChannelContentsPage() {
  // 주소의 id 와 구분은 브라우저에서만 읽는다. Suspense 가 없으면 정적으로 빌드하지 못한다
  return (
    <Suspense>
      <ContentList />
    </Suspense>
  );
}
