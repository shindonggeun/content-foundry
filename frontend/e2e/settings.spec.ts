import { expect, test, type Page } from '@playwright/test';
import { createChannel, expectNoOverflow, logIn, loginId, newSlug, notice, openLoggedIn, password } from './support';

const save = (page: Page) => page.getByRole('button', { name: '저장', exact: true }).click();
const conflict = (page: Page) => page.getByRole('region', { name: '저장 충돌' });

async function openSettings(page: Page, slug: string) {
  const channelName = await createChannel(page, slug);
  await page.getByRole('link', { name: `${channelName} 제작 설정` }).click();
  await expect(page.getByRole('heading', { name: `제작 설정 ${channelName}` })).toBeVisible();
  await expect(page.getByText('저장한 적이 없어 기본값입니다')).toBeVisible();
}

/** 다른 창이 먼저 저장한 것처럼 화면을 거치지 않고 저장한다. */
async function saveElsewhere(page: Page, change: Record<string, unknown>) {
  const path = `/api/v1/channels/${new URL(page.url()).searchParams.get('id')}/production-settings`;
  const { csrfToken } = await (await page.request.get('/api/v1/auth/session')).json();
  const current = await page.request.get(path);
  const { settings, voiceSourceChosen } = await current.json();
  // 고르지 않은 방식을 되보내면 고른 것이 된다
  if (!voiceSourceChosen) delete settings.voiceSource;
  const response = await page.request.put(path, {
    headers: { 'X-CSRF-Token': csrfToken, 'If-Match': current.headers()['etag'] },
    data: { ...settings, ...change },
  });
  expect(response.status()).toBe(200);
}

for (const width of [360, 1280]) {
  test.describe(`너비 ${width}px`, () => {
    test.use({ viewport: { width, height: 740 } });

    test('자동 제작 정지 취소와 거절 후 다시 확인하고 재개한다', async ({ page }) => {
      const channelId = '3f0c2a10-1111-4222-8333-444455556666';
      const target = { scope: 'CHANNEL', channelId };
      const channel = { channelId, slug: 'history', locale: 'ko-KR', zoneId: 'Asia/Seoul', createdAt: new Date().toISOString() };
      const changes: unknown[] = [];
      let paused = false;
      let reads = 0;
      await page.route('**/api/v1/**', route => {
        const request = route.request();
        const path = new URL(request.url()).pathname;
        if (request.method() === 'GET') {
          if (path === '/api/v1/auth/session') return route.fulfill({ json: {
            user: { userId: 'admin', loginId: 'admin', admin: true }, csrfToken: 'test-only',
            expiresAt: new Date(Date.now() + 3600000).toISOString(), mfa: { enrolled: false, pending: false, verifiedAt: null },
          } });
          if (path === '/api/v1/channels') return route.fulfill({ json: { items: [channel], nextCursor: null } });
          if (path === `/api/v1/channels/${channelId}/production-settings`) return route.fulfill({ json: {
            channelId, version: 1, usingDefaults: true, voiceSourceChosen: false, zoneId: channel.zoneId, updatedAt: channel.createdAt,
            settings: {
              voiceId: null, captionPresetId: 'default', targetDurationSeconds: 45, targetSceneCount: 8,
              productionModePriority: ['IMAGE_CENTRIC'], discoveryTime: null, dailyTopicCount: 1, defaultPublishTime: null,
              defaultVideoTool: 'MUSE', voiceSource: 'SCENE_VIDEO',
            },
          } });
          if (path === '/api/v1/admin/production-pauses') {
            reads++;
            return route.fulfill({ json: { active: paused ? [target] : [] } });
          }
        }
        if (path === '/api/v1/admin/production-pauses' && request.method() === 'POST') {
          const body = request.postDataJSON();
          changes.push(body);
          if (changes.length === 1) return route.fulfill({ status: 409, json: {
            code: 'IDEMPOTENCY_CONFLICT', message: '다른 요청에 사용한 키입니다.', details: [], traceId: 'test-conflict',
          } });
          paused = body.paused;
          return route.fulfill({ json: { changed: true } });
        }
        return route.fulfill({ status: 404 });
      });
      await page.goto(`/channels/settings?id=${channelId}`);
      const panel = page.getByRole('region', { name: '자동 제작 일시 정지' });
      const click = (name: string) => panel.getByRole('button', { name, exact: true }).click();
      const reason = panel.getByLabel('변경 사유');
      const prepare = async () => {
        await click('이 채널 일시 정지');
        await reason.selectOption('MAINTENANCE');
        await expect(panel).toContainText('이미 등록된 예약');
        await expect(panel).toContainText('다른 채널의 작업도 재개할 때까지');
      };
      await expect(panel).toContainText('이 채널 · 정지 없음');
      await prepare();
      await expectNoOverflow(page);
      await click('취소');
      expect(changes).toEqual([]);

      await prepare();
      await click('정지 확인');
      await expect(panel).toContainText('IDEMPOTENCY_CONFLICT');
      await expect(panel).toContainText('이 채널 · 정지 없음');
      await expectNoOverflow(page);

      await prepare();
      const beforePause = reads;
      await click('정지 확인');
      await expect(panel).toContainText('이 채널 · 정지 중');
      await expect.poll(() => reads).toBeGreaterThan(beforePause);
      await click('이 채널 재개');
      await reason.selectOption('RESOLVED');
      await expect(panel).toContainText('확인 없이 시작되고');
      await expectNoOverflow(page);
      const beforeResume = reads;
      await click('재개 확인');
      await expect(panel).toContainText('이 채널 · 정지 없음');
      await expect.poll(() => reads).toBeGreaterThan(beforeResume);
      const stop = { ...target, paused: true, reason: 'MAINTENANCE' };
      expect(changes).toEqual([stop, stop, { ...target, paused: false, reason: 'RESOLVED' }]);
    });

    test('목록에서 열어 바꾼 설정이 새로 고친 뒤에도 남는다', async ({ page }) => {
      await openLoggedIn(page);
      await openSettings(page, newSlug().padEnd(80, 'x'));
      await expectNoOverflow(page);

      await page.getByLabel('제작 방식').selectOption('AI_VIDEO_INCLUDED,IMAGE_CENTRIC');
      await page.getByLabel('소재 찾는 시각').fill('07:30');
      await page.getByLabel('목표 장면 수').fill('9');
      await save(page);
      await expect(page.getByText('저장했습니다')).toBeVisible();

      await page.reload();
      await expect(page.getByLabel('제작 방식')).toHaveValue('AI_VIDEO_INCLUDED,IMAGE_CENTRIC');
      await expect(page.getByLabel('소재 찾는 시각')).toHaveValue('07:30');
      await expect(page.getByLabel('목표 장면 수')).toHaveValue('9');
      await expect(page.getByText('저장한 적이 없어 기본값입니다')).toHaveCount(0);
    });

    test('다른 창이 먼저 저장했으면 덮지 않고 고르게 한다', async ({ page }) => {
      await openLoggedIn(page);
      await openSettings(page, newSlug());
      await page.getByLabel('하루 소재 수').fill('2');
      await saveElsewhere(page, { targetDurationSeconds: 60, dailyTopicCount: 3 });
      await save(page);
      await expect(notice(page).first()).toContainText('HTTP 409 · VERSION_CONFLICT');
      await expect(conflict(page)).toContainText('최신 값: 60');
      await expectNoOverflow(page);

      await page.getByRole('button', { name: '내가 고친 값만 남기기' }).click();
      await expect(conflict(page)).toHaveCount(0);
      await page.reload();
      await expect(page.getByLabel('하루 소재 수')).toHaveValue('3');

      await page.getByLabel('하루 소재 수').fill('2');
      await saveElsewhere(page, { targetDurationSeconds: 50 });
      await save(page);
      await page.getByRole('button', { name: '내가 고친 값만 남기기' }).click();
      await save(page);
      await expect(page.getByText('저장했습니다')).toBeVisible();
      await page.reload();
      await expect(page.getByLabel('하루 소재 수')).toHaveValue('2');
      await expect(page.getByLabel('목표 길이(초)')).toHaveValue('50');
    });

    test('등록되지 않은 자막 프리셋은 그 입력에 이유를 보인다', async ({ page }) => {
      await openLoggedIn(page);
      await openSettings(page, newSlug());
      await page.getByLabel('자막 프리셋 ID').fill('x'.repeat(64));
      await save(page);
      await expect(notice(page)).toContainText('HTTP 422 · UNPROCESSABLE_REQUEST');
      await expect(page.getByLabel('자막 프리셋 ID')).toHaveAttribute('aria-invalid', 'true');
      await expectNoOverflow(page);
    });
  });
}

test('제작 설정 화면의 HTML 과 브라우저 저장소에 세션 값을 남기지 않는다', async ({ page, context }) => {
  await logIn(page);
  await openSettings(page, newSlug());
  const { csrfToken } = await (await page.request.get('/api/v1/auth/session')).json();
  const cookie = (await context.cookies()).find(({ name }) => name === 'cf_session');
  expect(cookie).toBeDefined();

  const html = await (await page.request.get(page.url())).text();
  expect(await page.evaluate(() => [localStorage.length, sessionStorage.length])).toEqual([0, 0]);
  for (const secret of [csrfToken, cookie!.value, loginId, password]) {
    // 실패 메시지에 값이 찍히지 않게 참·거짓만 비교한다
    expect(html.includes(secret)).toBe(false);
  }
});

test('2단계 인증 미등록 관리자가 예약 작업 동의를 켜고 시각을 확인한다', async ({ page }) => {
  const connectionPath = '/api/v1/provider-connections/chatgpt';
  const consentPath = `${connectionPath}/scheduled-use-consent`;
  const connectedAt = '2026-10-01T03:04:05Z';
  const consentAt = '2026-10-02T10:11:12Z';
  let scheduledUseConsentedAt: string | null = null;
  const connection = () => ({
    status: 'CONNECTED',
    connectedAt,
    lastRefreshedAt: connectedAt,
    scheduledUseConsentedAt,
    remoteRevocation: null,
  });
  await page.route(`**${connectionPath}`, (route) => route.fulfill({ json: connection() }));
  await page.route(`**${consentPath}`, (route) => {
    if (route.request().method() !== 'PUT') return route.fallback();
    scheduledUseConsentedAt = consentAt;
    return route.fulfill({ json: connection() });
  });

  await openLoggedIn(page, '/connections');
  const response = await page.request.get('/api/v1/auth/session');
  expect(response.ok()).toBe(true);
  const { user, mfa, csrfToken } = await response.json();
  expect(user.admin).toBe(true);
  expect(mfa.enrolled).toBe(false);
  await expect(page.getByRole('heading', { name: '계정 연결' })).toBeVisible();
  await expect(page.getByRole('status').filter({ hasText: /^꺼짐$/ })).toBeVisible();

  const label = '예약 작업 동의 켜기';
  await page.getByRole('button', { name: label, exact: true }).click();
  const confirmation = page.getByRole('group', { name: `${label} 확인` });
  const sent = page.waitForRequest((request) => request.method() === 'PUT' && new URL(request.url()).pathname === consentPath);
  await confirmation.getByRole('button', { name: label, exact: true }).click();
  expect((await sent).headers()['x-csrf-token'] === csrfToken).toBe(true);

  const displayedTime = await page.evaluate(
    (instant) => new Date(instant).toLocaleString('ko-KR', { dateStyle: 'medium', timeStyle: 'short' }),
    consentAt,
  );
  const status = page.getByRole('status').filter({ hasText: /^켜짐/ });
  await expect(status).toHaveText(`켜짐 (${displayedTime}에 동의)`);
  await expect(page.getByRole('button', { name: '예약 작업 동의 끄기' })).toBeVisible();
  await page.reload();
  await expect(status).toHaveText(`켜짐 (${displayedTime}에 동의)`);
});
