import type { Metadata, Viewport } from 'next';
import type { ReactNode } from 'react';
import { AuthGate } from '@/session/auth-gate';
import { Providers } from '@/session/providers';
import './globals.css';

// 요청마다 만드는 화면이 생기면 빌드가 실패한다. 서버가 그린 HTML 에 세션 값이 들어갈 수 없다
export const dynamic = 'error';

export const metadata: Metadata = {
  title: 'Content Foundry',
  appleWebApp: { capable: true, title: 'Content Foundry' },
};

export const viewport: Viewport = {
  themeColor: [
    { media: '(prefers-color-scheme: light)', color: '#ffffff' },
    { media: '(prefers-color-scheme: dark)', color: '#1c1e22' },
  ],
};

export default function RootLayout({ children }: { children: ReactNode }) {
  return (
    <html lang="ko">
      <body>
        <Providers>
          <AuthGate>{children}</AuthGate>
        </Providers>
      </body>
    </html>
  );
}
