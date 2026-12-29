import { NextResponse, type NextRequest } from 'next/server';
import { apiOrigin, HOST_REJECTED, isAllowedHost } from './server/upstream';

/**
 * 허용한 Host 이름만 받고 `/api/v1/` 을 API 로 넘긴다. 127.0.0.1 에만 열어도 다른 사이트가 자기 도메인을
 * 127.0.0.1 로 바꿔 브라우저로 부를 수 있다(DNS rebinding, ADR-030). 정적 파일도 검사한다.
 */
export function proxy(request: NextRequest) {
  // nextUrl 의 host 는 서버를 띄운 이름이라 언제나 통과한다
  if (!isAllowedHost(request.headers.get('host'))) {
    return new NextResponse(HOST_REJECTED, {
      status: 400,
      headers: { 'Content-Type': 'text/plain; charset=utf-8' },
    });
  }

  const { pathname, search } = request.nextUrl;
  if (!pathname.startsWith('/api/v1/')) return NextResponse.next();
  const target = new URL(apiOrigin);
  target.pathname = pathname;
  target.search = search;
  return NextResponse.rewrite(target);
}

// 이 함수를 지나는 본문은 10MB 에서 잘린다. 파일 바이트와 확정만 빼고, Host 검사와 전달은 src/server/relay.ts 가 한다
export const config = {
  matcher: '/((?!api/v1/assets/[0-9a-fA-F-]{36}/(?:content|complete)$).*)',
};
