'use client';

import { useQuery, useQueryClient } from '@tanstack/react-query';
import { createContext, useContext, useEffect, type ReactNode } from 'react';
import type { Session } from '@/api/client';
import { ErrorNotice } from '@/components/error-notice';
import { Header } from '@/components/header';
import { LoginForm } from '@/components/login-form';
import { button, page } from '@/components/styles';
import { ImportsProvider } from '@/files/imports';
import { dropUserData, sessionQuery } from './session';

const SessionContext = createContext<Session | null>(null);

export function useSession(): Session {
  const session = useContext(SessionContext);
  if (!session) throw new Error('useSession 은 AuthGate 안에서만 쓴다');
  return session;
}

/** 세션이 있을 때만 화면을 그린다. 주소를 바꾸지 않으므로 로그인하면 보던 화면으로 돌아온다. */
export function AuthGate({ children }: { children: ReactNode }) {
  const client = useQueryClient();
  const { data: session, error, refetch } = useQuery(sessionQuery);
  const userId = session && session !== 'expired' ? session.user.userId : null;

  // 로그아웃, 만료, 다른 사용자로 바뀐 뒤 앞 사용자의 화면이 사라지면 그 캐시도 지운다
  useEffect(() => dropUserData(client), [client, userId]);

  if (session === undefined) {
    return (
      <main className={page}>
        {error ? (
          <ErrorNotice error={error}>
            <button type="button" className={button} onClick={() => void refetch()}>
              다시 시도
            </button>
          </ErrorNotice>
        ) : (
          <p role="status">로그인 상태를 확인하고 있습니다</p>
        )}
      </main>
    );
  }
  if (session === null || session === 'expired') return <LoginForm expired={session === 'expired'} />;

  // key 가 없으면 다른 사용자로 바뀌어도 앞 사용자가 입력하던 내용이 남는다
  return (
    <SessionContext key={userId} value={session}>
      <Header />
      <main className={page}>
        <ImportsProvider>{children}</ImportsProvider>
      </main>
    </SessionContext>
  );
}
