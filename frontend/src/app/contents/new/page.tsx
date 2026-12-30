import { ChannelWriteGuard } from '@/components/content-archive';
import { Suspense } from 'react';
import { ContentForm } from '@/components/content-form';

export default function NewContentPage() {
  // 주소의 channel 은 브라우저에서만 읽는다. Suspense 가 없으면 정적으로 빌드하지 못한다
  return (
    <Suspense>
      <ChannelWriteGuard param="channel"><ContentForm /></ChannelWriteGuard>
    </Suspense>
  );
}
