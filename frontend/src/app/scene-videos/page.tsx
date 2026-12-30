import { Suspense } from 'react';
import { SceneVideoGuide } from '@/video-tools/guide';
import { CurrentRevisionVideoImport } from './video-import';

export default function SceneVideosPage() {
  return (
    <Suspense>
      <SceneVideoGuide />
      <CurrentRevisionVideoImport />
    </Suspense>
  );
}
