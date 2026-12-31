import { expect, test, type Page } from '@playwright/test';
import { createChannel, expectNoOverflow, newSlug, notice, openLoggedIn } from './support';

const press = (page: Page, name: string) => page.getByRole('button', { name, exact: true }).click();
const cell = (page: Page, name: string) => page.getByLabel(name, { exact: true });

async function openDictionary(page: Page) {
  const channelName = await createChannel(page, newSlug());
  await page.getByRole('link', { name: `${channelName} 제작 설정` }).click();
  const popup = page.waitForEvent('popup');
  await page.getByRole('link', { name: '발음 사전 열기 (새 창)' }).click();
  const dictionary = await popup;
  await expect(dictionary.getByRole('heading', { name: `발음 사전 ${channelName}` })).toBeVisible();
  await expect(dictionary.getByText('저장한 적이 없습니다')).toBeVisible();
  return dictionary;
}

async function add(page: Page, index: number, written: string, spoken: string) {
  await press(page, '항목 더하기');
  await expect(cell(page, `${index}번 표기`)).toBeFocused();
  await cell(page, `${index}번 표기`).fill(written);
  await cell(page, `${index}번 읽기`).fill(spoken);
}

async function save(page: Page) {
  await press(page, '저장');
  await expect(page.getByText('저장했습니다', { exact: true })).toBeVisible();
}

for (const width of [360, 1280]) {
  test.describe(`너비 ${width}px`, () => {
    test.use({ viewport: { width, height: 740 } });

    test('설정에서 열어 더하고 고치고 지운 항목이 새로 고친 뒤에도 남는다', async ({ page }) => {
      await openLoggedIn(page);
      const dictionary = await openDictionary(page);
      // 새 창은 화면 크기를 따라오지 않을 수 있다
      await dictionary.setViewportSize({ width, height: 740 });
      await add(dictionary, 1, 'API', '에이피아이');
      await add(dictionary, 2, 'x'.repeat(300), '긴 표기');
      await add(dictionary, 3, 'GB', '기가바이트');
      const [written, spoken] = await Promise.all(
        ['1번 표기', '1번 읽기'].map((name) => cell(dictionary, name).boundingBox()),
      );
      expect(written!.y === spoken!.y).toBe(width === 1280);
      await expectNoOverflow(dictionary);
      await save(dictionary);

      await cell(dictionary, '1번 읽기').fill('에피');
      await press(dictionary, '2번 항목 지우기');
      await save(dictionary);
      await dictionary.reload();
      await expect(cell(dictionary, '1번 읽기')).toHaveValue('에피');
      await expect(cell(dictionary, '2번 표기')).toHaveValue('GB');
      await expect(cell(dictionary, '3번 표기')).toHaveCount(0);

      // 저장하지 않은 항목이 있으면 화면을 떠나기 전에 확인받는다
      await cell(dictionary, '1번 읽기').fill('에이');
      const settings = dictionary.getByRole('link', { name: '제작 설정', exact: true });
      const asked = dictionary.waitForEvent('dialog');
      await Promise.all([asked.then((dialog) => dialog.dismiss()), settings.click({ noWaitAfter: true })]);
      await expect(cell(dictionary, '1번 읽기')).toHaveValue('에이');
      await cell(dictionary, '1번 읽기').fill('에피');
      await settings.click();
      await expect(dictionary.getByRole('heading', { name: /^제작 설정/ })).toBeVisible();
    });

    test('두 창이 충돌하면 입력을 남기고 합쳐 저장한다', async ({ page, context }) => {
      await openLoggedIn(page);
      const mine = await openDictionary(page);
      await mine.setViewportSize({ width, height: 740 });
      await add(mine, 1, 'API', '에이피아이');
      await save(mine);

      const theirs = await context.newPage();
      await theirs.goto(mine.url());
      await cell(mine, '1번 읽기').fill('에피');
      await cell(theirs, '1번 읽기').fill('에이피');
      await add(theirs, 2, 'OS', '오에스');
      await save(theirs);

      await press(mine, '저장');
      const conflict = mine.getByRole('region', { name: '저장 충돌' });
      await expect(conflict).toContainText('최신 값: 에이피');
      await expect(conflict).toContainText('내 값: 에피');
      await expect(cell(mine, '1번 읽기')).toHaveValue('에피');
      await expectNoOverflow(mine);

      await press(mine, '내가 고친 것만 최신 사전에 합치기');
      await expect(conflict).toHaveCount(0);
      await save(mine);
      await mine.reload();
      await expect(cell(mine, '1번 읽기')).toHaveValue('에피');
      await expect(cell(mine, '2번 읽기')).toHaveValue('오에스');
    });

    test('서버가 거절한 항목과 이유, 권한 없음을 보이고 입력을 남긴다', async ({ page }) => {
      await openLoggedIn(page);
      const dictionary = await openDictionary(page);
      await dictionary.setViewportSize({ width, height: 740 });
      // 빈 항목은 보내지 않는다
      await press(dictionary, '항목 더하기');
      await add(dictionary, 2, 'API', '에이피아이');
      await add(dictionary, 3, 'API', '에피');
      await press(dictionary, '저장');
      await expect(notice(dictionary)).toContainText('HTTP 400 · VALIDATION_FAILED');
      await expect(dictionary.getByText('앞의 항목과 표기가 같습니다')).toHaveCount(1);
      await expect(cell(dictionary, '3번 표기')).toHaveAttribute('aria-invalid', 'true');
      await expect(cell(dictionary, '3번 표기')).toBeFocused();
      await expectNoOverflow(dictionary);

      await cell(dictionary, '3번 표기').fill('DB');
      await expect(cell(dictionary, '3번 표기')).toHaveAttribute('aria-invalid', 'false');
      // 이 계정은 만든 채널의 OWNER 라 403 은 답을 바꿔 확인한다
      await dictionary.route('**/pronunciation-dictionary', (route) =>
        route.request().method() === 'PUT'
          ? route.fulfill({
              status: 403,
              json: { code: 'CHANNEL_ACCESS_DENIED', message: '이 채널을 바꿀 권한이 없습니다', details: [], traceId: 'test-denied' },
            })
          : route.fallback(),
      );
      await press(dictionary, '저장');
      await expect(notice(dictionary)).toContainText('이 채널의 OWNER 만 저장할 수 있습니다');
      await expect(cell(dictionary, '3번 표기')).toHaveValue('DB');
      await expectNoOverflow(dictionary);
    });
  });
}
