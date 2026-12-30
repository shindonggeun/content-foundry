import { randomUUID } from 'node:crypto';
import { expect, test, type Page } from '@playwright/test';
import type { Content } from '../src/api/conversations';
import type { Revision } from '../src/api/contents';
import { expectNoOverflow, logIn, newSlug } from './support';

async function createScriptTarget(page: Page, csrf: string, title: string) {
  const headers = () => ({ 'X-CSRF-Token': csrf, 'Idempotency-Key': randomUUID() });
  const channel = await page.request.post('/api/v1/channels', {
    headers: headers(),
    data: { slug: newSlug(), locale: 'ko-KR', zoneId: 'Asia/Seoul' },
  });
  expect(channel.status()).toBe(201);
  const { channelId } = await channel.json() as { channelId: string };
  const topic = await page.request.post(`/api/v1/channels/${channelId}/topics`, {
    headers: headers(), data: { title },
  });
  expect(topic.status()).toBe(201);
  const { topicId } = await topic.json() as { topicId: string };
  const content = await page.request.post(`/api/v1/topics/${topicId}/contents`, { headers: headers() });
  expect(content.status()).toBe(201);
  return await content.json() as Content;
}

async function selectTarget(page: Page, content: Content) {
  await page.getByRole('combobox', { name: '채널', exact: true }).selectOption(content.channelId);
  await page.getByRole('combobox', { name: '소재', exact: true }).selectOption(content.contentId);
}

for (const width of [360, 1280]) {
  test(`대본 붙여넣기 ${width}px · 원문과 편집값을 이어 쓰고 직접 저장한다`, async ({ page }) => {
    await page.setViewportSize({ width, height: 800 });
    await logIn(page, '/scripts');
    const session = await page.request.get('/api/v1/auth/session');
    expect(session.status()).toBe(200);
    const { csrfToken } = await session.json() as { csrfToken: string };
    const target = await createScriptTarget(page, csrfToken, '달빛 이야기');
    const other = await createScriptTarget(page, csrfToken, '다른 채널의 소재');
    const path = `/api/v1/contents/${target.contentId}`;

    await page.reload();
    await selectTarget(page, target);
    const unrelated: string[] = [];
    page.on('request', request => {
      const { pathname } = new URL(request.url());
      if (pathname.startsWith('/api/v1/') && pathname.split('/').some(part =>
        ['conversations', 'prompt-templates', 'provider-connections'].includes(part))) {
        unrelated.push(pathname);
      }
    });
    const paste = () => page.getByRole('button', { name: '대본 붙여넣기', exact: true }).click();
    await paste();
    const original = width === 360
      ? '# 밤하늘 관측\n\n## 장면 1\n달을 바라봅니다.\n\n## 장면 2\n별빛이 비칩니다.'
      : '달을 바라봅니다.\n\n별빛이 비칩니다.';
    const raw = page.getByRole('textbox', { name: '대본 원문', exact: true });
    await raw.fill(original);
    await page.getByRole('button', { name: '편집 초안 만들기', exact: true }).click();
    const title = page.getByRole('textbox', { name: '대본 제목', exact: true });
    const first = page.getByRole('textbox', { name: '내레이션', exact: true }).first();
    await expect(title).toHaveValue(width === 360 ? '밤하늘 관측' : target.topic.title);
    await expect(page.getByRole('textbox', { name: '내레이션', exact: true })).toHaveCount(width === 360 ? 2 : 1);
    const bodies = ['달을 바라봅니다.', '별빛이 비칩니다.'];
    if (width === 360) {
      await expect(raw).toHaveValue(original);
      for (const [index, text] of bodies.entries()) {
        for (const name of ['내레이션', '자막']) {
          await expect(page.getByRole('textbox', { name, exact: true }).nth(index)).toHaveValue(text);
        }
      }
    }
    const updatedTitle = '검토한 밤하늘 대본';
    const updatedNarration = '관측 노트에 달의 모양을 적습니다.';
    await title.fill(updatedTitle);
    await first.fill(updatedNarration);
    await page.getByText('대본 미리보기', { exact: true }).click();
    await expect(page.getByRole('article').first().getByText(updatedNarration, { exact: true })).toBeVisible();
    if (width === 360) {
      await expect(page.getByRole('article').nth(1).locator('p')).toHaveText([bodies[1], '자막 · ' + bodies[1]]);
      await expect(page.getByRole('article').first().locator('p')).toHaveText([updatedNarration, '자막 · ' + bodies[0]]);
    }
    await expectNoOverflow(page);

    await selectTarget(page, other);
    await paste();
    await expect(raw).toHaveValue('');
    await raw.fill('다른 채널에서 작성한 글입니다.');
    await selectTarget(page, target);
    await expect(title).toHaveValue(updatedTitle);
    await page.reload();
    await expect(raw).toHaveValue(original);
    await expect(first).toHaveValue(updatedNarration);
    await expect(title).toHaveValue(updatedTitle);

    await page.goto('/channels');
    await page.goBack();
    await expect(raw).toHaveValue(original);
    await expect(first).toHaveValue(updatedNarration);

    const save = page.getByRole('button', { name: '새 버전으로 저장', exact: true });
    const waitForPatch = () => page.waitForResponse(response =>
      new URL(response.url()).pathname === path && response.request().method() === 'PATCH');
    let savedNo = 1;
    if (width === 1280) {
      const competing = await page.request.patch(path, {
        headers: { 'X-CSRF-Token': csrfToken, 'If-Match': `"${target.version}"` },
        data: {
          title: '먼저 저장한 대본',
          scenes: [{ durationMs: 5000, narration: '먼저 저장한 내레이션', caption: '먼저 저장한 자막' }],
        },
      });
      expect(competing.status()).toBe(200);
      const conflict = waitForPatch();
      await save.click();
      expect((await conflict).status()).toBe(409);
      await expect(raw).toHaveValue(original);
      await expect(first).toHaveValue(updatedNarration);
      await expect(title).toHaveValue(updatedTitle);
      await page.getByRole('button', { name: '최신 대본 확인', exact: true }).click();
      const rebase = page.getByRole('button', { name: '최신 버전을 기준으로 편집 계속', exact: true });
      await expect(rebase).toBeVisible();
      await expect(save).toBeDisabled();
      await rebase.click();
      await expect(title).toHaveValue(updatedTitle);
      savedNo = 2;
    }

    const saved = waitForPatch();
    await save.click();
    const response = await saved;
    expect(response.status()).toBe(200);
    const expected = [
      { narration: updatedNarration, caption: bodies[0] },
      { narration: bodies[1], caption: bodies[1] },
    ];
    if (width === 360) expect(response.request().postDataJSON().scenes).toMatchObject(expected);
    const review = page.getByRole('link', { name: '저장한 대본 검수하기', exact: true });
    await expect(review).toBeVisible();
    await expect(review).toHaveAttribute('href', `/contents/view?id=${target.contentId}`);
    await expect(raw).toHaveValue(original);
    await expectNoOverflow(page);

    const revision = await page.request.get(`${path}/revisions/${savedNo}`);
    expect(revision.status()).toBe(200);
    const script = await revision.json() as Revision;
    if (width === 360) expect(script.scenes).toMatchObject(expected);
    expect(script.title).toBe(updatedTitle);
    expect(script.scenes[0].narration).toBe(updatedNarration);
    const unrelatedContent = await page.request.get(`/api/v1/contents/${other.contentId}`);
    expect(unrelatedContent.status()).toBe(200);
    expect((await unrelatedContent.json() as Content).currentRevision).toBeNull();
    expect(unrelated).toEqual([]);
  });
}

test('360px · Markdown과 평문 번호 표제를 뺀 미리보기 그대로 저장한다', async ({ page }) => {
  await page.setViewportSize({ width: 360, height: 800 });
  await logIn(page, '/scripts');
  const { csrfToken } = await (await page.request.get('/api/v1/auth/session')).json();
  const target = await createScriptTarget(page, csrfToken, '밤하늘 관측');
  const path = `/api/v1/contents/${target.contentId}`;
  await page.reload();
  await selectTarget(page, target);
  await page.getByRole('button', { name: '대본 붙여넣기', exact: true }).click();
  const original = '# 밤하늘 관측\n\n## 장면 1\n달을 바라봅니다.\n\n장면 2\n별빛이 비칩니다.';
  const raw = page.getByRole('textbox', { name: '대본 원문', exact: true });
  await raw.fill(original);
  await page.getByRole('button', { name: '편집 초안 만들기' }).click();
  await page.getByText('대본 미리보기', { exact: true }).click();
  const scenes = ['달을 바라봅니다.', '별빛이 비칩니다.'].map(text => ({ narration: text, caption: text }));
  const preview = page.getByRole('article');
  await expect(preview).toHaveCount(2);
  for (const [index, scene] of scenes.entries()) {
    await expect(preview.nth(index).locator('p')).toHaveText([scene.narration, '자막 · ' + scene.caption]);
  }
  await expectNoOverflow(page);
  const saved = page.waitForResponse(r => new URL(r.url()).pathname === path && r.request().method() === 'PATCH');
  await page.getByRole('button', { name: '새 버전으로 저장' }).click();
  const response = await saved;
  expect(response.status()).toBe(200);
  expect(response.request().postDataJSON().scenes).toMatchObject(scenes);
  const revision = await page.request.get(path + '/revisions/1');
  expect(revision.status()).toBe(200);
  expect((await revision.json() as Revision).scenes).toMatchObject(scenes);
  await expect(raw).toHaveValue(original);
});
