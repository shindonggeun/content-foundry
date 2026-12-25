import { NextResponse, type NextRequest } from 'next/server';

export function parseAllowedHosts(value = '127.0.0.1,localhost'): Set<string> {
  const names = value.split(',').map((name) => name.trim().toLowerCase());
  // 포트·스킴·* 가 든 이름은 어떤 Host 와도 맞지 않는다. 조용히 넘기면 왜 막히는지 알 수 없다
  const invalid = names.find((name) => !/^[a-z0-9-]+(\.[a-z0-9-]+)*$/.test(name));
  if (invalid !== undefined) {
    throw new Error(`WEB_ALLOWED_HOSTS 에는 포트 없는 Host 이름을 쉼표로 나눠 적습니다: "${invalid}"`);
  }
  return new Set(names);
}

export function parseApiOrigin(value = 'http://127.0.0.1:18080'): string {
  const url = URL.canParse(value) ? new URL(value) : null;
  // 경로·쿼리·사용자정보가 있으면 href 가 origin 보다 길다
  if (!url || !/^https?:$/.test(url.protocol) || url.href !== `${url.origin}/`) {
    // 사용자정보가 들어 있을 수 있어 받은 값은 적지 않는다
    throw new Error('API_ORIGIN 은 http(s)://host[:port] 모양이어야 합니다');
  }
  return url.origin;
}

const allowedHosts = parseAllowedHosts(process.env.WEB_ALLOWED_HOSTS);
const apiOrigin = parseApiOrigin(process.env.API_ORIGIN);

/**
 * 허용한 Host 이름만 받고 `/api/v1/` 을 API 로 넘긴다. 127.0.0.1 에만 열어도 다른 사이트가 자기 도메인을
 * 127.0.0.1 로 바꿔 브라우저로 부를 수 있다(DNS rebinding, ADR-030). matcher 가 없어 정적 파일도 검사한다.
 */
export function proxy(request: NextRequest) {
  // nextUrl 의 host 는 서버를 띄운 이름이라 언제나 통과한다
  const host = request.headers.get('host')?.replace(/:\d+$/, '').toLowerCase();
  if (!host || !allowedHosts.has(host)) {
    return new NextResponse('허용하지 않은 Host 입니다\n', {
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
