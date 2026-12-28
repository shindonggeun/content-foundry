'use client';

import { useMutation, useQueryClient } from '@tanstack/react-query';
import Link from 'next/link';
import { useState } from 'react';
import { logout } from '@/api/client';
import { forgetDrafts } from '@/conversations/drafts';
import { forgetPush, PUSH_KEY } from '@/push/device';
import { useSession } from '@/session/auth-gate';
import { currentCsrfToken, reloadSession, replaceSession } from '@/session/session';
import { ErrorNotice } from './error-notice';
import { button } from './styles';

const navLink = 'inline-flex min-h-11 min-w-11 items-center justify-center px-2 underline';

export function Header() {
  const client = useQueryClient();
  const { user, mfa } = useSession();
  const [pushEnded, setPushEnded] = useState(false);
  const signOut = useMutation({
    mutationFn: async () => {
      if (await forgetPush(client, !mfa.pending)) setPushEnded(true);
      return logout(currentCsrfToken(client));
    },
    onSuccess: () => {
      replaceSession(client, null);
      forgetDrafts();
    },
    // 서버에서는 로그아웃됐을 수 있다. 세션을 다시 읽어 끝났으면 로그인 화면으로, 아니면 오류를 보여 준다
    onError: async (error) => {
      void client.invalidateQueries({ queryKey: PUSH_KEY });
      if (error.outcomeUnknown) await reloadSession(client);
      if (!currentCsrfToken(client)) forgetDrafts();
    },
  });

  return (
    <header className="border-b border-line bg-panel">
      <div className="mx-auto flex max-w-2xl flex-wrap items-center gap-x-4 gap-y-2 px-4 py-2">
        <div className="min-w-0 flex-1">
          {mfa.pending ? (
            <p className="flex min-h-11 items-center font-semibold">Content Foundry</p>
          ) : (
            <Link href="/channels" className="inline-flex min-h-11 items-center font-semibold">
              Content Foundry
            </Link>
          )}
          <p className="text-sm break-all text-muted">{user.loginId}</p>
        </div>
        {!mfa.pending && (
          <nav className="order-last flex w-full flex-wrap gap-1 sm:order-none sm:w-auto">
            <Link href="/channels" className={navLink}>
              채널
            </Link>
            <Link href="/files" className={navLink}>
              파일
            </Link>
            {user.admin && (
              <Link href="/connections" className={navLink}>
                연결
              </Link>
            )}
            <Link href="/notifications/settings" className={navLink}>
              알림
            </Link>
            <Link href="/security" className={navLink}>
              보안
            </Link>
          </nav>
        )}
        <button type="button" className={button} disabled={signOut.isPending} onClick={() => signOut.mutate()}>
          {signOut.isPending ? '로그아웃하는 중' : '로그아웃'}
        </button>
        {signOut.error && (
          <ErrorNotice error={signOut.error}>
            로그아웃하지 못했습니다. 다시 눌러 주세요.
            {pushEnded && ' 이 기기의 푸시는 꺼졌을 수 있습니다. 계속 쓰려면 알림 설정에서 확인하세요.'}
          </ErrorNotice>
        )}
      </div>
    </header>
  );
}
