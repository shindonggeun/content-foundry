import type { Viewport } from 'next';
import { Suspense } from 'react';
import { ConversationView } from '@/components/conversation-view';

// Android 는 키보드가 올라오면 화면 높이를 줄여 입력창이 그 위에 남는다. iOS 는 이 값을 몰라 useCoveredHeight 가 잰다
export const viewport: Viewport = { interactiveWidget: 'resizes-content' };

export default function ConversationPage() {
  // 주소의 id 는 브라우저에서만 읽는다. Suspense 가 없으면 정적으로 빌드하지 못한다
  return (
    <Suspense>
      <ConversationView />
    </Suspense>
  );
}
