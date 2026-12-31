import { expect, test } from '@playwright/test';
import { createChannel, expectNoOverflow, newSlug, openLoggedIn } from './support';

for (const width of [360, 1280]) {
  test(`${width}px에서 대화 제목 검색, 보관과 복원은 현재 채널에만 적용된다`, async ({ page }) => {
    await page.setViewportSize({ width, height: 800 });
    await openLoggedIn(page);
    const button = (name: string) => page.getByRole('button', { name, exact: true });
    const openChannel = async () => {
      const name = await createChannel(page, newSlug());
      await page.getByRole('link', { name: name + ' GPT 작업실' }).click();
      await expect(page.getByText('대화가 없습니다')).toBeVisible();
      return page.url();
    };
    const list = await openChannel();
    await button('새 자유 메모').click();
    await expect(page.getByRole('heading', { name: '제목 없는 대화' })).toBeVisible();
    await page.getByLabel('메시지').fill('아직 보내지 않은 질문');
    await page.getByRole('link', { name: '대화 목록', exact: true }).click();

    const title = '섬%_풍경' + '가'.repeat(80);
    await button('이름 바꾸기').click();
    await page.getByLabel('새 제목').fill(title);
    await button('제목 변경 확인').click();
    const row = page.getByRole('link', { name: /섬%_풍경/ });
    await expect(row).toBeVisible();
    await expectNoOverflow(page);
    const search = async (text: string) => {
      await page.getByLabel('대화 제목 검색').fill(text);
      await button('검색').click();
    };
    await search('다른 제목');
    await expect(page.getByText('검색 결과가 없습니다')).toBeVisible();
    await search('%_');
    await expect(row).toBeVisible();
    await button('보관').click();
    await expect(page.getByText(/기존 메시지와 초안/)).toBeVisible();
    await expectNoOverflow(page);
    await button('보관 확인').click();
    await expect(row).toHaveCount(0);
    await button('바로 복원').click();
    await expect(row).toBeVisible();
    await button('보관').click();
    await button('보관 확인').click();
    await expect(page.getByText('대화를 보관했습니다.')).toBeVisible();
    await page.reload();
    await expect(page.getByText('대화가 없습니다')).toBeVisible();
    await button('보관한 대화').click();
    await expect(row).toBeVisible();
    await expectNoOverflow(page);

    await openChannel();
    await button('보관한 대화').click();
    await expect(page.getByText('보관한 대화가 없습니다')).toBeVisible();
    await expect(row).toHaveCount(0);
    await page.goto(list);
    await button('보관한 대화').click();
    await button('복원').click();
    await button('복원 확인').click();
    await expect(page.getByText('보관한 대화가 없습니다')).toBeVisible();
    await button('진행 중인 대화').click();
    await row.click();
    await expect(page.getByLabel('메시지')).toHaveValue('아직 보내지 않은 질문');
    await expectNoOverflow(page);
  });
}
