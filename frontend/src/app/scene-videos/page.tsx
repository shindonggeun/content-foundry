import { Suspense } from 'react';
import { SceneVideoGuide } from '@/video-tools/guide';

export default function SceneVideosPage() {
  return (
    <Suspense>
      <SceneVideoGuide />
    </Suspense>
  );
}
