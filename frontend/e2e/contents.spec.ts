import { expect, test, type Page, type Route } from '@playwright/test';
import { channelNamed, createChannel, expectNoOverflow, logIn, newSlug, notice } from './support';

const TITLE = '훈민정음은 왜 백성에게 필요했나';

/** 새 채널의 콘텐츠 목록을 연다. */
async function openContents(page: Page) {
  const slug = newSlug();
  await logIn(page);
  await createChannel(page, slug);
  await page.getByRole('link', { name: `${slug} 콘텐츠` }).click();
  await expect(page.getByText('콘텐츠가 없습니다', { exact: true })).toBeVisible();
  await expect(page.getByRole('heading', { level: 1 })).toContainText(slug);
  await expectNoOverflow(page);
  return slug;
}

/** 첫 요청만 서버에 보내고 응답을 버린다. */
async function loseFirstResponse(page: Page, url: string) {
  let lost = false;
  await page.route(url, async (route: Route) => {
    if (route.request().method() !== 'POST' || lost) return route.continue();
    lost = true;
    expect((await route.fetch()).status()).toBe(201);
    return route.abort();
  });
}

const backToList = (page: Page) => page.getByRole('link', { name: '이 채널의 콘텐츠' }).click();
const items = (page: Page) => page.getByRole('main').getByRole('listitem');

test('주제를 적어 콘텐츠를 만들고 구분에 따라 목록에서 찾는다', async ({ page }) => {
  const slug = await openContents(page);
  const list = page.url();
  await page.getByRole('link', { name: '콘텐츠 만들기' }).click();
  await page.getByLabel('제목').fill(`${TITLE} ${'x'.repeat(120)}`);
  await page.getByLabel('설명').fill('첫 줄\n둘째 줄');
  await expectNoOverflow(page);
  await page.getByRole('button', { name: '만들기' }).dblclick();

  await expect(page).toHaveURL(/\/contents\/view\?id=/);
  await expect(page.getByRole('heading', { level: 1 })).toContainText(TITLE);
  await expect(page.getByText('아직 대본이 없습니다')).toBeVisible();
  await expect(channelNamed(page, slug)).toBeVisible();
  await expectNoOverflow(page);
  // 뒤로 가면 폼이 아니라 목록이다
  await page.goBack();
  await expect(page).toHaveURL(list);
  await expect(page.getByText('불러온 콘텐츠 1개', { exact: true })).toBeVisible();
  await expect(items(page)).toHaveCount(1);
  for (const text of ['초안', '대본 없음']) await expect(items(page)).toContainText(text);
  await expectNoOverflow(page);

  await page.getByRole('button', { name: '진행 중' }).click();
  await expect(page.getByRole('heading', { name: '초안' })).toBeVisible();
  await expect(items(page)).toHaveCount(1);
  await page.getByRole('button', { name: '확인할 것' }).click();
  await expect(page.getByText('이 구분의 콘텐츠가 없습니다')).toBeVisible();
  await expect(items(page)).toHaveCount(0);
  await expectNoOverflow(page);
});

for (const [what, url, lost] of [
  ['주제', '**/api/v1/channels/*/topics', '주제가 등록됐는지 확인하지 못했습니다'],
  ['콘텐츠', '**/api/v1/topics/*/contents', '콘텐츠가 만들어졌는지는 확인하지 못했습니다'],
]) {
  test(`${what}의 응답을 잃어도 다시 보내면 콘텐츠는 하나다`, async ({ page }) => {
    await openContents(page);
    await loseFirstResponse(page, url);
    await page.getByRole('link', { name: '콘텐츠 만들기' }).click();
    await page.getByLabel('제목').fill(TITLE);
    await page.getByRole('button', { name: '만들기' }).click();
    await expect(notice(page)).toContainText(lost);
    await expect(page.getByLabel('제목')).not.toBeEditable();
    await expectNoOverflow(page);

    await page.getByRole('button', { name: '그대로 다시 보내기' }).click();
    await expect(page).toHaveURL(/\/contents\/view\?id=/);
    await backToList(page);
    await expect(page.getByText('불러온 콘텐츠 1개', { exact: true })).toBeVisible();
    await expect(items(page)).toHaveCount(1);
  });
}
