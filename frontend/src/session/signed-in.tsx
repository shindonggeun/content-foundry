'use client';

import { useQueryClient } from '@tanstack/react-query';
import { createContext, useContext, useEffect, useState, type ReactNode } from 'react';
import { Header } from '@/components/header';
import { MfaGate } from '@/components/mfa-gate';
import { RecoveryCodes, RecoveryCodesLost } from '@/components/recovery-codes';
import { page } from '@/components/styles';
import { AnswersProvider } from '@/conversations/answers';
import { forgetDrafts } from '@/conversations/drafts';
import { ImportsProvider } from '@/files/imports';
import { repairPush } from '@/push/device';
import { useSession } from './auth-gate';

/** 방금 발급한 복구 코드. 'lost' 는 등록 확인의 응답을 잃어, 켜졌더라도 코드를 받지 못한 것이다. */
type Recovery = string[] | 'lost' | null;

const RecoveryContext = createContext<((recovery: Recovery) => void) | null>(null);

/** 복구 코드를 넘기면 보관했다고 누를 때까지 다른 화면 대신 보인다. */
export function useShowRecovery() {
  const show = useContext(RecoveryContext);
  if (!show) throw new Error('useShowRecovery 는 AuthGate 안에서만 쓴다');
  return show;
}

/**
 * 2단계 인증을 마치기 전에는 업무 화면을 그리지 않는다. 복구 코드를 등록 화면이 아니라 여기 두는 이유는, 등록이
 * 끝나면 대기가 풀려 등록 화면이 사라지고 메뉴를 눌러도 화면이 바뀌기 때문이다
 */
export function SignedIn({ children }: { children: ReactNode }) {
  const client = useQueryClient();
  const { user, mfa } = useSession();
  const [recovery, setRecovery] = useState<Recovery>(null);

  const [enrolled, setEnrolled] = useState(mfa.enrolled);

  useEffect(() => forgetDrafts(user.userId), [user.userId]);

  useEffect(() => {
    if (!mfa.pending) void repairPush(client);
  }, [client, mfa.pending]);

  // 다른 탭에서 2단계 인증을 껐으면 그 복구 코드는 못 쓴다. 등록 직후에는 새 세션이 코드보다 늦게 그려질 수 있어,
  // 꺼져 있는지가 아니라 꺼지는 순간을 본다
  if (enrolled !== mfa.enrolled) {
    setEnrolled(mfa.enrolled);
    if (!mfa.enrolled) setRecovery(null);
  }
  // 다른 탭에서 다시 로그인해 앞 세션이 끝났다. 코드를 확인하기 전인 새 세션에 복구 코드를 보이지 않는다
  if (recovery && mfa.pending && mfa.enrolled) setRecovery(null);

  const close = () => setRecovery(null);
  let screen = (
    <>
      <Header />
      <main className={page}>{children}</main>
    </>
  );
  if (Array.isArray(recovery)) screen = <RecoveryCodes codes={recovery} onDone={close} />;
  else if (recovery === 'lost' && mfa.enrolled) screen = <RecoveryCodesLost onDone={close} />;

  return (
    <RecoveryContext value={setRecovery}>
      {/* 복구 코드를 보는 동안에도 올리던 파일과 받던 답변은 이어진다 */}
      {mfa.pending ? (
        <MfaGate />
      ) : (
        <ImportsProvider>
          <AnswersProvider>{screen}</AnswersProvider>
        </ImportsProvider>
      )}
    </RecoveryContext>
  );
}
