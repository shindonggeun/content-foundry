// @vitest-environment node
import { NextRequest } from 'next/server';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { proxy } from '@/proxy';
import { parseAllowedHosts, parseApiOrigin } from '@/server/upstream';

const send = (path: string, headers: Record<string, string> = { host: '127.0.0.1:3000' }) =>
  proxy(new NextRequest(`http://127.0.0.1:3000${path}`, { headers }));
const rewriteOf = (path: string) => send(path).headers.get('x-middleware-rewrite');

describe('Host 검사', () => {
  it.each(['127.0.0.1', '127.0.0.1:3000', 'localhost:3000', 'LocalHost'])('%s 는 받는다', (host) => {
    expect(send('/', { host }).status).toBe(200);
  });

  it.each([
    'attacker.example:3000',
    '127.0.0.1.attacker.example',
    'localhost.attacker.example',
    'localhost.',
    '0.0.0.0',
    '[::1]',
    '[::1]:3000',
    '',
  ])('"%s" 는 화면, API, 정적 파일 모두 400 이다', (host) => {
    for (const path of ['/', '/api/v1/channels', '/_next/static/chunks/a.js']) {
      expect(send(path, { host }).status).toBe(400);
    }
  });

  it('Host 가 없거나 X-Forwarded-Host 만 맞으면 400 이다', () => {
    expect(send('/', {}).status).toBe(400);
    expect(send('/', { host: 'attacker.example', 'x-forwarded-host': 'localhost' }).status).toBe(400);
  });
});

describe('API 전달', () => {
  it('/api/v1/ 은 경로와 쿼리를 그대로 넘긴다', () => {
    expect(rewriteOf('/api/v1/channels/a%2Fb?cursor=a%2Bb%2F%3D&limit=5')).toBe(
      'http://127.0.0.1:18080/api/v1/channels/a%2Fb?cursor=a%2Bb%2F%3D&limit=5',
    );
  });

  it.each(['/actuator/health', '/api/v1/../../actuator/health', '/api/v2/channels', '/api/v1x', '/api/v1', '/channels'])(
    '%s 는 넘기지 않는다',
    (path) => expect(rewriteOf(path)).toBeNull(),
  );
});

describe('환경변수', () => {
  afterEach(() => vi.unstubAllEnvs());

  it('맞는 값을 읽는다', () => {
    expect([...parseAllowedHosts(' Admin.example , localhost')]).toEqual(['admin.example', 'localhost']);
    expect(parseApiOrigin('https://api.internal:8443/')).toBe('https://api.internal:8443');
  });

  it.each(['', 'localhost,', 'localhost:3000', 'http://localhost', '*', '*.example.com'])(
    'WEB_ALLOWED_HOSTS "%s" 는 오류다',
    (value) => expect(() => parseAllowedHosts(value)).toThrow('WEB_ALLOWED_HOSTS'),
  );

  it.each(['', '127.0.0.1:18080', 'ftp://api', 'http://api/v1', 'http://api?a=1', 'http://api#a', 'http://user:secret@api'])(
    'API_ORIGIN "%s" 는 오류이고 값을 적지 않는다',
    (value) => expect(() => parseApiOrigin(value)).toThrow(/^API_ORIGIN 은 http\(s\):\/\/host\[:port\] 모양이어야 합니다$/),
  );

  it('잘못된 설정으로는 proxy 를 불러오지 못한다', async () => {
    vi.resetModules();
    vi.stubEnv('WEB_ALLOWED_HOSTS', '*');
    await expect(import('@/proxy')).rejects.toThrow('WEB_ALLOWED_HOSTS');
  });
});
