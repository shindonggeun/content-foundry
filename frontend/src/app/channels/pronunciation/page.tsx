import { ChannelWriteGuard } from '@/components/content-archive';
import { Suspense } from 'react';
import { PronunciationDictionaryView } from '@/components/pronunciation-dictionary';

export default function PronunciationDictionaryPage() {
  // 주소의 id 는 브라우저에서만 읽는다. Suspense 가 없으면 정적으로 빌드하지 못한다
  return (
    <Suspense>
      <ChannelWriteGuard><PronunciationDictionaryView /></ChannelWriteGuard>
    </Suspense>
  );
}
