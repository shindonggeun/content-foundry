import { ChannelWriteGuard } from '@/components/content-archive';
import { Suspense } from 'react';
import { FileLibrary } from '@/components/file-library';

export default function ChannelFilesPage() {
  // 주소의 id 와 거르기 값은 브라우저에서만 읽는다. Suspense 가 없으면 정적으로 빌드하지 못한다
  return (
    <Suspense>
      <ChannelWriteGuard><FileLibrary /></ChannelWriteGuard>
    </Suspense>
  );
}
