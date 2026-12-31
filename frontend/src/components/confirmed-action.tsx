'use client';

import { useQueryClient } from '@tanstack/react-query';
import Link from 'next/link';
import { useEffect, useRef, useState, type ReactNode } from 'react';
import { verifyMfa, type ApiError, type Session } from '@/api/client';
import { useSession } from '@/session/auth-gate';
import { recheckSession, rotateSession } from '@/session/session';
import { ErrorNotice } from './error-notice';
import { recoverFocus } from './focus';
import { SecretForm } from './secret-form';
import { button, primaryButton } from './styles';

type Props<T> = {
  /** 여는 버튼과 실행하는 버튼의 이름. */
  label: string;
  /** 이름만으로 대상을 구분할 수 없을 때 대상을 설명하는 요소의 id. */
  describedBy?: string;
  /** 누르면 무엇이 달라지는지. */
  children: ReactNode;
  /** 지금 할 수 없으면 버튼만 감춘다. 방금 실패한 이유는 남는다. */
  available?: boolean;
  /** 사람이 확인할 것이 아직 다 보이지 않았으면 false 다. 보내는 버튼만 막는다. */
  ready?: boolean;
  /** 사람이 확인하는 대상의 상태. 달라지면 앞에서 받은 확인을 쓰지 않는다. */
  target?: string;
  /** 재인증에 걸린 시간 동안 대상이 바뀌었는지 보내기 직전에 다시 읽는다. */
  readTarget?: () => Promise<string>;
  /** 재인증을 거치지 않아도 보내기 전에 readTarget 으로 확인한다. 화면이 대상의 변경을 바로 알 수 없을 때 쓴다. */
  alwaysRead?: boolean;
  /** 사람이 확인 단계를 열었다. */
  onOpen?: () => void;
  /** 사람이 보내지 않고 닫았다. */
  onCancel?: () => void;
  send: (csrfToken: string) => Promise<T>;
  onSuccess: (result: T) => void;
  onError: (error: ApiError) => void;
  hint?: (error: ApiError) => ReactNode;
  /** 보내는 중이거나 인증 코드를 기다린다. 그동안 바깥에서 대상을 고치지 못하게 할 때 쓴다. */
  onBusyChange?: (busy: boolean) => void;
};

/**
 * 되돌리기 어려운 동작 하나를 확인받아 보낸다. 서버가 최근 2단계 인증이 없다고 거절하면(403 RECENT_MFA_REQUIRED,
 * 아무것도 바꾸지 않음) 그 자리에서 코드를 받아, 이미 확인받은 이 동작만 한 번 이어서 보낸다
 */
export function ConfirmedAction<T>(props: Props<T>) {
  const { label, describedBy, children, available = true, ready = true, target = '', readTarget, alwaysRead, onOpen, onCancel, send, onSuccess, onError, hint, onBusyChange } = props;
  const client = useQueryClient();
  const { csrfToken, mfa } = useSession();
  const [opened, setOpened] = useState<{ step: 'confirm' | 'code'; target: string } | null>(null);
  const [pending, setPending] = useState(false);
  const [error, setError] = useState<ApiError | null>(null);
  /** 재인증은 했지만 이 동작을 보내지 않은 이유. */
  const [notSent, setNotSent] = useState<string | null>(null);
  const step = available && opened?.target === target ? opened.step : 'closed';

  const sending = useRef(false);
  const mounted = useRef(false);
  const root = useRef<HTMLDivElement>(null);
  const group = useRef<HTMLDivElement>(null);
  const opener = useRef<HTMLButtonElement>(null);
  useEffect(() => {
    // 처음 그릴 때는 초점을 옮기지 않는다
    if (mounted.current) recoverFocus(step === 'closed' ? (opener.current ?? root.current) : group.current, root.current);
  }, [step]);
  useEffect(() => {
    mounted.current = true;
    return () => void (mounted.current = false);
  }, []);

  const busy = pending || step === 'code';
  useEffect(() => onBusyChange?.(busy), [busy, onBusyChange]);

  function clear() {
    setError(null);
    setNotSent(null);
  }

  async function run(token: string, read = alwaysRead) {
    if (sending.current) return;
    sending.current = true;
    setPending(true);
    clear();
    try {
      if (read && !(await unchanged())) return;
      // 읽는 동안 화면을 떠났으면 보내지 않는다
      if (!mounted.current) return;
      const result = await send(token);
      setOpened(null);
      onSuccess(result);
    } catch (failure) {
      const reason = failure as ApiError;
      if (reason.code === 'RECENT_MFA_REQUIRED') {
        setOpened({ step: 'code', target });
        return;
      }
      setOpened({ step: 'confirm', target });
      setError(reason);
      onError(reason);
      await recheckSession(client, reason);
    } finally {
      sending.current = false;
      setPending(false);
    }
  }

  async function verifyAndRun(code: string) {
    let verified: Session;
    try {
      verified = await rotateSession(client, () => verifyMfa(code, csrfToken), (next) => next);
    } catch (failure) {
      const reason = failure as ApiError;
      if (!reason.outcomeUnknown) throw reason;
      return stop('인증이 확인됐는지 알 수 없어 실행하지 않았습니다. 다시 누르세요.', reason);
    }
    // 그사이 화면을 떠났으면 보내지 않는다. 쿠키가 바뀌어 이 렌더의 csrfToken 은 쓸 수 없다
    if ((await unchanged()) && mounted.current) await run(verified.csrfToken, false);
  }

  async function unchanged() {
    try {
      if (!readTarget || (await readTarget()) === target) return true;
      stop('그사이 상태가 바뀌어 실행하지 않았습니다. 지금 상태를 확인하고 다시 누르세요.');
    } catch (failure) {
      stop('지금 상태를 읽지 못해 실행하지 않았습니다. 다시 누르세요.', failure as ApiError);
    }
    return false;
  }

  function stop(reason: string, failure: ApiError | null = null) {
    setOpened({ step: 'confirm', target });
    setNotSent(reason);
    setError(failure);
  }

  const cancel = () => {
    setOpened(null);
    clear();
    onCancel?.();
  };

  return (
    <div ref={root} tabIndex={-1} className="flex flex-col items-start gap-3">
      {available && step === 'closed' && (
        <button
          ref={opener}
          type="button"
          className={button}
          aria-describedby={describedBy}
          onClick={() => {
            setOpened({ step: 'confirm', target });
            onOpen?.();
          }}
        >
          {label}
        </button>
      )}
      {step !== 'closed' && (
        <div
          ref={group}
          tabIndex={-1}
          role="group"
          aria-label={`${label} 확인`}
          aria-describedby={describedBy}
          className="flex w-full flex-col gap-3 rounded-lg border border-line p-4"
        >
          {children}
          {step === 'confirm' && (
            <div className="flex flex-wrap gap-2">
              {/* disabled 로 두면 누른 뒤 초점을 잃는다. 겹친 누름은 run 이 막는다 */}
              <button
                type="button"
                className={`${primaryButton} aria-disabled:opacity-60`}
                aria-disabled={pending || !ready}
                onClick={() => ready && void run(csrfToken)}
              >
                {pending ? '보내는 중' : label}
              </button>
              <button type="button" className={button} disabled={pending} onClick={cancel}>
                취소
              </button>
            </div>
          )}
          {step === 'code' && mfa.enrolled && (
            <>
              <p role="status">
                아직 바뀐 것이 없습니다. 최근 10분 안에 2단계 인증을 확인해야 합니다. 코드를 확인하면 이어서 실행합니다.
              </p>
              <SecretForm field="code" submitLabel={`확인하고 ${label}`} send={verifyAndRun} lostHint="" onCancel={cancel} />
            </>
          )}
          {step === 'code' && !mfa.enrolled && (
            <>
              <p role="status">아직 바뀐 것이 없습니다. 2단계 인증을 먼저 켜야 합니다.</p>
              <div className="flex flex-wrap gap-2">
                <Link href="/security" className={primaryButton}>
                  2단계 인증 켜기
                </Link>
                <button type="button" className={button} onClick={cancel}>
                  취소
                </button>
              </div>
            </>
          )}
        </div>
      )}
      {error && (
        <ErrorNotice error={error}>
          {notSent ? (
            <p>{notSent}</p>
          ) : (
            <>
              {error.outcomeUnknown && <p>처리됐는지 알 수 없습니다. 지금 상태를 확인하고 다시 누르세요.</p>}
              {hint?.(error)}
            </>
          )}
        </ErrorNotice>
      )}
      {!error && notSent && (
        <p role="alert" className="rounded-lg bg-danger-soft p-4">
          {notSent}
        </p>
      )}
    </div>
  );
}
