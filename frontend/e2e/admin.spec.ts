import { randomUUID } from 'node:crypto';
import { get } from 'node:http';
import { expect, test, type Page, type Route } from '@playwright/test';
import {
  channelNamed,
  createChannel,
  expectNoOverflow,
  logIn,
  loginHeading,
  loginId,
  newSlug,
  notice,
  openLoggedIn,
  password,
  submitChannel,
} from './support';

const CHANNELS = '**/api/v1/channels';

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
  await page.getByLabel('채널 이름').fill('오늘의 과학');
  await page.getByLabel('영문 주소 이름').fill(slug);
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
  const channelName = await createChannel(page, slug);

  const { csrfToken } = await (await page.request.get('/api/v1/auth/session')).json();
  const logout = await page.request.post('/api/v1/auth/logout', { headers: { 'X-CSRF-Token': csrfToken } });
  expect(logout.status()).toBe(204);
  await expect(channelNamed(page, channelName)).toHaveCount(1);

  await page.evaluate(() => window.dispatchEvent(new Event('visibilitychange')));
  await expect(page.getByText('세션이 끝났습니다. 다시 로그인하세요')).toBeVisible();
  await expect(channelNamed(page, channelName)).toHaveCount(0);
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
    await openLoggedIn(page, '/channels/new');
    await loseFirstResponse(page);
    const slug = newSlug();
    await submitChannel(page, slug);
    await expect(notice(page)).toContainText('등록됐을 수 있습니다');

    await page.getByRole('button', { name: '등록' }).click();
    await expect(page).toHaveURL('/channels');
    await expect(channelNamed(page, slug)).toHaveCount(1);
  });

  test('고쳐서 보내면 앞 요청이 처리됐다고 알린다', async ({ page }) => {
    await openLoggedIn(page, '/channels/new');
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

test('이미 쓰는 영문 주소 이름의 이유를 보이고 traceId 를 펼쳐 확인하며, 모든 화면이 360px 안에 들어간다', async ({ page }) => {
  const expectFits = () => expectNoOverflow(page);
  await page.goto('/channels');
  await expect(loginHeading(page)).toBeVisible();
  await expectFits();

  await logIn(page);
  const slug = newSlug().padEnd(80, 'x');
  const channelName = await createChannel(page, slug);
  await expectFits();

  await page.goto('/channels/new');
  await submitChannel(page, slug);
  await expect(notice(page).getByText('HTTP 422 · UNPROCESSABLE_REQUEST')).toBeHidden();
  await notice(page).getByText('오류 정보', { exact: true }).click();
  await expect(notice(page).getByText('HTTP 422 · UNPROCESSABLE_REQUEST')).toBeVisible();
  await expect(notice(page)).toContainText(/traceId [0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}/);
  await expect(page.getByLabel('영문 주소 이름')).toHaveAttribute('aria-invalid', 'true');
  await expect(page.getByLabel('영문 주소 이름')).toHaveAccessibleDescription(/이미 사용/);
  await expect(page.locator('main')).not.toContainText(/slug/i);
  await expectFits();

  await page.goto('/files');
  await expect(page.getByRole('option', { name: channelName, exact: true })).toBeAttached();
  await page.getByLabel('파일', { exact: true }).setInputFiles({ name: `${'x'.repeat(120)}.mov`, mimeType: '', buffer: Buffer.from('a') });
  await expect(page.getByText(/받지 않는 형식입니다/)).toBeVisible();
  await expectFits();

  await page.goto(`/files/view?id=${randomUUID()}`);
  await expect(notice(page)).toContainText('HTTP 404 · RESOURCE_NOT_FOUND');
  await expectFits();
});

test('새 채널의 파일 보관함은 비어 있고 용량이 0 이다', async ({ page }) => {
  const slug = newSlug();
  await openLoggedIn(page);
  const channelName = await createChannel(page, slug);
  await page.getByRole('link', { name: `${channelName} 파일 보관함` }).click();
  await expect(page.getByText('확정한 파일이 없습니다')).toBeVisible();
  await expect(page.getByText('전체 0개, 0B')).toBeVisible();
  await expectNoOverflow(page);
});

// CI 의 API 는 저장소가 꺼져 있다. 켜진 흐름은 files.spec.ts 가 본다
test('저장소가 꺼져 있으면 가져오기를 완료로 보이지 않고 안내한다', async ({ page }) => {
  await openLoggedIn(page);
  const slug = newSlug();
  const channelName = await createChannel(page, slug);
  await page.goto('/files');
  await page.getByLabel('채널', { exact: true }).selectOption({ label: channelName });
  await page.getByLabel('파일', { exact: true }).setInputFiles({ name: 'a.png', mimeType: 'image/png', buffer: Buffer.from('a') });
  await page.getByLabel('출처 메모').fill('시험 파일');
  await page.getByRole('button', { name: '가져오기' }).click();
  await expect(notice(page)).toContainText('HTTP 503 · STORAGE_UNAVAILABLE');
  await expect(notice(page)).toContainText('저장소 설정을 확인하세요');
  await expect(page.getByText('가져왔습니다')).toHaveCount(0);
});

// CI 의 API 에는 2단계 인증 암호화 키와 ChatGPT 연결이 없다. 켜고 해제하는 흐름은 security.spec.ts 가 본다
test('다른 기기를 로그아웃하면 그 기기는 끝나고 이 기기는 남는다', async ({ page, browser, baseURL }) => {
  // 실패한 앞 실행의 세션과 섞이지 않게 이 실행만의 이름을 쓴다
  const userAgent = `e2e-other-${randomUUID()}`;
  const other = await browser.newContext({ baseURL, userAgent });
  try {
    const otherPage = await other.newPage();
    await logIn(otherPage);
    await logIn(page);
    await page.goto('/security');
    const device = page.getByRole('listitem').filter({ hasText: userAgent });
    await device.getByRole('button', { name: /로그아웃$/ }).click();
    await device.getByRole('group').getByRole('button', { name: /로그아웃$/ }).click();
    await expect(device).toHaveCount(0);
    await expect(page.getByText('지금 이 기기', { exact: true })).toBeVisible();
    expect((await otherPage.request.get('/api/v1/auth/session')).status()).toBe(401);
    expect((await page.request.get('/api/v1/auth/session')).status()).toBe(200);
  } finally {
    await other.close();
  }
});

test('연결한 적이 없으면 로그인할 수 있고 서버 명령은 접어 두며, 보안과 연결 화면이 360px 안에 들어간다', async ({ page }) => {
  await openLoggedIn(page, '/connections');
  await expect(page.getByText('연결한 적이 없습니다')).toBeVisible();
  // 실제 API 는 OpenAI 에 묻는다. 여기서는 로그인을 시작하지 않는다
  await expect(page.getByRole('button', { name: 'ChatGPT 연결', exact: true })).toBeVisible();
  const command = page.getByText(/chatgpt login --login-id/);
  await expect(command).toBeHidden();
  await page.getByText('이 화면에서 안 되면 서버에서 로그인하기').click();
  await expect(command).toBeVisible();
  const overflow = () => page.evaluate(() => document.documentElement.scrollWidth - document.documentElement.clientWidth);
  expect(await overflow()).toBeLessThanOrEqual(0);

  await page.getByRole('link', { name: '보안', exact: true }).click();
  await expect(page.getByText('지금 이 기기', { exact: true })).toBeVisible();
  expect(await overflow()).toBeLessThanOrEqual(0);
  await page.getByRole('button', { name: '2단계 인증 켜기' }).click();
  await page.getByLabel('비밀번호').fill(password);
  await page.getByRole('button', { name: '등록 시작' }).click();
  await expect(notice(page)).toContainText('HTTP 409 · MFA_STATE_CONFLICT');
  expect(await overflow()).toBeLessThanOrEqual(0);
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
    ['/', '/channels', '/channels/new', '/files', '/files/view', '/security', '/connections'].map(async (path) => (await page.request.get(path)).text()),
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

test('채널이 없는 일반 사용자는 등록 대신 접근 요청 방법을 본다', async ({ page }) => {
  await page.route('**/api/v1/auth/session', route => route.fulfill({ json: {
    user: { userId: randomUUID(), loginId: 'viewer', admin: false },
    mfa: { enrolled: false, pending: false }, csrfToken: 'a'.repeat(64),
    expiresAt: new Date(Date.now() + 3600000).toISOString(),
  } }));
  await page.route(CHANNELS, route => route.fulfill({ json: { items: [], nextCursor: null } }));
  await page.goto('/');
  await expect(page.getByText(/관리자에게 작업할 채널에 초대/)).toBeVisible();
  await expect(page.getByRole('link', { name: '채널 등록' })).toHaveCount(0);
  await expectNoOverflow(page);
});

for (const width of [360, 1280]) {
  test(`동명 채널을 구분해 한 곳만 이름을 바꾸고 긴 이름을 표시한다 (${width}px)`, async ({ page }) => {
    await page.setViewportSize({ width, height: 800 });
    const csrfToken = await mockOwner(page);
    const items = ['it-shorts', 'science'].map((slug) => ({
      channelId: randomUUID(), name: '오늘의 과학', slug, locale: 'ko-KR', zoneId: 'Asia/Seoul',
      createdAt: '2026-10-01T03:04:05Z',
    }));
    await page.route(CHANNELS, route => route.fulfill({ json: { items, nextCursor: null } }));
    await page.route(`${CHANNELS}/*/contents*`, route => route.fulfill({ json: { items: [], nextCursor: null } }));
    const name = '가'.repeat(100);
    await page.route(`${CHANNELS}/${items[0].channelId}`, route => {
      expect(route.request().method()).toBe('PATCH');
      expect(route.request().headers()['x-csrf-token']).toBe(csrfToken);
      expect(route.request().postDataJSON()).toEqual({ name });
      items[0].name = name;
      return route.fulfill({ json: items[0] });
    });
    await page.goto('/files');
    const picker = page.getByLabel('채널', { exact: true });
    for (const item of items) {
      await expect(picker.getByRole('option', { name: new RegExp(item.slug) })).toHaveAttribute('value', item.channelId);
    }
    await expectNoOverflow(page);
    await page.goto('/channels');
    const card = page.getByRole('listitem').filter({ hasText: 'it-shorts' });
    await expect(card.getByRole('link', { name: /it-shorts.*콘텐츠/ })).toBeVisible();
    await card.getByRole('button', { name: /이름 바꾸기/ }).click();
    await card.getByLabel('채널 이름', { exact: true }).fill(name.normalize('NFD'));
    await card.getByRole('button', { name: '이름 저장' }).click();
    await expect(card.getByText(name, { exact: true })).toBeVisible();
    await expect(page.getByRole('listitem').filter({ hasText: 'science' })).toContainText('오늘의 과학');
    await expectNoOverflow(page);
    await card.getByRole('link', { name: `${name} 콘텐츠` }).click();
    await expect(page.getByRole('heading', { level: 1 })).toContainText(name);
    await expectNoOverflow(page);
  });
}

async function mockOwner(page: Page) {
  const csrfToken = 'a'.repeat(64);
  const user = { userId: randomUUID(), loginId: 'owner', admin: true };
  await page.route('**/api/v1/auth/session', route => route.fulfill({ json: {
    user, csrfToken, mfa: { enrolled: false, pending: false },
    expiresAt: new Date(Date.now() + 3600000).toISOString(),
  } }));
  return csrfToken;
}

test('채널 등록에서 영문 주소 이름의 형식과 중복 이유를 해당 입력에 연결한다', async ({ page }) => {
  await mockOwner(page);
  await page.route(CHANNELS, route => {
    expect(route.request().postDataJSON()).toMatchObject({ name: '오늘의 과학', slug: 'it-shorts' });
    return route.fulfill({ status: 422, json: {
      code: 'UNPROCESSABLE_REQUEST', message: '입력값을 확인하세요', traceId: randomUUID(),
      details: [{ path: '/slug', reason: '이미 쓰는 slug 입니다' }],
    } });
  });
  await page.goto('/channels/new');
  await page.getByLabel('채널 이름').fill('오늘의 과학'.normalize('NFD'));
  const address = page.getByLabel('영문 주소 이름');
  const submit = page.getByRole('button', { name: '등록', exact: true });
  await address.fill('IT--shorts');
  await submit.click();
  await expect(address).toHaveAttribute('aria-invalid', 'true');
  await expect(address).toHaveAccessibleDescription(/영문 소문자/);
  await address.fill('it-shorts');
  await submit.click();
  await expect(address).toHaveAccessibleDescription(/이미 사용/);
  await expect(page.locator('main')).not.toContainText(/slug/i);
  expect(await page.locator('main').ariaSnapshot()).not.toMatch(/slug/i);
  await expectNoOverflow(page);
});

test('채널 이름 변경 권한이 없으면 원래 이름과 수정 중인 값을 유지한다', async ({ page }) => {
  await mockOwner(page);
  const channel = {
    channelId: randomUUID(), name: '오늘의 과학', slug: 'it-shorts', locale: 'ko-KR', zoneId: 'Asia/Seoul',
    createdAt: '2026-10-01T03:04:05Z',
  };
  await page.route(CHANNELS, route => route.fulfill({ json: { items: [channel], nextCursor: null } }));
  await page.route(`${CHANNELS}/${channel.channelId}`, route => route.fulfill({ status: 403, json: {
    code: 'CHANNEL_ACCESS_DENIED', message: '권한이 없습니다', traceId: randomUUID(), details: [],
  } }));
  await page.goto('/channels');
  await page.getByRole('button', { name: /이름 바꾸기/ }).click();
  const input = page.getByLabel('채널 이름', { exact: true });
  await input.fill('새 이름');
  await page.getByRole('button', { name: '이름 저장' }).click();
  await expect(notice(page)).toContainText('CHANNEL_ACCESS_DENIED');
  await expect(input).toHaveValue('새 이름');
  await page.getByRole('button', { name: '취소' }).click();
  await expect(page.getByRole('heading', { name: channel.name })).toBeVisible();
  await expect(page.getByRole('button', { name: /이름 바꾸기/ })).toBeFocused();
});

test('두 번째 목록에 있는 채널의 콘텐츠 주소를 바로 열어도 이름을 표시한다', async ({ page }) => {
  await mockOwner(page);
  const channel = {
    channelId: randomUUID(), name: '오늘의 과학', slug: 'it-shorts', locale: 'ko-KR', zoneId: 'Asia/Seoul',
    createdAt: '2026-10-01T03:04:05Z',
  };
  await page.route(CHANNELS, route => route.fulfill({ json: {
    items: [{ ...channel, channelId: randomUUID(), name: '첫 채널', slug: 'first' }], nextCursor: 'second',
  } }));
  await page.route(`${CHANNELS}?cursor=second`, route => route.fulfill({ json: { items: [channel], nextCursor: null } }));
  await page.route(`${CHANNELS}/*/contents*`, route => route.fulfill({ json: { items: [], nextCursor: null } }));
  await page.goto(`/channels/contents?id=${channel.channelId}`);
  await expect(page.getByRole('heading', { level: 1 })).toHaveAccessibleName('콘텐츠 오늘의 과학');
  await expect(page.locator('main')).not.toContainText(channel.slug);
});
