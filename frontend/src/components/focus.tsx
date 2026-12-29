'use client';

import { useEffect, useEffectEvent, useRef, type ReactNode } from 'react';
import { flushSync } from 'react-dom';

/** 누른 버튼이 사라져 잃은 초점을 옮긴다. 사람이 [from] 밖의 다른 곳에 둔 초점은 빼앗지 않는다. */
export function recoverFocus(target: HTMLElement | null | undefined, from: HTMLElement | null, options?: FocusOptions) {
  const { activeElement, body } = document;
  if (activeElement === body || from?.contains(activeElement)) target?.focus(options);
}

/** 누른 버튼 대신 나타나는 단계의 제목. 키보드와 화면 낭독기가 새 단계를 놓치지 않게 초점을 받는다. */
export function StepHeading({ as: Tag = 'h3', className = 'font-semibold', children }: { as?: 'h1' | 'h3'; className?: string; children: ReactNode }) {
  const title = useRef<HTMLHeadingElement>(null);
  useEffect(() => title.current?.focus(), []);
  return (
    <Tag ref={title} tabIndex={-1} className={className}>
      {children}
    </Tag>
  );
}

/** 뒤로 가기 캐시는 화면을 그대로 얼린다. 얼기 전에 비밀값을 지운다. */
export function useForgetOnLeave(forget: () => void) {
  const forgetNow = useEffectEvent(() => flushSync(forget));
  useEffect(() => {
    const leave = () => forgetNow();
    window.addEventListener('pagehide', leave);
    return () => window.removeEventListener('pagehide', leave);
  }, []);
}
