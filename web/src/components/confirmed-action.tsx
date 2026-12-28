'use client';

import { useQueryClient } from '@tanstack/react-query';
import Link from 'next/link';
import { useEffect, useRef, useState, type ReactNode } from 'react';
import { verifyMfa, type ApiError, type Session } from '@/api/client';
import { useSession } from '@/session/auth-gate';
import { recheckSession, rotateSession } from '@/session/session';
import { ErrorNotice } from './error-notice';
import { SecretForm } from './secret-form';
import { button, primaryButton } from './styles';

type Props<T> = {
  /** 여는 버튼과 실행하는 버튼의 이름. */
  label: string;
  /** 누르면 무엇이 달라지는지. */
  children: ReactNode;
  /** 지금 할 수 없으면 버튼만 감춘다. 방금 실패한 이유는 남는다. */
  available?: boolean;
  send: (csrfToken: string) => Promise<T>;
  onSuccess: (result: T) => void;
  onError: (error: ApiError) => void;
  hint?: (error: ApiError) => ReactNode;
};

/**
 * 되돌리기 어려운 동작 하나를 확인받아 보낸다. 서버가 최근 2단계 인증이 없다고 거절하면(403 RECENT_MFA_REQUIRED,
 * 아무것도 바꾸지 않음) 그 자리에서 코드를 받아, 이미 확인받은 이 동작만 한 번 이어서 보낸다
 */
export function ConfirmedAction<T>({ label, children, available = true, send, onSuccess, onError, hint }: Props<T>) {
  const client = useQueryClient();
  const { csrfToken, mfa } = useSession();
  const [step, setStep] = useState<'closed' | 'confirm' | 'code'>('closed');
  const [pending, setPending] = useState(false);
  const [error, setError] = useState<ApiError | null>(null);
  const [verifyLost, setVerifyLost] = useState(false);
  const sending = useRef(false);
  const mounted = useRef(false);
  useEffect(() => {
    mounted.current = true;
    return () => void (mounted.current = false);
  }, []);

  async function run(token: string) {
    if (sending.current) return;
    sending.current = true;
    setPending(true);
    setError(null);
    setVerifyLost(false);
    try {
      const result = await send(token);
      setStep('closed');
      onSuccess(result);
    } catch (failure) {
      const reason = failure as ApiError;
      if (reason.code === 'RECENT_MFA_REQUIRED') {
        setStep('code');
        return;
      }
      setStep('confirm');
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
      setStep('confirm');
      setError(reason);
      setVerifyLost(true);
      return;
    }
    // 코드를 확인하는 사이 화면을 떠났으면 보내지 않는다. 쿠키가 바뀌어 이 렌더의 csrfToken 은 쓸 수 없다
    if (mounted.current) await run(verified.csrfToken);
  }

  const cancel = () => {
    setStep('closed');
    setError(null);
  };

  return (
    <div className="flex flex-col items-start gap-3">
      {available && step === 'closed' && (
        <button type="button" className={button} onClick={() => setStep('confirm')}>
          {label}
        </button>
      )}
      {available && step !== 'closed' && (
        <div role="group" aria-label={`${label} 확인`} className="flex w-full flex-col gap-3 rounded-lg border border-line p-4">
          {children}
          {step === 'confirm' && (
            <div className="flex flex-wrap gap-2">
              <button type="button" className={primaryButton} disabled={pending} onClick={() => void run(csrfToken)}>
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
          {verifyLost ? (
            <p>인증이 확인됐는지 알 수 없어 실행하지 않았습니다. 다시 누르세요.</p>
          ) : (
            <>
              {error.outcomeUnknown && <p>처리됐는지 알 수 없어 지금 상태를 다시 읽었습니다.</p>}
              {hint?.(error)}
            </>
          )}
        </ErrorNotice>
      )}
    </div>
  );
}
