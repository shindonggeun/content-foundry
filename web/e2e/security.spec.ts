import { randomUUID } from 'node:crypto';
import { createServer, type IncomingMessage, type Server, type ServerResponse } from 'node:http';
import { expect, test, type Page } from '@playwright/test';

// 2단계 인증 암호화 키와 ChatGPT 연결이 있는 API 를 흉내 낸다. 프록시와 쿠키, 브라우저는 실제다
test.use({ baseURL: 'http://127.0.0.1:3001' });

const SECRET = 'FAKEFAKEFAKEFAKEFAKEFAKEFAKEFAKE';
const RECOVERY_CODES = Array.from('abcdefghij', (letter) => `fake-code-aaaa-aaa${letter}`);
const AT = '2026-10-01T03:04:05Z';
const user = { userId: randomUUID(), loginId: 'fake-admin', admin: true };

type Opened = { cookie: string; csrfToken: string; pending: boolean; recent: boolean };
let server: Server;
let enrolled: boolean;
let opened: Opened | null;
let usedCodes: Set<string>;
let connected: boolean;
/** 해제 요청이 가져온 CSRF 토큰. */
let disconnects: unknown[];

test.beforeEach(async () => {
  enrolled = false;
  usedCodes = new Set();
  connected = true;
  disconnects = [];
  opened = null;
  server = createServer((req, res) => void answer(req, res).catch(() => res.destroy()));
  await new Promise<void>((resolve) => server.listen(18081, '127.0.0.1', resolve));
});
test.afterEach(async () => {
  server.closeAllConnections();
  await new Promise((resolve) => server.close(resolve));
});

const info = ({ csrfToken, pending, recent }: Opened) => ({
  user,
  csrfToken,
  expiresAt: new Date(Date.now() + 3_600_000).toISOString(),
  mfa: { enrolled, pending, verifiedAt: recent ? AT : null },
});
const connection = () => ({
  status: connected ? 'CONNECTED' : 'DISCONNECTED',
  connectedAt: AT,
  lastRefreshedAt: AT,
  scheduledUseConsentedAt: null,
  remoteRevocation: connected ? null : 'CONFIRMED',
});

async function answer(req: IncomingMessage, res: ServerResponse) {
  const chunks: Buffer[] = [];
  for await (const chunk of req) chunks.push(chunk);
  const body = chunks.length > 0 ? JSON.parse(Buffer.concat(chunks).toString()) : {};
  const json = (status: number, value: unknown) => res.writeHead(status, { 'Content-Type': 'application/json' }).end(JSON.stringify(value));
  const fail = (status: number, code: string, details: unknown[] = []) =>
    json(status, { code, message: `${code} 설명`, traceId: randomUUID(), details });
  /** 쿠키와 CSRF 토큰을 바꾼다. 앞의 쿠키는 이때부터 401 이다. */
  const open = (pending: boolean, recent: boolean) => {
    opened = { cookie: randomUUID(), csrfToken: randomUUID(), pending, recent };
    res.setHeader('Set-Cookie', `cf_session=${opened.cookie}; HttpOnly; SameSite=Lax; Path=/`);
    return info(opened);
  };

  const route = `${req.method} ${req.url!.replace('/api/v1/', '')}`;
  if (route === 'POST auth/login') return json(200, open(enrolled, false));
  if (!opened || req.headers.cookie !== `cf_session=${opened.cookie}`) return fail(401, 'AUTHENTICATION_REQUIRED');
  if (route === 'GET auth/session') return json(200, info(opened));
  if (opened.pending && !/^POST auth\/(logout|mfa\/(verify|totp|totp\/confirm))$/.test(route)) return fail(401, 'MFA_REQUIRED');
  if (req.method !== 'GET' && req.headers['x-csrf-token'] !== opened.csrfToken) return fail(403, 'CSRF_TOKEN_INVALID');

  const accepts = (code: string) => (/^00000\d$/.test(code) || RECOVERY_CODES.includes(code)) && !usedCodes.has(code) && Boolean(usedCodes.add(code));
  const wrongCode = () => fail(422, 'UNPROCESSABLE_REQUEST', [{ path: '/code', reason: '틀렸거나 이미 쓴 코드입니다' }]);
  switch (route) {
    case 'POST auth/logout':
      opened = null;
      return res.writeHead(204).end();
    case 'POST auth/mfa/totp':
      return json(200, { secret: SECRET, otpauthUri: `otpauth://totp/test:fake-admin?secret=${SECRET}` });
    case 'POST auth/mfa/totp/confirm':
      if (!accepts(body.code)) return wrongCode();
      enrolled = true;
      return json(200, { session: open(false, true), recoveryCodes: RECOVERY_CODES });
    case 'POST auth/mfa/verify':
      return accepts(body.code) ? json(200, open(false, true)) : wrongCode();
    case 'GET auth/sessions':
      return json(200, {
        items: [
          { sessionId: randomUUID(), createdAt: AT, expiresAt: AT, current: true, mfaVerified: enrolled, userAgent: 'x'.repeat(200), clientAddress: '2001:db8:1234:5678::/64' },
        ],
      });
    case 'GET channels':
      return json(200, { items: [], nextCursor: null });
    case 'GET provider-connections/chatgpt':
      return json(200, connection());
    case 'DELETE provider-connections/chatgpt':
      disconnects.push(req.headers['x-csrf-token']);
      if (!opened.recent) return fail(403, 'RECENT_MFA_REQUIRED');
      connected = false;
      return json(200, connection());
    default:
      return fail(404, 'RESOURCE_NOT_FOUND');
  }
}

async function expectFits(page: Page) {
  const [content, screen] = await page.evaluate(() => {
    const { scrollWidth, clientWidth } = document.documentElement;
    return [scrollWidth, clientWidth];
  });
  expect(content, page.url()).toBeLessThanOrEqual(screen);
}

async function logIn(page: Page) {
  await page.getByLabel('로그인 ID').fill('fake-admin');
  await page.getByLabel('비밀번호').fill('fake-password');
  await page.getByRole('button', { name: '로그인' }).click();
}

for (const width of [360, 1280]) {
  test.describe(`${width}px`, () => {
    test.use({ viewport: { width, height: 740 } });

    test('2단계 인증을 켜고 복구 코드를 보관한 뒤, 코드로 다시 로그인해 ChatGPT 를 해제한다', async ({ page }) => {
      const printed: string[] = [];
      page.on('console', (message) => printed.push(message.text()));

      await page.goto('/security');
      await logIn(page);
      await expect(page.getByText('꺼져 있습니다')).toBeVisible();
      await expect(page.getByText('x'.repeat(200))).toBeVisible();
      await expectFits(page);
      await page.getByRole('button', { name: '2단계 인증 켜기' }).click();
      await page.getByLabel('비밀번호').fill('fake-password');
      await page.getByRole('button', { name: '등록 시작' }).click();
      await expect(page.getByText('FAKE FAKE')).toBeVisible();
      await expectFits(page);
      await page.getByLabel('인증 앱의 6자리 코드').fill('000001');
      await page.getByRole('button', { name: '확인하고 켜기' }).click();

      await expect(page.getByText(RECOVERY_CODES[9])).toBeVisible();
      await expectFits(page);
      const reread = page.waitForResponse('**/api/v1/auth/session');
      await page.evaluate(() => window.dispatchEvent(new Event('visibilitychange')));
      await reread;
      await expect(page.getByText(RECOVERY_CODES[0])).toBeVisible();
      await page.getByRole('button', { name: '보관했습니다' }).click();
      await expect(page.getByText('켜져 있습니다')).toBeVisible();
      await expect(page.getByText(RECOVERY_CODES[0])).toHaveCount(0);

      await page.getByRole('button', { name: '로그아웃', exact: true }).click();
      await logIn(page);
      await expect(page.getByRole('heading', { name: '2단계 인증' })).toBeVisible();
      await expect(page.getByRole('navigation')).toHaveCount(0);
      await expectFits(page);
      // 한 번 쓴 코드는 받지 않는다
      await page.getByLabel('인증 코드').fill('000001');
      await page.getByRole('button', { name: '확인', exact: true }).click();
      await expect(page.locator('main [role=alert]')).toContainText('HTTP 422');
      await page.getByLabel('인증 코드').fill(RECOVERY_CODES[0]);
      await page.getByRole('button', { name: '확인', exact: true }).click();
      await expect(page.getByText('켜져 있습니다')).toBeVisible();

      // 10분이 지난 것으로 만든다
      opened!.recent = false;
      await page.getByRole('link', { name: '연결', exact: true }).click();
      await expect(page.getByText('연결됨')).toBeVisible();
      await page.getByRole('button', { name: 'ChatGPT 연결 해제' }).click();
      await expectFits(page);
      await page.getByRole('group').getByRole('button', { name: 'ChatGPT 연결 해제' }).click();
      await page.getByLabel('인증 코드').fill('000002');
      await expectFits(page);
      await page.getByRole('button', { name: '확인하고 ChatGPT 연결 해제' }).click();
      await expect(page.getByText('연결을 해제했습니다')).toBeVisible();
      await expectFits(page);
      expect(disconnects).toHaveLength(2);
      expect(new Set(disconnects).size).toBe(2);

      const stored = await page.evaluate(() => JSON.stringify([{ ...localStorage }, { ...sessionStorage }]));
      expect(stored).toBe('[{},{}]');
      for (const secret of [SECRET, ...RECOVERY_CODES, opened!.csrfToken, opened!.cookie]) {
        // 실패 메시지에 값이 찍히지 않게 참·거짓만 비교한다
        expect([page.url(), ...printed].some((text) => text.includes(secret))).toBe(false);
      }
    });
  });
}
