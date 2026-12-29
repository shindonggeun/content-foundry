import { useSyncExternalStore } from 'react';

/** iOS 는 키보드가 올라와도 화면 높이를 줄이지 않고 아래를 덮는다. 덮인 높이를 재어 입력창을 그 위에 둔다. */
function measure(): number {
  const view = window.visualViewport;
  // 확대해도 보이는 높이가 줄어든다. 키보드가 아니다
  if (!view || view.scale > 1.01) return 0;
  return Math.max(0, Math.round(window.innerHeight - view.height - view.offsetTop));
}

function subscribe(listener: () => void) {
  const view = window.visualViewport;
  view?.addEventListener('resize', listener);
  view?.addEventListener('scroll', listener);
  return () => {
    view?.removeEventListener('resize', listener);
    view?.removeEventListener('scroll', listener);
  };
}

export const useCoveredHeight = () => useSyncExternalStore(subscribe, measure, () => 0);
