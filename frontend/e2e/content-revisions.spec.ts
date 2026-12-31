import { expect, test } from '@playwright/test';
import { createChannel, expectNoOverflow, newSlug, openLoggedIn } from './support';

for (const width of [360, 1280]) {
  test(`직접 대본 만들기, 장면 편집, 충돌과 이전 버전 복사 · ${width}px`, async ({ page }) => {
    await page.setViewportSize({ width, height: 800 });
    await openLoggedIn(page);
    const name = await createChannel(page, newSlug());
    await page.getByRole('link', { name: `${name} 콘텐츠` }).click();
    await page.getByRole('link', { name: '콘텐츠 만들기' }).click();
    await page.getByLabel('제목').fill('달은 왜 모양이 바뀔까');
    await page.getByRole('button', { name: '만들기' }).click();
    await page.getByRole('link', { name: '대본 직접 쓰기' }).click();
    const first = page.getByRole('group', { name: '장면 1', exact: true });
    await first.getByLabel('내레이션').fill('달을 보세요.');
    await first.getByLabel('자막').fill('달의 모양');
    await first.getByLabel('이미지 프롬프트').fill('밤하늘의 달');
    await first.getByLabel('길이(ms)').fill('4500');
    await page.getByRole('button', { name: '장면 추가' }).click();
    const second = page.getByRole('group', { name: '장면 2', exact: true });
    await second.getByLabel('내레이션').fill('햇빛이 닿는 곳입니다.');
    await second.getByLabel('자막').fill('빛'.repeat(150));
    await second.getByRole('button', { name: '위로' }).click();
    await expect(second.getByLabel('이미지 프롬프트')).toHaveValue('밤하늘의 달');
    await expectNoOverflow(page);

    page.once('dialog', dialog => dialog.dismiss());
    await page.getByRole('link', { name: '콘텐츠로 돌아가기' }).click();
    await expect(first.getByLabel('내레이션')).toHaveValue('햇빛이 닿는 곳입니다.');
    const save = page.getByRole('button', { name: '새 버전으로 저장' });
    const view = page.getByRole('link', { name: '저장한 대본 보기' });
    const edit = page.getByRole('link', { name: '직접 편집 · 버전 이력' });
    await save.click();
    await view.click();
    await expect(page.getByText('밤하늘의 달')).toBeVisible();
    await expectNoOverflow(page);
    await edit.click();
    await expect(second.getByLabel('길이(ms)')).toHaveValue('4500');
    const other = await page.context().newPage();
    await other.goto(page.url());
    await other.getByLabel('대본 제목').fill('다른 탭의 초안');
    await first.getByLabel('내레이션').fill('서버에 저장한 문장');
    await save.click();
    await view.click();
    await other.getByRole('button', { name: '새 버전으로 저장' }).click();
    await expect(other.getByText('서버에 저장한 문장')).toBeVisible();
    await expect(other.getByLabel('대본 제목')).toHaveValue('다른 탭의 초안');
    await expect(other.getByRole('button', { name: '새 버전으로 저장' })).toBeDisabled();
    await expectNoOverflow(other);
    await other.close();

    await edit.click();
    await page.getByRole('button', { name: '버전 이력' }).click();
    await page.getByRole('button', { name: '버전 1 비교' }).click();
    await expect(page.getByText('서버에 저장한 문장', { exact: true }).first()).toBeVisible();
    await expectNoOverflow(page);
    await page.getByRole('button', { name: '버전 1에서 새 버전 만들기' }).click();
    await save.click();
    await expect(page.getByText('버전 3 · 저장했습니다.')).toBeVisible();
    await view.click();
    await expect(page.getByText('햇빛이 닿는 곳입니다.')).toBeVisible();
    await expectNoOverflow(page);
  });
}
