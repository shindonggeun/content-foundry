import { randomUUID } from 'node:crypto';
import { createServer, type IncomingMessage, type Server, type ServerResponse } from 'node:http';
import { expect, test, type Page } from '@playwright/test';
import { expectNoOverflow, notice } from './support';

// 2단계 인증 암호화 키와 ChatGPT 연결이 있는 API 를 흉내 낸다. 프록시와 쿠키, 브라우저는 실제다
test.use({ baseURL: 'http://127.0.0.1:3001' });

const SECRET = 'FAKEFAKEFAKEFAKEFAKEFAKEFAKEFAKE';
const RECOVERY_CODES = Array.from('abcdefghij', (letter) => `fake-code-aaaa-aaa${letter}`);
const AT = '2026-10-01T03:04:05Z';
const CALLBACK = 'http://127.0.0.1:1455/auth/callback';
const user = { userId: randomUUID(), loginId: 'fake-admin', admin: true };

type Opened = { cookie: string; csrfToken: string; pending: boolean; recent: boolean };
let server: Server;
let enrolled: boolean;
let opened: Opened | null;
let usedCodes: Set<string>;
let connected: boolean;
let passwordAttempts: number;
let limited: boolean;
const replacement = '가'.repeat(24); // UTF-8 72바이트
/** 시작한 로그인의 state. 주소를 받아 마치면 지운다. */
let signingIn: string | null;
/** 해제 요청이 가져온 CSRF 토큰. */
let disconnects: unknown[];

/** 가짜 로그인 페이지. 허용하면 OpenAI 처럼 1455 로 보내고, 거기에는 아무것도 없다. */
const LOGIN_PAGE = 'http://127.0.0.1:18082';
let loginPage: Server;

test.beforeEach(async () => {
  enrolled = false;
  usedCodes = new Set();
  passwordAttempts = 0;
  limited = false;
  connected = true;
  signingIn = null;
  disconnects = [];
  opened = null;
  server = createServer((req, res) => void answer(req, res).catch(() => res.destroy()));
  await new Promise<void>((resolve) => server.listen(18081, '127.0.0.1', resolve));
  loginPage = createServer((req, res) => {
    const { pathname, search } = new URL(req.url!, LOGIN_PAGE);
    if (pathname !== '/allow') return res.writeHead(200, { 'Content-Type': 'text/html' }).end(`<a href="/allow${search}">allow</a>`);
    return res.writeHead(302, { Location: `${CALLBACK}${search}&code=${'x'.repeat(300)}` }).end();
  });
  await new Promise<void>((resolve) => loginPage.listen(18082, '127.0.0.1', resolve));
});
test.afterEach(async () => {
  for (const each of [server, loginPage]) {
    each.closeAllConnections();
    await new Promise((resolve) => each.close(resolve));
  }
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
    case 'PUT auth/password':
      passwordAttempts++;
      if (limited) {
        res.setHeader('Retry-After', '60');
        return fail(429, 'TOO_MANY_ATTEMPTS');
      }
      if (body.currentPassword !== 'fake-password') {
        return fail(422, 'UNPROCESSABLE_REQUEST', [{ path: '/currentPassword', reason: '비밀번호가 올바르지 않습니다' }]);
      }
      if (body.newPassword !== replacement || Object.keys(body).length !== 2) return fail(400, 'VALIDATION_FAILED');
      if (enrolled && !opened.recent) return fail(403, 'RECENT_MFA_REQUIRED');
      return json(200, open(false, opened.recent));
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
    case 'POST provider-connections/chatgpt/sign-in':
      signingIn = randomUUID();
      return json(200, { signInUrl: `${LOGIN_PAGE}/?state=${signingIn}`, expiresAt: new Date(Date.now() + 300_000).toISOString() });
    case 'POST provider-connections/chatgpt/sign-in/complete':
      if (!signingIn) return fail(422, 'UNPROCESSABLE_REQUEST', [{ path: '/signIn', reason: '진행 중인 로그인이 없습니다' }]);
      if (!body.callbackUrl.startsWith(`${CALLBACK}?state=${signingIn}&code=`)) {
        return fail(422, 'UNPROCESSABLE_REQUEST', [{ path: '/callbackUrl', reason: '이 로그인의 주소가 아닙니다' }]);
      }
      signingIn = null;
      connected = true;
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

async function logIn(page: Page) {
  await page.getByLabel('로그인 ID').fill('fake-admin');
  await page.getByLabel('비밀번호').fill('fake-password');
  await page.getByRole('button', { name: '로그인' }).click();
}

function passwordForm(page: Page) {
  const current = page.getByLabel('지금 비밀번호', { exact: true });
  const next = page.getByLabel('새 비밀번호', { exact: true });
  const confirm = page.getByLabel('새 비밀번호 확인', { exact: true });
  const save = page.getByRole('button', { name: '비밀번호 변경 저장' });
  const fill = async (old: string, value: string, repeated = value) => {
    await current.fill(old);
    await next.fill(value);
    await confirm.fill(repeated);
  };
  return { current, next, confirm, save, fill };
}

for (const width of [360, 1280]) {
  test.describe(`${width}px`, () => {
    test.use({ viewport: { width, height: 740 } });

    test('비밀번호 규칙과 확인 입력을 검사하고 변경 뒤 새 세션으로 로그아웃한다', async ({ page }) => {
      const printed: string[] = [];
      page.on('console', (message) => printed.push(message.text()));
      page.on('request', (request) => printed.push(decodeURIComponent(request.url())));
      await page.goto('/security');
      await logIn(page);
      await page.getByRole('button', { name: '비밀번호 변경', exact: true }).click();
      await expect(page.getByText('비밀번호를 바꾸면 다른 기기는 모두 로그아웃됩니다.')).toBeVisible();
      const { current, next, confirm, save, fill } = passwordForm(page);
      for (const field of [current, next, confirm]) {
        await expect(field).toHaveAttribute('type', 'password');
        await expect(field).toHaveAttribute('autocomplete', field === current ? 'current-password' : 'new-password');
      }

      for (const invalid of ['a'.repeat(11), '가'.repeat(25)]) {
        await fill('fake-password', invalid);
        await confirm.press('Enter');
        await expect(next).toHaveAttribute('aria-invalid', 'true');
      }
      await fill('fake-password', replacement, '다른 값');
      await confirm.press('Enter');
      await expect(confirm).toHaveAttribute('aria-invalid', 'true');
      await expectNoOverflow(page);
      expect(passwordAttempts).toBe(0);

      await fill('wrong-password', replacement);
      await save.click();
      await expect(current).toHaveAccessibleDescription(/올바르지|틀렸|맞지/);
      await expect(current).toHaveValue('');
      await expect(next).toHaveValue('');
      await expect(confirm).toHaveValue('');
      limited = true;
      await fill('fake-password', replacement);
      await save.click();
      await expect(current).toHaveAccessibleDescription(/시도.*60초/);
      await expectNoOverflow(page);
      limited = false;

      await fill('fake-password', replacement);
      await save.click();
      await expect(page.getByText(/비밀번호를 변경했습니다/)).toBeVisible();
      expect(passwordAttempts).toBe(3);
      await expectNoOverflow(page);
      const stored = await page.evaluate(() => JSON.stringify([{ ...localStorage }, { ...sessionStorage }]));
      for (const secret of ['fake-password', 'wrong-password', replacement]) {
        expect([stored, page.url(), await page.content(), ...printed].some((text) => text.includes(secret))).toBe(false);
      }
      // 교체된 쿠키와 CSRF 토큰이 모두 맞아야 로그아웃할 수 있다.
      await page.getByRole('button', { name: '로그아웃', exact: true }).click();
      await expect(page.getByLabel('로그인 ID')).toBeVisible();
      expect(opened === null).toBe(true);
    });

    test('최근 인증이 필요하면 비밀번호를 지우고 인증 뒤에 직접 다시 제출한다', async ({ page }) => {
      enrolled = true;
      await page.goto('/security');
      await logIn(page);
      await page.getByLabel('인증 코드').fill('000001');
      await page.getByRole('button', { name: '확인', exact: true }).click();
      await page.getByRole('button', { name: '비밀번호 변경', exact: true }).click();
      opened!.recent = false;
      const { current, next, confirm, save, fill } = passwordForm(page);
      const submit = async () => {
        await fill('fake-password', replacement);
        await save.click();
      };
      await submit();
      await page.getByLabel('인증 코드').fill('000002');
      await expectNoOverflow(page);
      await page.getByRole('button', { name: '2단계 인증 확인' }).click();
      for (const field of [current, next, confirm]) await expect(field).toHaveValue('');
      expect(passwordAttempts).toBe(1);
      await submit();
      await expect(page.getByText(/비밀번호를 변경했습니다/)).toBeVisible();
      expect(passwordAttempts).toBe(2);
    });

    test('2단계 인증을 켜고 복구 코드를 보관한 뒤, 코드로 다시 로그인해 ChatGPT 를 해제한다', async ({ page }) => {
      const printed: string[] = [];
      page.on('console', (message) => printed.push(message.text()));

      await page.goto('/security');
      await logIn(page);
      await expect(page.getByText('꺼져 있습니다')).toBeVisible();
      await expect(page.getByText('x'.repeat(200))).toBeVisible();
      await expectNoOverflow(page);
      await page.getByRole('button', { name: '2단계 인증 켜기' }).click();
      await page.getByLabel('비밀번호').fill('fake-password');
      await page.getByRole('button', { name: '등록 시작' }).click();
      await expect(page.getByText('FAKE FAKE')).toBeVisible();
      await expectNoOverflow(page);
      await page.getByLabel('인증 앱의 6자리 코드').fill('000001');
      await page.getByRole('button', { name: '확인하고 켜기' }).click();

      await expect(page.getByText(RECOVERY_CODES[9])).toBeVisible();
      await expectNoOverflow(page);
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
      await expectNoOverflow(page);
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
      await expectNoOverflow(page);
      await page.getByRole('group', { name: / 확인$/ }).getByRole('button', { name: 'ChatGPT 연결 해제' }).click();
      await page.getByLabel('인증 코드').fill('000002');
      await expectNoOverflow(page);
      await page.getByRole('button', { name: '확인하고 ChatGPT 연결 해제' }).click();
      await expect(page.getByText('연결을 해제했습니다')).toBeVisible();
      await expectNoOverflow(page);
      expect(disconnects).toHaveLength(2);
      expect(new Set(disconnects).size).toBe(2);

      const stored = await page.evaluate(() => JSON.stringify([{ ...localStorage }, { ...sessionStorage }]));
      expect(stored).toBe('[{},{}]');
      for (const secret of [SECRET, ...RECOVERY_CODES, opened!.csrfToken, opened!.cookie]) {
        // 실패 메시지에 값이 찍히지 않게 참·거짓만 비교한다
        expect([page.url(), ...printed].some((text) => text.includes(secret))).toBe(false);
      }
    });

    test('로그인 페이지에 다녀와 주소를 붙여넣고 ChatGPT 연결을 마친다', async ({ page, context }) => {
      connected = false;
      const printed: string[] = [];
      page.on('console', (message) => printed.push(message.text()));
      await page.goto('/connections');
      await logIn(page);
      await page.getByRole('button', { name: 'ChatGPT 연결', exact: true }).click();
      await expect(page.getByText(/마지막 페이지는 열리지 않습니다/)).toBeVisible();
      await expect(page.getByRole('timer')).toContainText('남음');
      await expectNoOverflow(page);

      const failed = context.waitForEvent('requestfailed', (request) => request.url().startsWith(CALLBACK));
      const [tab] = await Promise.all([context.waitForEvent('page'), page.getByRole('link', { name: '로그인 페이지 열기' }).click()]);
      await tab.getByRole('link', { name: 'allow' }).click();
      const address = (await failed).url();
      const reread = page.waitForResponse('**/api/v1/provider-connections/chatgpt');
      await tab.close();
      await page.bringToFront();
      await page.evaluate(() => window.dispatchEvent(new Event('visibilitychange')));
      await reread;

      // 띄어쓰기 없는 긴 주소를 붙여넣고, 오류가 보일 때도 화면이 넓어지지 않는다
      const field = page.getByLabel('주소창에서 복사한 주소');
      await field.fill(`https://wrong.example/${'x'.repeat(500)}`);
      await expectNoOverflow(page);
      await page.getByRole('button', { name: '연결 마치기' }).click();
      await expect(notice(page)).toContainText('주소를 다시 붙여넣으세요');
      await expect(field).toHaveValue('');
      await expectNoOverflow(page);

      await field.fill(address);
      await page.getByRole('button', { name: '연결 마치기' }).click();
      await expect(page.getByText('연결됨', { exact: true })).toBeVisible();
      await expect(field).toHaveCount(0);
      await expectNoOverflow(page);

      const stored = await page.evaluate(() => JSON.stringify([{ ...localStorage }, { ...sessionStorage }]));
      expect(stored).toBe('[{},{}]');
      expect(new URL(page.url()).href).toBe('http://127.0.0.1:3001/connections');
      const state = new URL(address).searchParams.get('state')!;
      // 실패 메시지에 값이 찍히지 않게 참·거짓만 비교한다
      expect([await page.content(), ...printed].some((text) => text.includes(state))).toBe(false);
    });
  });
}
