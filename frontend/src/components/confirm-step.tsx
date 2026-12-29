import { useEffect, useRef, useState, type ReactNode } from 'react';
import type { ApiError } from '@/api/client';
import { Facts, type Fact } from './sound-parts';
import { button, primaryButton } from './styles';

/**
 * 고칠 수 없는 기록을 입력, 확인, 보내기로 나눈다. body 는 확인 단계에 보이는 값이자 보낼 값이고, null 이면 입력
 * 단계다. 단계가 바뀌거나 결과가 나오면 누른 버튼이 사라지므로 초점을 제목으로 옮긴다.
 */
export function useConfirmStep<Body, Notice>(initial: { body: Body; notice: Notice } | null = null) {
  const [body, setBody] = useState<Body | null>(initial?.body ?? null);
  const [notice, setNotice] = useState<Notice | null>(initial?.notice ?? null);
  const [busy, setBusy] = useState(false);
  const sending = useRef(false);
  const heading = useRef<HTMLHeadingElement>(null);
  const shown = useRef<{ confirming: boolean; notice: Notice | null }>({ confirming: body !== null, notice });
  const confirming = body !== null;

  useEffect(() => {
    const before = shown.current;
    shown.current = { confirming, notice };
    if (before.confirming !== confirming || (notice !== null && before.notice !== notice)) heading.current?.focus();
  }, [confirming, notice]);

  /** busy 는 다음 렌더에야 바뀌어 연달아 누른 두 번째를 막지 못한다. */
  async function once(task: () => Promise<void>) {
    if (sending.current) return;
    sending.current = true;
    setBusy(true);
    try {
      await task();
    } finally {
      sending.current = false;
      setBusy(false);
    }
  }

  return { body, setBody, notice, setNotice, busy, once, heading };
}

/** 오류를 던지지 않고 값으로 받는다. */
export const settle = <T,>(sent: Promise<T>): Promise<{ value: T; error: null } | { value: null; error: ApiError }> =>
  sent.then(
    (value) => ({ value, error: null }),
    (error: ApiError) => ({ value: null, error }),
  );

type Props = {
  facts: Fact[];
  action: string;
  busy: boolean;
  /** 앞서 보낸 것의 결과를 모르면 다시 보내지도 고치지도 못한다. */
  locked: boolean;
  /** 사람이 볼 것이 아직 다 보이지 않았으면 보내지 못한다. */
  ready?: boolean;
  onBack: () => void;
  onConfirm: () => void;
  children?: ReactNode;
};

export function ConfirmStep({ facts, action, busy, locked, ready = true, onBack, onConfirm, children }: Props) {
  const unsettled = busy || locked;
  // 새로고침하면 보낸 요청을 이어서 확인할 수 없다
  useEffect(() => {
    if (!unsettled) return;
    const confirmLeave = (event: BeforeUnloadEvent) => event.preventDefault();
    window.addEventListener('beforeunload', confirmLeave);
    return () => window.removeEventListener('beforeunload', confirmLeave);
  }, [unsettled]);

  return (
    <>
      <Facts facts={facts} />
      {children}
      {!locked && (
        <>
          {/* disabled 로 두면 누른 뒤 포커스를 잃는다 */}
          <button
            type="button"
            className={`${primaryButton} aria-disabled:opacity-60`}
            aria-disabled={busy || !ready}
            onClick={() => ready && onConfirm()}
          >
            {busy ? `${action}하는 중` : action}
          </button>
          <button
            type="button"
            className={`${button} aria-disabled:opacity-60`}
            aria-disabled={busy}
            onClick={() => !busy && onBack()}
          >
            고치기
          </button>
        </>
      )}
    </>
  );
}
