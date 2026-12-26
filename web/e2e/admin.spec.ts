import { randomUUID } from 'node:crypto';
import { get } from 'node:http';
import { expect, test, type Page, type Route } from '@playwright/test';

const loginId = required('E2E_LOGIN_ID');
const password = required('E2E_PASSWORD');
const CHANNELS = '**/api/v1/channels';

function required(name: string): string {
  const value = process.env[name];
  if (!value) throw new Error(`${name} 환경변수가 필요합니다`);
  return value;
}

/** 목록은 slug 순이다. 나중에 만들수록 앞에 오게 해, 여러 번 돌려도 새 채널이 첫 쪽에 있다. */
const newSlug = () => `0-${1e13 - Date.now()}-${randomUUID().slice(0, 8)}`;

const loginHeading = (page: Page) => page.getByRole('heading', { name: /로그인/ });
const channelNamed = (page: Page, slug: string) => page.getByText(slug, { exact: true });
const notice = (page: Page) => page.locator('main [role=alert]');

async function logIn(page: Page, path = '/channels') {
  await page.goto(path);
  await page.getByLabel('로그인 ID').fill(loginId);
  await page.getByLabel('비밀번호').fill(password);
  await page.getByRole('button', { name: '로그인' }).click();
  await expect(page.getByRole('button', { name: '로그아웃' })).toBeVisible();
}

async function submitChannel(page: Page, slug: string) {
  await page.getByLabel('slug').fill(slug);
  await page.getByRole('button', { name: '등록' }).click();
}

async function createChannel(page: Page, slug: string) {
  await page.goto('/channels/new');
  await submitChannel(page, slug);
  await expect(channelNamed(page, slug)).toHaveCount(1);
}

test('로그인하고 채널을 하나 등록한 뒤 로그아웃한다', async ({ page }) => {
  const requests: string[] = [];
  page.on('request', (request) => requests.push(`${request.method()} ${new URL(request.url()).pathname}`));

  await page.goto('/');
  await expect(loginHeading(page)).toBeVisible();
  expect(requests).toContain('GET /api/v1/auth/session');
  expect(requests.filter((request) => request.endsWith('/api/v1/channels'))).toEqual([]);

  await logIn(page, '/');
  await expect(page).toHaveURL('/channels');
  await page.getByRole('link', { name: '채널 등록' }).click();
  const slug = newSlug();
  await page.getByLabel('slug').fill(slug);
  await page.getByRole('button', { name: '등록' }).dblclick();
  await expect(page).toHaveURL('/channels');
  await expect(channelNamed(page, slug)).toHaveCount(1);
  expect(requests.filter((request) => request === 'POST /api/v1/channels')).toHaveLength(1);

  await page.getByRole('button', { name: '로그아웃' }).click();
  await expect(loginHeading(page)).toBeVisible();
  await page.goBack();
  await expect(loginHeading(page)).toBeVisible();
  await expect(channelNamed(page, slug)).toHaveCount(0);
});

test('서버에서 세션이 끝나면 다음 요청에서 채널을 지우고 로그인 화면을 보인다', async ({ page }) => {
  await logIn(page);
  const slug = newSlug();
  await createChannel(page, slug);

  const { csrfToken } = await (await page.request.get('/api/v1/auth/session')).json();
  const logout = await page.request.post('/api/v1/auth/logout', { headers: { 'X-CSRF-Token': csrfToken } });
  expect(logout.status()).toBe(204);
  await expect(channelNamed(page, slug)).toHaveCount(1);

  await page.evaluate(() => window.dispatchEvent(new Event('visibilitychange')));
  await expect(page.getByText('세션이 끝났습니다. 다시 로그인하세요')).toBeVisible();
  await expect(channelNamed(page, slug)).toHaveCount(0);
});

test.describe('등록 응답을 잃음', () => {
  /** 첫 등록만 서버에 보내고 응답을 버린다. */
  async function loseFirstResponse(page: Page) {
    let lost = false;
    await page.route(CHANNELS, async (route: Route) => {
      if (route.request().method() !== 'POST' || lost) return route.continue();
      lost = true;
      expect((await route.fetch()).status()).toBe(201);
      return route.abort();
    });
  }

  test('그대로 다시 누르면 채널이 하나만 생긴다', async ({ page }) => {
    await logIn(page, '/channels/new');
    await loseFirstResponse(page);
    const slug = newSlug();
    await submitChannel(page, slug);
    await expect(notice(page)).toContainText('등록됐을 수 있습니다');

    await page.getByRole('button', { name: '등록' }).click();
    await expect(page).toHaveURL('/channels');
    await expect(channelNamed(page, slug)).toHaveCount(1);
  });

  test('고쳐서 보내면 앞 요청이 처리됐다고 알린다', async ({ page }) => {
    await logIn(page, '/channels/new');
    await loseFirstResponse(page);
    const slug = newSlug();
    await submitChannel(page, slug);
    await expect(notice(page)).toContainText('등록됐을 수 있습니다');

    await submitChannel(page, `${slug}-2`);
    await expect(notice(page)).toContainText('HTTP 409 · IDEMPOTENCY_CONFLICT');
    await page.getByRole('link', { name: '목록을 확인하세요' }).click();
    await expect(channelNamed(page, slug)).toHaveCount(1);
    await expect(channelNamed(page, `${slug}-2`)).toHaveCount(0);
  });
});

test('이미 쓰는 slug 의 이유와 traceId 를 보이고, 모든 화면이 360px 안에 들어간다', async ({ page }) => {
  const expectFits = async () => {
    const [content, screen] = await page.evaluate(() => {
      const { scrollWidth, clientWidth } = document.documentElement;
      return [scrollWidth, clientWidth];
    });
    expect(content, page.url()).toBeLessThanOrEqual(screen);
  };
  await page.goto('/channels');
  await expect(loginHeading(page)).toBeVisible();
  await expectFits();

  await logIn(page);
  const slug = newSlug().padEnd(80, 'x');
  await createChannel(page, slug);
  await expectFits();

  await page.goto('/channels/new');
  await submitChannel(page, slug);
  await expect(notice(page)).toContainText('HTTP 422 · UNPROCESSABLE_REQUEST');
  await expect(notice(page)).toContainText(/traceId [0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}/);
  await expect(page.getByLabel('slug')).toHaveAttribute('aria-invalid', 'true');
  await expectFits();

  await page.goto('/files');
  await expect(page.getByRole('option', { name: slug })).toBeAttached();
  await page.getByLabel('파일', { exact: true }).setInputFiles({ name: `${'x'.repeat(120)}.mov`, mimeType: '', buffer: Buffer.from('a') });
  await expect(page.getByText(/받지 않는 형식입니다/)).toBeVisible();
  await expectFits();

  await page.goto(`/files/view?id=${randomUUID()}`);
  await expect(notice(page)).toContainText('HTTP 404 · RESOURCE_NOT_FOUND');
  await expectFits();
});

// CI 의 API 는 저장소가 꺼져 있다. 켜진 흐름은 files.spec.ts 가 본다
test('저장소가 꺼져 있으면 가져오기를 완료로 보이지 않고 안내한다', async ({ page }) => {
  await logIn(page);
  const slug = newSlug();
  await createChannel(page, slug);
  await page.goto('/files');
  await page.getByLabel('채널', { exact: true }).selectOption(slug);
  await page.getByLabel('파일', { exact: true }).setInputFiles({ name: 'a.png', mimeType: 'image/png', buffer: Buffer.from('a') });
  await page.getByLabel('출처 메모').fill('시험 파일');
  await page.getByRole('button', { name: '가져오기' }).click();
  await expect(notice(page)).toContainText('HTTP 503 · STORAGE_UNAVAILABLE');
  await expect(notice(page)).toContainText('저장소 설정을 확인하세요');
  await expect(page.getByText('가져왔습니다')).toHaveCount(0);
});

test('HTML, 브라우저 저장소, 콘솔에 세션 값을 남기지 않는다', async ({ page, context }) => {
  const printed: string[] = [];
  page.on('console', (message) => printed.push(message.text()));
  await logIn(page);
  await createChannel(page, newSlug());

  const { csrfToken } = await (await page.request.get('/api/v1/auth/session')).json();
  const cookie = (await context.cookies()).find(({ name }) => name === 'cf_session');
  expect(cookie?.httpOnly).toBe(true);

  const pages = await Promise.all(
    ['/', '/channels', '/channels/new', '/files', '/files/view'].map(async (path) => (await page.request.get(path)).text()),
  );
  const stored = await page.evaluate(() => JSON.stringify([{ ...localStorage }, { ...sessionStorage }]));
  expect(stored).toBe('[{},{}]');
  for (const secret of [csrfToken, cookie!.value, loginId, password]) {
    // 실패 메시지에 값이 찍히지 않게 참·거짓만 비교한다
    expect([...pages, ...printed].some((text) => text.includes(secret))).toBe(false);
  }
});

test('허용하지 않은 Host 는 화면, API, 정적 파일 모두 400 이다', async ({ request, baseURL }) => {
  const script = /\/_next\/static\/[^"]+\.js/.exec(await (await request.get('/channels')).text())?.[0];
  expect(script).toBeDefined();
  // fetch 와 브라우저는 Host 를 바꾸지 못한다
  const statusFor = (path: string, host: string) =>
    new Promise<number | undefined>((resolve, reject) => {
      get(new URL(path, baseURL), { headers: { Host: host } }, (response) => {
        response.resume();
        resolve(response.statusCode);
      }).on('error', reject);
    });
  const asset = `/api/v1/assets/${randomUUID()}`;
  for (const path of ['/', '/api/v1/auth/login', `${asset}/content`, `${asset}/complete`, '/manifest.webmanifest', script!]) {
    expect(await statusFor(path, 'attacker.example:3000'), path).toBe(400);
  }
  expect(await statusFor(script!, 'localhost:3000')).toBe(200);

  const { headers, status } = await request.get('/api/v1/auth/session').then((response) => ({
    headers: response.headers(),
    status: response.status(),
  }));
  expect(status).toBe(401);
  expect(headers['cache-control']).toContain('no-store');
  expect(headers['x-content-type-options']).toBe('nosniff');
});
