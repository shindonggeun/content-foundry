import { randomUUID } from 'node:crypto';
import { expect, test, type Locator, type Page } from '@playwright/test';
import type { Content } from '../src/api/conversations';
import type { Revision } from '../src/api/contents';
import { expectNoOverflow, newSlug, openLoggedIn } from './support';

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

const details = '자막·길이 조정';
const prompts = '이미지·영상 프롬프트 (선택)';
/** 접힌 칸은 사용자처럼 제목을 눌러 연다. */
async function unfold(scene: Locator, summary = details) {
  const fold = scene.locator('details').filter({ hasText: summary });
  await expect(fold).toHaveJSProperty('open', false);
  await fold.getByText(summary).click();
  await expect(fold).toHaveJSProperty('open', true);
}

for (const width of [360, 1280]) {
  test(`대본 붙여넣기 ${width}px · 원문과 편집값을 이어 쓰고 직접 저장한다`, async ({ page }) => {
    await page.setViewportSize({ width, height: 800 });
    await openLoggedIn(page, '/scripts');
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
    await page.getByRole('button', { name: '다음 · 장면 검토하기', exact: true }).click();
    const title = page.getByRole('textbox', { name: '대본 제목', exact: true });
    const first = page.getByRole('textbox', { name: '내레이션', exact: true }).first();
    await expect(title).toHaveValue(width === 360 ? '밤하늘 관측' : target.topic.title);
    await expect(page.getByRole('textbox', { name: '내레이션', exact: true })).toHaveCount(width === 360 ? 2 : 1);
    const bodies = ['달을 바라봅니다.', '별빛이 비칩니다.'];
    if (width === 360) {
      await expect(raw).toHaveValue(original);
      for (const [index, text] of bodies.entries()) {
        const scene = page.getByRole('group', { name: `장면 ${index + 1}`, exact: true });
        await expect(scene.getByText('예상 낭독 1.9초 · 장면 길이 1.9초', { exact: true })).toBeVisible();
        await expect(scene.getByRole('textbox')).toHaveCount(1);
        await unfold(scene);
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
      await expect(page.getByRole('article').first().locator('p')).toHaveText([updatedNarration, '자막 · ' + updatedNarration]);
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
      { narration: updatedNarration, caption: updatedNarration, durationMs: 1900 },
      { narration: bodies[1], caption: bodies[1], durationMs: 1900 },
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

  test(`GPS 대본 ${width}px · 제안 길이로 시작해 나누고 합친 장면을 제안대로 다시 나눠 저장한다`, async ({ page }) => {
    await page.setViewportSize({ width, height: 800 });
    await openLoggedIn(page, '/scripts');
    const { csrfToken } = await (await page.request.get('/api/v1/auth/session')).json();
    const target = await createScriptTarget(page, csrfToken, '위치 찾기');
    const path = `/api/v1/contents/${target.contentId}`;
    await page.reload();
    await selectTarget(page, target);
    await page.getByRole('button', { name: '대본 붙여넣기', exact: true }).click();

    const title = 'GPS는 어떻게 위치를 찾을까요?';
    const opening = '휴대전화는 어떻게 위치를 알까요?';
    const continuation = ' GPS 위성이 그 단서를 줍니다.';
    const arrival = '여러 위성의 신호가 도착하는 시간을 비교합니다. ';
    const distance = '신호가 늦게 올수록 그 위성은 더 멀리 있습니다. 위성마다 잰 거리가 겹치는 곳을 찾습니다.';
    const explanation = arrival + distance;
    const closing = '그 차이로 지도 위의 내 위치를 찾습니다.';
    const original = [
      `# ${title}`, `**[도입]**\n${opening}${continuation}`, `**[설명]**\n${explanation}`, `**[마무리]**\n${closing}`,
    ].join('\n\n');
    const raw = page.getByRole('textbox', { name: '대본 원문', exact: true });
    await raw.fill(original);
    await page.getByRole('button', { name: '다음 · 장면 검토하기', exact: true }).click();
    await expect(page.getByRole('textbox', { name: '대본 제목', exact: true })).toHaveValue(title);
    await expect(page.getByRole('textbox', { name: '내레이션', exact: true })).toHaveCount(3);
    const scene = (number: number) => page.getByRole('group', { name: `장면 ${number}`, exact: true });
    const field = (number: number, name: string) => scene(number).getByRole('textbox', { name, exact: true });
    for (const [index, label] of ['도입', '설명', '마무리'].entries()) {
      await expect(scene(index + 1).getByText(label, { exact: true })).toBeVisible();
      await expect(scene(index + 1).getByText(`장면 길이 ${[6.4, 12.7, 3.7][index]}초`)).toBeVisible();
    }
    await expect(page.getByRole('button', { name: '제안대로 모두 나누기', exact: true })).toHaveCount(0);

    const caption = 'GPS로 위치 찾기';
    const imagePrompt = '지구 주위의 GPS 위성 그림';
    const videoPrompt = '위성에서 휴대전화로 이어지는 신호';
    await unfold(scene(1));
    await unfold(scene(1), prompts);
    await field(1, '자막').fill(caption);
    await field(1, '이미지 프롬프트').fill(imagePrompt);
    await field(1, '영상 프롬프트').fill(videoPrompt);
    await field(1, '내레이션').evaluate((element, offset) => {
      const narration = element as HTMLTextAreaElement;
      narration.focus();
      narration.setSelectionRange(offset, offset);
    }, opening.length);
    await scene(1).getByRole('button', { name: '장면 나누기', exact: true }).click();
    await expect(field(2, '내레이션')).toHaveValue(continuation);

    await page.reload();
    await expect(raw).toHaveValue(original);
    await expect(page.getByRole('textbox', { name: '내레이션', exact: true })).toHaveCount(4);
    await expect(field(1, '내레이션')).toHaveValue(opening);
    await expect(field(2, '내레이션')).toHaveValue(continuation);
    for (const number of [1, 2]) {
      await unfold(scene(number));
      await unfold(scene(number), prompts);
    }
    await expect(field(1, '장면 길이(초)')).toHaveValue('3.3');
    await expect(field(2, '장면 길이(초)')).toHaveValue('3.1');
    for (const [name, value] of [['자막', caption], ['이미지 프롬프트', imagePrompt], ['영상 프롬프트', videoPrompt]]) {
      await expect(field(1, name)).toHaveValue(value);
      await expect(field(2, name)).toHaveValue(name === '자막' ? continuation : '');
    }

    await scene(2).getByRole('button', { name: '다음 장면과 합치기', exact: true }).click();
    await expect(scene(2).getByText('도입 · 설명', { exact: true })).toBeVisible();
    const narration = `${continuation}\n${explanation}`;
    await expect(field(2, '내레이션')).toHaveValue(narration);
    await expect(field(2, '장면 길이(초)')).toHaveValue('15.8');
    await expectNoOverflow(page);

    const lines = page.getByRole('textbox', { name: '내레이션', exact: true });
    const splitAll = page.getByRole('button', { name: '제안대로 모두 나누기', exact: true });
    await splitAll.click();
    await expect(lines).toHaveCount(4);
    await expect(splitAll).toHaveCount(0);
    await page.getByRole('button', { name: '장면 편집 실행 취소', exact: true }).click();
    await expect(lines).toHaveCount(3);
    await expect(field(2, '내레이션')).toHaveValue(narration);
    await splitAll.click();
    await expect(field(3, '내레이션')).toHaveValue(distance);
    await expectNoOverflow(page);

    const before = `${continuation}\n${arrival}`;
    const scenes = [
      { durationMs: 3300, narration: opening, caption, imagePrompt, videoPrompt },
      { durationMs: 7600, narration: before, caption: before, imagePrompt: null, videoPrompt: null },
      { durationMs: 8200, narration: distance, caption: distance, imagePrompt: null, videoPrompt: null },
      { durationMs: 3700, narration: closing, caption: closing, imagePrompt: null, videoPrompt: null },
    ];
    const saved = page.waitForResponse(r => new URL(r.url()).pathname === path && r.request().method() === 'PATCH');
    await page.getByRole('button', { name: '새 버전으로 저장', exact: true }).click();
    const response = await saved;
    expect(response.status()).toBe(200);
    expect(response.request().postDataJSON()).toEqual({ title, scenes });
    const revision = await page.request.get(`${path}/revisions/1`);
    expect(revision.status()).toBe(200);
    const script = await revision.json() as Revision;
    expect(script.title).toBe(title);
    expect(script.scenes).toEqual(scenes.map((scene, index) => ({ ...scene, seq: index + 1, sceneId: expect.any(String) })));
    await expect(raw).toHaveValue(original);
  });

  test(`제작안 ${width}px · 빠진 장면을 보완하고 원문을 복원해 저장한다`, async ({ page }) => {
    await page.setViewportSize({ width, height: 800 });
    await openLoggedIn(page, '/scripts');
    const { csrfToken } = await (await page.request.get('/api/v1/auth/session')).json();
    const title = '해안 산책';
    const target = await createScriptTarget(page, csrfToken, title);
    const path = `/api/v1/contents/${target.contentId}`;
    await page.reload();
    await selectTarget(page, target);
    await page.getByRole('button', { name: '대본 붙여넣기', exact: true }).click();

    const opening = '해안 길을 걷습니다.';
    const narration = '파도가 바위에 닿습니다.';
    const closing = '등대에서 바다를 바라봅니다.';
    const original = [
      `### SCENE 01 | 00:00~00:04\n**내레이션:** ${opening}`,
      '### SCENE 02\n**영상:** 바위 사이로 밀려오는 파도',
      `### SCENE 03 | 00:08~00:14\n**내레이션:** ${closing}`,
    ].join('\n\n');
    const raw = page.getByRole('textbox', { name: '대본 원문', exact: true });
    await raw.fill(original);
    const preview = page.getByRole('region', { name: '제작안 미리보기' });
    await expect(preview.getByText('장면 02 · 시간 구간, 내레이션', { exact: true })).toBeVisible();
    await preview.getByRole('button', { name: '다음 · 장면 검토하기', exact: true }).click();

    const middle = page.getByRole('group', { name: '장면 2', exact: true });
    const middleNarration = middle.getByRole('textbox', { name: '내레이션', exact: true });
    const middleCaption = middle.getByRole('textbox', { name: '자막', exact: true });
    const middleLength = middle.getByRole('textbox', { name: '장면 길이(초)', exact: true });
    await expect(middleNarration).toBeFocused();
    await expect(middleNarration).toHaveValue('');
    await expect(middleLength).toHaveValue('');
    await middleNarration.fill(narration);
    await middleLength.fill('3.75');
    await expect(middleCaption).toHaveValue(narration);

    await page.reload();
    await expect(raw).toHaveValue(original);
    await expect(middleNarration).toHaveValue(narration);
    await unfold(middle);
    await expect(middleCaption).toHaveValue(narration);
    await expect(middleLength).toHaveValue('3.75');
    await raw.fill('');
    await page.getByRole('button', { name: '가져온 제작안 원문 복원', exact: true }).click();
    await expect(raw).toHaveValue(original);
    await expectNoOverflow(page);

    const scenes = [
      { narration: opening, caption: opening, durationMs: 4000, imagePrompt: null, videoPrompt: null },
      { narration, caption: narration, durationMs: 3750, imagePrompt: null, videoPrompt: null },
      { narration: closing, caption: closing, durationMs: 6000, imagePrompt: null, videoPrompt: null },
    ];
    const saved = page.waitForResponse(r => new URL(r.url()).pathname === path && r.request().method() === 'PATCH');
    await page.getByRole('button', { name: '새 버전으로 저장', exact: true }).click();
    const response = await saved;
    expect(response.status()).toBe(200);
    expect(response.request().postDataJSON()).toEqual({ title, scenes });
    const revision = await page.request.get(`${path}/revisions/1`);
    expect(revision.status()).toBe(200);
    const script = await revision.json() as Revision;
    expect(script.scenes).toEqual(scenes.map((scene, index) => ({ ...scene, seq: index + 1, sceneId: expect.any(String) })));
  });
}

test('360px · Markdown과 평문 번호 표제를 뺀 미리보기 그대로 저장한다', async ({ page }) => {
  await page.setViewportSize({ width: 360, height: 800 });
  await openLoggedIn(page, '/scripts');
  const { csrfToken } = await (await page.request.get('/api/v1/auth/session')).json();
  const target = await createScriptTarget(page, csrfToken, '밤하늘 관측');
  const path = `/api/v1/contents/${target.contentId}`;
  await page.reload();
  await selectTarget(page, target);
  await page.getByRole('button', { name: '대본 붙여넣기', exact: true }).click();
  const original = '# 밤하늘 관측\n\n## 장면 1\n달을 바라봅니다.\n\n장면 2\n별빛이 비칩니다.';
  const raw = page.getByRole('textbox', { name: '대본 원문', exact: true });
  await raw.fill(original);
  await page.getByRole('button', { name: '다음 · 장면 검토하기' }).click();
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

for (const width of [360, 1280]) {
  test(`구조화 답변 ${width}px · 장면 검토에서 편집한 초안만 저장한다`, async ({ page }) => {
    await page.setViewportSize({ width, height: 800 });
    const channel = { channelId: randomUUID(), slug: 'paste-review', locale: 'ko-KR', zoneId: 'Asia/Seoul' };
    const target = {
      channelId: channel.channelId, contentId: randomUUID(), topic: { topicId: randomUUID(), title: '밤하늘' },
      state: 'DRAFT', version: 7, currentRevision: null,
    };
    const first = {
      narration: '하늘을 봅니다.', caption: '밤하늘', durationMs: 4500,
      imagePrompt: '푸른 하늘', videoPrompt: '천천히 이동',
    };
    const second = { narration: '달을 찾습니다.', caption: '달', durationMs: 3000 };
    const raw = JSON.stringify({ title: '별 관측', scenes: [first, second] }, null, 2);
    const path = '/api/v1/contents/' + target.contentId;
    const writes: unknown[] = [];
    const unexpected: string[] = [];
    const userId = randomUUID();
    await page.route('**/api/v1/**', route => {
      const req = route.request();
      const key = req.method() + ' ' + new URL(req.url()).pathname;
      const json = (value: unknown) => route.fulfill({ json: value });
      switch (key) {
        case 'GET /api/v1/auth/session':
          return json({
            user: { userId, loginId: 'writer', admin: false }, csrfToken: 'test-csrf',
            expiresAt: new Date(Date.now() + 3600000).toISOString(), mfa: { enrolled: false, pending: false, verifiedAt: null },
          });
        case 'GET /api/v1/channels': return json({ items: [channel], nextCursor: null });
        case 'GET /api/v1/channels/' + channel.channelId + '/contents': return json({ items: [target], nextCursor: null });
        case 'GET ' + path: return json(target);
        case 'PATCH ' + path:
          expect(req.headers()['if-match']).toBe('"7"');
          expect(req.headers()['x-csrf-token']).toBe('test-csrf');
          writes.push(req.postDataJSON());
          return json({ ...target, version: 8, state: 'SCRIPT_READY',
            currentRevision: { revisionId: randomUUID(), revisionNo: 1, title: '별 관측', sceneCount: 2 } });
        default:
          unexpected.push(key);
          return route.fulfill({ status: 404 });
      }
    });
    await page.goto(`/scripts?channel=${channel.channelId}&id=${target.contentId}`);
    await page.getByRole('button', { name: '대본 붙여넣기', exact: true }).click();
    const source = page.getByLabel('대본 원문');
    await source.fill(raw);
    await page.getByRole('button', { name: '다음 · 장면 검토하기' }).click();
    const review = page.getByRole('region', { name: '답변 검토' });
    await expect(review.getByRole('heading', { name: '답변 검토' })).toBeFocused();
    await expect(review.getByRole('article')).toHaveCount(2);
    await expect(review.getByLabel('대본 제목')).toHaveValue('별 관측');
    const scene = review.getByRole('group', { name: '장면 2', exact: true });
    await expect(scene.getByLabel('내레이션')).toHaveValue(second.narration);
    const narration = '둥근 달을 찾습니다.';
    await scene.getByLabel('내레이션').fill(narration);
    await unfold(scene);
    await scene.getByLabel('장면 길이(초)').fill('3.75');
    await expect(review.getByRole('article').nth(1)).toContainText(narration);
    await expectNoOverflow(page);
    expect(writes).toEqual([]);
    await review.getByRole('button', { name: '답변을 초안으로 저장' }).click();
    await expect(page.getByRole('link', { name: '저장한 대본 검수하기' })).toBeVisible();
    expect(writes).toEqual([{ title: '별 관측', scenes: [
      first, { ...second, narration, durationMs: 3750, imagePrompt: null, videoPrompt: null },
    ] }]);
    await expect(source).toHaveValue(raw);
    expect(unexpected).toEqual([]);
  });
}
