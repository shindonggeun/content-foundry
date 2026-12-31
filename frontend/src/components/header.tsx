'use client';

import { useMutation, useQueryClient } from '@tanstack/react-query';
import Link from 'next/link';
import { usePathname } from 'next/navigation';
import { useState, type ReactNode } from 'react';
import { logout } from '@/api/client';
import { forgetDrafts } from '@/conversations/drafts';
import { forgetPush, PUSH_KEY } from '@/push/device';
import { useSession } from '@/session/auth-gate';
import { currentCsrfToken, reloadSession, replaceSession } from '@/session/session';
import { ErrorNotice } from './error-notice';
import { page } from './styles';

/** 폰에서는 메뉴가 위에, 넓은 화면에서는 왼쪽에 있다. */
export function Shell({ children }: { children: ReactNode }) {
  return (
    <div className="lg:grid lg:grid-cols-[15rem_minmax(0,1fr)]">
      <Header />
      <main className={page}>{children}</main>
    </div>
  );
}

function NavLink({ href, children }: { href: string; children: ReactNode }) {
  // 알림 주소는 /notifications/<id> 라 앞부분만 본다
  const root = `/${href.split('/')[1]}`;
  const path = usePathname() ?? '';
  // 콘텐츠, 소리, 대화는 채널에서 들어간다
  const inside = path === root || path.startsWith(`${root}/`) || (root === '/channels' && /^\/(contents|sounds|conversations)\//.test(path));
  return (
    <Link
      href={href}
      aria-current={inside ? 'page' : undefined}
      className="inline-flex min-h-11 min-w-11 items-center justify-center border-b-2 border-transparent px-1.5 text-sm font-medium text-muted hover:text-ink sm:px-3 sm:text-base aria-[current]:border-ink aria-[current]:text-ink lg:justify-start lg:rounded-lg lg:border-b-0 lg:aria-[current]:bg-surface lg:aria-[current]:font-semibold"
    >
      {children}
    </Link>
  );
}

function Header() {
  const client = useQueryClient();
  const { user, mfa } = useSession();
  const [pushEnded, setPushEnded] = useState(false);
  const signOut = useMutation({
    mutationFn: async () => {
      // 응답과 이은 조회를 모두 잃으면 로그아웃됐는지 알 수 없다. 먼저 지운다
      forgetDrafts();
      if (await forgetPush(client, !mfa.pending)) setPushEnded(true);
      return logout(currentCsrfToken(client));
    },
    onSuccess: () => replaceSession(client, null),
    // 서버에서는 로그아웃됐을 수 있다. 세션을 다시 읽어 끝났으면 로그인 화면으로, 아니면 오류를 보여 준다
    onError: (error) => {
      void client.invalidateQueries({ queryKey: PUSH_KEY });
      return error.outcomeUnknown ? reloadSession(client) : undefined;
    },
  });

  return (
    <header className="border-b border-line lg:sticky lg:top-0 lg:h-dvh lg:overflow-y-auto lg:border-r lg:border-b-0">
      <div className="mx-auto flex max-w-2xl flex-wrap items-center gap-x-4 px-4 pt-2 lg:h-full lg:flex-col lg:flex-nowrap lg:items-stretch lg:gap-y-6 lg:px-4 lg:py-6">
        <div className="min-w-0 flex-1 lg:flex-none lg:px-3">
          {mfa.pending ? (
            <p className="flex min-h-11 items-center text-lg font-bold tracking-tight">Content Foundry</p>
          ) : (
            <Link href="/channels" className="inline-flex min-h-11 items-center text-lg font-bold tracking-tight">
              Content Foundry
            </Link>
          )}
          <p className="hidden text-sm break-all text-muted sm:block">{user.loginId}</p>
        </div>
        {!mfa.pending && (
          <nav className="order-last -mx-1.5 flex w-[calc(100%+0.75rem)] flex-wrap sm:-mx-3 sm:w-[calc(100%+1.5rem)] lg:order-none lg:mx-0 lg:w-full lg:flex-col lg:gap-1">
            <NavLink href="/channels">채널</NavLink>
            <NavLink href="/ideas">아이디어</NavLink>
            <NavLink href="/scripts">대본 짜기</NavLink>
            <NavLink href="/files">파일</NavLink>
            {user.admin && (
              <>
                <NavLink href="/connections">연결</NavLink>
                <NavLink href="/quotas">한도</NavLink>
              </>
            )}
            <NavLink href="/notifications/settings">알림</NavLink>
            <NavLink href="/security">보안</NavLink>
          </nav>
        )}
        <button type="button" className="min-h-11 rounded-lg px-3 text-sm font-medium text-muted hover:bg-surface hover:text-ink disabled:opacity-50 lg:mt-auto lg:text-left" disabled={signOut.isPending} onClick={() => signOut.mutate()}>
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
