import { expect, test, type Page } from '@playwright/test';
import { createChannel, expectNoOverflow, logIn, loginId, newSlug, notice, password } from './support';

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
  const { settings } = await current.json();
  const response = await page.request.put(path, {
    headers: { 'X-CSRF-Token': csrfToken, 'If-Match': current.headers()['etag'] },
    data: { ...settings, ...change },
  });
  expect(response.status()).toBe(200);
}

for (const width of [360, 1280]) {
  test.describe(`너비 ${width}px`, () => {
    test.use({ viewport: { width, height: 740 } });

    test('목록에서 열어 바꾼 설정이 새로 고친 뒤에도 남는다', async ({ page }) => {
      await logIn(page);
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
      await logIn(page);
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
      await logIn(page);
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
