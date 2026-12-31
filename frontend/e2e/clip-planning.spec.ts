import { expect, test, type Page } from '@playwright/test';
import { expectNoOverflow } from './support';

const id = '4e2d9881-1111-4222-8333-444455556666';
const revisionId = '4e2d9881-2222-4222-8333-444455556666';
const flow = 'https://labs.google/fx/tools/flow';
const tools = [
  { tool: 'GOOGLE_FLOW', name: 'Google Flow', openUrl: flow, maxDurationMs: 8000 },
  { tool: 'MUSE', name: 'Muse', openUrl: 'https://www.meta.ai/', maxDurationMs: 30000 },
].map(tool => ({ ...tool, aspectRatios: ['9:16'], enabled: true, manual: true, minDurationMs: 4000 }));

type First = { imagePrompt: string | null; videoPrompt: string | null; narration: string };
type Voice = { audio: boolean; text: string | null; problem: string | null };

/** voice 는 장면 영상의 목소리를 쓰는 채널에서 첫 장면이 도구마다 받는 응답이다. Flow 의 응답이 없으면 Muse 로 시작한다. */
async function savedScenes(page: Page, first?: First, voice?: { MUSE: Voice; GOOGLE_FLOW?: Voice }) {
  // production-outline.spec.ts의 79초 제작안을 저장한 뒤 조회하는 장면 길이.
  const scenes = [8, 5, 5, 6, 8, 6, 9, 9, 9, 7, 7].map((seconds, index) => ({
    sceneId: `4e2d9881-3333-4222-8333-${String(index + 1).padStart(12, '0')}`,
    durationMs: seconds * 1000, seq: index + 1,
    imagePrompt: index ? '다른 장면의 달' : '푸른 지구 위의 GPS 위성',
    videoPrompt: index ? '달 표면으로 이동' : '카메라가 궤도를 따라 이동한다',
    caption: index ? '달' : 'GPS는 어떻게 작동할까',
    narration: index ? '이어서 살펴봅니다.' : '위성 신호로 위치를 계산한다. '.repeat(5).trim(),
  }));
  if (first) Object.assign(scenes[0], first);
  const revision = { contentId: id, revisionId, title: 'GPS의 원리', revisionNo: 1, scenes };
  const writes: string[] = [];
  let version = 0;
  await page.route('**/api/v1/**', route => {
    const req = route.request();
    const path = new URL(req.url()).pathname;
    if (req.method() !== 'GET') writes.push(req.method() + ' ' + path);
    if (path === '/api/v1/auth/session') return route.fulfill({ json: {
      user: { userId: 'operator', loginId: 'operator', admin: false }, csrfToken: 'test-only',
      expiresAt: new Date(Date.now() + 3600000).toISOString(), mfa: { enrolled: false, pending: false, verifiedAt: null },
    } });
    if (path === '/api/v1/video-tools') return route.fulfill({ json: tools });
    if (path === `/api/v1/contents/${id}`) return route.fulfill({ json: { currentRevision: revision } });
    if (path === `/api/v1/contents/${id}/revisions/1`) return route.fulfill({ json: revision });
    const scene = scenes.find(s => path.includes('/scenes/' + s.sceneId + '/'));
    if (!scene) return route.fulfill({ status: 404 });
    if (req.method() === 'PUT') {
      expect(req.headers()['if-match']).toBe('"1-0"');
      expect(req.postDataJSON()).toEqual({ tool: 'MUSE' });
      version++;
    }
    const tool = scene.seq === 1 && !version && (!voice || voice.GOOGLE_FLOW) ? tools[0] : tools[1];
    return route.fulfill({ headers: { ETag: `"1-${version}"` }, json: {
      selection: { tool: tool.tool, sceneId: scene.sceneId, version, settingsVersion: 1 },
      audio: false, durationMs: scene.durationMs, aspectRatio: '9:16', problem: null,
      text: `${tool.name} · Vertical 9:16, ${scene.durationMs} ms, no audio.\n${scene.videoPrompt}`,
      ...(scene.seq === 1 ? voice?.[tool.tool as 'MUSE'] : {}),
    } });
  });
  await page.goto(`/scene-videos?id=${id}`);
  await expect(page.getByText('장면 11개 · 전체 계획 79초')).toBeVisible();
  return { writes, scenes };
}

async function mockClipboard(page: Page, denyOnce = false) {
  await page.evaluate(deny => {
    let text = '';
    Object.defineProperty(navigator, 'clipboard', { value: {
      async writeText(value: string) {
        if (deny) {
          deny = false;
          throw new DOMException('거부', 'NotAllowedError');
        }
        text = value;
      },
      async readText() { return text; },
    } });
  }, denyOnce);
  return () => page.evaluate(() => navigator.clipboard.readText());
}

for (const width of [360, 1280]) {
  test(`79초 제작안의 7~9번 장면에서 보조 클립과 분할 길이를 다시 계산한다 · ${width}px`, async ({ page }) => {
    await page.setViewportSize({ width, height: 800 });
    const { writes } = await savedScenes(page);
    const length = page.getByLabel('모델에서 확인한 클립 길이(초)');
    const plan = page.getByRole('group', { name: '저장한 장면 기준' });
    const select = (seq: number) => page.getByRole('button', { name: `장면 ${seq}`, exact: true }).click();
    for (const seq of [7, 8, 9]) {
      await select(seq);
      await expect(page.getByRole('heading', { name: `장면 ${seq} · 9초` })).toBeVisible();
      await expect(length).toHaveValue('');
      await page.getByRole('button', { name: 'Google Flow 길이 비교' }).click();
      await length.fill('8');
      await expect(page.getByText('외부 편집 예시 · 8초 클립으로 장면 9초 맞추기')).toBeVisible();
      await expect(plan).toContainText(/1초 부족.*8초 클립 2개.*보조 클립은 1초만 남기고 7초.*4초와 5초/);
      await expectNoOverflow(page);
      await length.fill('6');
      await expect(plan).toContainText(/3초 부족.*보조 클립은 3초만 남기고 3초/);
      await expect(page.getByText('장면 11개 · 전체 계획 79초')).toBeVisible();
    }
    await select(10);
    await expect(page.getByRole('heading', { name: '장면 10 · 7초' })).toBeVisible();
    await expect(length).toHaveValue('');
    await length.fill('8');
    await expect(plan).toContainText(/클립 1개로.*7초만 남기고 1초/);
    await expect(plan).not.toContainText('보조 클립');
    await expect(page.getByText('장면 11개 · 전체 계획 79초')).toBeVisible();
    await expect(page.getByText(/60초까지 만들 수 있습니다\. 전체 계획이 19초 넘습니다/)).toBeVisible();

    const voice = page.getByLabel('실제 음성 길이(초)');
    const voicePlan = page.getByRole('group', { name: '실제 음성 기준' });
    const longer = page.getByText('음성이 장면보다 0.6초 깁니다. 대본에서 장면 길이를 늘리거나 문장을 줄이세요.');
    const total = page.getByText('실제 음성 1/11개 입력 · 합계 9.6초');
    await select(7);
    await expect(voice).toHaveValue('');
    await page.getByRole('button', { name: 'Google Flow 길이 비교' }).click();
    await length.fill('8');
    await voice.fill('9.6');
    await expect(longer).toBeVisible();
    await expect(voicePlan).toContainText(/1\.6초 부족.*8초 클립 2개.*1\.6초만 남기고 6\.4초/);
    await expect(plan).toContainText(/1초 부족/);
    await expect(total).toBeVisible();
    await expect(page.getByText('입력한 장면의 계획 9초보다 0.6초 깁니다.')).toBeVisible();
    await expect(page.getByRole('link', { name: '대본에서 장면 길이 고치기' })).toHaveAttribute('href', new RegExp(`/contents/edit/?\\?id=${id}$`));
    await expectNoOverflow(page);
    await page.reload();
    await expect(page.getByRole('heading', { name: '장면 7 · 9초' })).toBeVisible();
    await expect(voice).toHaveValue('9.6');
    await expect(longer).toBeVisible();
    await expect(total).toBeVisible();
    await select(8);
    await expect(voice).toHaveValue('');
    await expect(total).toBeVisible();
    expect(writes).toEqual([]);
  });

  test(`제작 경로별 문구와 저장한 원문을 공백과 줄바꿈까지 그대로 복사한다 · ${width}px`, async ({ page }) => {
    await page.setViewportSize({ width, height: 800 });
    const original = {
      imagePrompt: '  지구  위의 위성  \n  태양 전지판  ',
      videoPrompt: '  위성이  움직인다.\n\n  카메라는 고정한다.  ',
      narration: '  위성은  어디에 있을까요?\n\n  하늘을 봅니다.  ',
    };
    const { writes } = await savedScenes(page, original);
    const clipboard = await mockClipboard(page);
    const click = (name: string) => page.getByRole('button', { name, exact: true }).click();
    const copy = async (name: string, expected: string) => {
      await click(name);
      await expect.poll(clipboard).toBe(expected);
    };
    const image = page.getByRole('textbox', { name: '시작 이미지 프롬프트' });
    const video = page.getByRole('textbox', { name: '영상 프롬프트', exact: true });
    const direct = 'Google Flow · Vertical 9:16, 8000 ms, no audio.\n' + original.videoPrompt;

    await click('이미지 먼저 만들기');
    await expect(image).toHaveValue(/9:16/);
    expect(await image.inputValue()).toContain(original.imagePrompt);
    await copy('이미지 프롬프트 복사', await image.inputValue());
    await expect(video).toHaveValue(/시작 프레임/);
    expect(await video.inputValue()).toContain(direct);
    await copy('영상 프롬프트 복사', await video.inputValue());

    const still = '  새벽  하늘\n  중앙에 위성  ';
    const motion = '  첫 프레임 유지  \n\n  오른쪽으로 이동  ';
    await image.fill(still);
    await video.fill(motion);
    await copy('이미지 프롬프트 복사', still);
    await copy('영상 프롬프트 복사', motion);
    await click('텍스트로 영상 만들기');
    await expect(video).toHaveValue(direct);
    await copy('영상 프롬프트 복사', direct);
    const edited = '  바다  위로\n\n  천천히 이동한다.  ';
    await video.fill(edited);
    await copy('영상 프롬프트 복사', edited);

    await page.getByText('저장한 원문 확인 및 복사', { exact: true }).click();
    await copy('이미지 설명 원문 복사', original.imagePrompt);
    await copy('영상 설명 원문 복사', original.videoPrompt);
    await copy('저장한 내레이션 복사', original.narration);
    await expect(video).toHaveValue(edited);
    expect(writes).toEqual([]);
  });

  test(`목소리를 넣을 장면은 받은 문구를 그대로 복사하고 고친 글만 검사한다 · ${width}px`, async ({ page }) => {
    await page.setViewportSize({ width, height: 800 });
    const narration = '"정확도: 3.5%", 왜 그럴까요?';
    const text = `Muse · Vertical 9:16, 8000 ms, with Korean voice-over.\n위성을 따라간다\n---\n${narration}\n---\nNo logos.`;
    const { writes } = await savedScenes(page, { imagePrompt: null, videoPrompt: '위성을 따라간다', narration },
      { MUSE: { audio: true, problem: null, text } });
    const clipboard = await mockClipboard(page);
    const video = page.getByRole('textbox', { name: '영상 프롬프트', exact: true });
    const copy = page.getByRole('button', { name: '영상 프롬프트 복사', exact: true });
    await expect(page.getByText(/내레이션을 읽는 목소리를 넣어 만드세요/)).toBeVisible();
    await expect(page.getByText(/무음으로/)).toHaveCount(0);
    await copy.click();
    await expect.poll(clipboard).toBe(text);
    await video.fill(text + ' 천천히');
    await expect(copy).toBeDisabled();
    await expectNoOverflow(page);
    await page.getByRole('button', { name: '받은 문구로 되돌리기' }).click();
    await expect(video).toHaveValue(text);
    await expect(copy).toBeEnabled();
    await page.getByRole('button', { name: '장면 2', exact: true }).click();
    await expect(page.getByText(/무음으로 만드세요/)).toBeVisible();
    await expect(page.getByText(/목소리를 넣어/)).toHaveCount(0);
    expect(writes).toEqual([]);
  });

  test(`목소리를 넣을 장면에 설명이 없으면 대본에 먼저 저장하게 한다 · ${width}px`, async ({ page }) => {
    await page.setViewportSize({ width, height: 800 });
    const problem = '장면에 영상 또는 이미지 설명을 적어 주세요';
    const { writes } = await savedScenes(page, { imagePrompt: null, videoPrompt: null, narration: '하늘을 봅니다.' },
      { MUSE: { audio: true, text: null, problem } });
    await expect(page.getByText(problem, { exact: true })).toBeVisible();
    await expect(page.getByText(/이 장면의 영상 설명을 먼저 저장하세요/)).toBeVisible();
    await expect(page.getByRole('textbox', { name: '영상 프롬프트', exact: true })).toHaveCount(0);
    await expect(page.getByRole('button', { name: '프롬프트 복사하고 Muse 열기' })).toBeDisabled();
    await expectNoOverflow(page);
    await expect(page.getByRole('link', { name: '대본에서 영상 설명 저장하기' }))
      .toHaveAttribute('href', new RegExp(`/contents/edit/?\\?id=${id}$`));
    expect(writes).toEqual([]);
  });

  test(`장면 영상의 목소리를 쓰면 Flow에 프롬프트가 없는 이유를 보이고 Muse로 바꿔 받는다 · ${width}px`, async ({ page }) => {
    await page.setViewportSize({ width, height: 800 });
    const problem = 'Google Flow 프롬프트는 목소리를 넣지 않습니다. 이 장면의 도구를 Muse로 바꿔 주세요';
    const text = 'Muse · Vertical 9:16, 8000 ms, with Korean voice-over.\n위성\n---\n하늘을 봅니다.\n---\nNo logos.';
    const { writes, scenes } = await savedScenes(page, { imagePrompt: null, videoPrompt: null, narration: '하늘을 봅니다.' }, {
      GOOGLE_FLOW: { audio: false, text: null, problem }, MUSE: { audio: true, text, problem: null },
    });
    const clipboard = await mockClipboard(page);
    const video = page.getByRole('textbox', { name: '영상 프롬프트', exact: true });
    await expect(page.getByText(problem, { exact: true })).toBeVisible();
    await expect(page.getByRole('button', { name: '프롬프트 복사하고 Flow 열기' })).toBeDisabled();
    // 내레이션이 없는 무음 초안을 대신 만들게 하지 않는다.
    await expect(video).toHaveCount(0);
    await expect(page.getByText(/무음으로 만드세요/)).toHaveCount(0);
    await expect(page.getByRole('link', { name: /직접 열기/ })).toHaveCount(0);
    await expectNoOverflow(page);

    await page.getByRole('combobox', { name: '이 장면의 영상 도구' }).selectOption('MUSE');
    await page.getByRole('button', { name: '이 장면에 적용' }).click();
    await expect(video).toHaveValue(text);
    await expect(page.getByText(problem, { exact: true })).toHaveCount(0);
    await expect(page.getByText(/내레이션을 읽는 목소리를 넣어 만드세요/)).toBeVisible();
    await expect(page.getByRole('button', { name: '프롬프트 복사하고 Muse 열기' })).toBeEnabled();
    await page.getByRole('button', { name: '영상 프롬프트 복사', exact: true }).click();
    await expect.poll(clipboard).toBe(text);
    expect(writes).toEqual([`PUT /api/v1/revisions/${revisionId}/scenes/${scenes[0].sceneId}/video-tool`]);
  });

  test(`클립보드 거부 후 편집한 영상 문구를 직접 선택하고 다시 복사한다 · ${width}px`, async ({ page }) => {
    await page.setViewportSize({ width, height: 800 });
    const { writes } = await savedScenes(page);
    const clipboard = await mockClipboard(page, true);
    const video = page.getByRole('textbox', { name: '영상 프롬프트', exact: true });
    const copy = page.getByRole('button', { name: '영상 프롬프트 복사', exact: true });
    const failure = page.getByRole('status').filter({ hasText: /직접 선택해 복사하거나 다시 시도/ });
    const edited = '  위성을  따라가며\n\n  지구를 비춘다.  ';
    await video.fill(edited);
    await copy.click();
    await expect(failure).toBeVisible();
    expect(await clipboard()).toBe('');
    await expect(video).toHaveValue(edited);
    await video.selectText();
    expect(await video.evaluate((field: HTMLTextAreaElement) =>
      field.value.slice(field.selectionStart, field.selectionEnd))).toBe(edited);
    await expectNoOverflow(page);

    await copy.click();
    await expect(page.getByText('복사했습니다.', { exact: true })).toBeVisible();
    await expect(failure).toHaveCount(0);
    expect(await clipboard()).toBe(edited);
    expect(writes).toEqual([]);
  });

  test(`도구별 클립 길이를 저장 없이 비교하고 영상 프롬프트를 유지한다 · ${width}px`, async ({ page }) => {
    await page.setViewportSize({ width, height: 800 });
    const { writes } = await savedScenes(page);
    const click = (name: string) => page.getByRole('button', { name, exact: true }).click();
    const length = page.getByLabel('모델에서 확인한 클립 길이(초)');
    const video = page.getByRole('textbox', { name: '영상 프롬프트', exact: true });
    const edited = '지구에서 위성을 향해 천천히 이동한다';
    const readingPlan = page.getByRole('group', { name: '예상 낭독 기준' });

    await expect(page.getByText('8초 클립으로 장면 8초 맞추기')).toBeVisible();
    await expect(readingPlan).toContainText('예상 낭독 13초');
    await expect(readingPlan).toContainText(/한 클립으로는 5초 부족.*클립 2개.*5초만 남기고 3초/);
    await video.fill(edited);
    await length.fill('6');
    await expect(readingPlan).toContainText(/클립 3개.*1초만 남기고 5초/);
    await click('Muse 길이 비교');
    await expect(length).toHaveValue('');
    await length.fill('10');
    await expect(readingPlan).toContainText(/클립 2개.*3초만 남기고 7초/);
    await expect(video).toHaveValue(edited);
    await expectNoOverflow(page);

    await click('Google Flow 길이 비교');
    await expect(length).toHaveValue('6');
    await expect(video).toHaveValue(edited);
    await click('장면 2');
    await expect(page.getByText('Muse · 앱 허용 범위 4초~30초')).toBeVisible();
    await length.fill('8');
    await expect(page.getByText(/클립 1개로.*5초만 남기고 3초/)).toBeVisible();
    await expectNoOverflow(page);
    expect(writes).toEqual([]);
  });

  test(`저장한 장면의 두 제작 경로와 클립 계획 · ${width}px`, async ({ page, context }) => {
    await page.setViewportSize({ width, height: 800 });
    const opened: string[] = [];
    await context.route(/^https:/, route => {
      opened.push(route.request().url());
      return route.fulfill({ contentType: 'text/html', body: '<title>가짜 도구</title>' });
    });
    await context.grantPermissions(['clipboard-read', 'clipboard-write']);
    const clipboard = () => page.evaluate(() => navigator.clipboard.readText());
    const { writes, scenes } = await savedScenes(page);
    const click = (name: string) => page.getByRole('button', { name, exact: true }).click();
    const video = page.getByRole('textbox', { name: '영상 프롬프트', exact: true });
    await click('저장한 내레이션 복사');
    await expect.poll(clipboard).toBe(scenes[0].narration);
    await click('이미지 먼저 만들기');
    await click('이미지 프롬프트 복사');
    await expect.poll(clipboard).toContain('9:16');
    expect(await clipboard()).toContain('푸른 지구 위의 GPS 위성');
    expect(await clipboard()).not.toContain('달 표면');
    await expectNoOverflow(page);
    await click('영상 프롬프트 복사');
    await expect.poll(clipboard).toContain('시작 프레임');
    expect(await clipboard()).toContain('카메라가 궤도를 따라 이동한다');
    await click('텍스트로 영상 만들기');
    await expect(video).not.toHaveValue(/시작 프레임/);
    await video.fill('위성에서 지구 쪽으로 천천히 이동한다');
    await click('프롬프트 복사하고 Flow 열기');
    await expect.poll(() => opened).toEqual([flow]);
    await page.bringToFront();
    expect(await clipboard()).toBe('위성에서 지구 쪽으로 천천히 이동한다');
    await expect(page.getByText(scenes[0].narration, { exact: true })).toBeVisible();
    const picker = page.getByRole('combobox', { name: '이 장면의 영상 도구' });
    await picker.selectOption('MUSE');
    await expect(page.getByText('프롬프트 복사하고 Flow 열기')).toBeDisabled();
    await click('이 장면에 적용');
    await expect(video).toHaveValue(/^Muse/);
    await expect(page.getByText('Muse · 앱 허용 범위 4초~30초')).toBeVisible();
    await click('장면 7');
    await expect(picker.locator('option[value="GOOGLE_FLOW"]')).toBeDisabled();
    await expect(page.getByText(/한 클립으로는 1초 부족/)).toContainText('클립 2개');
    await expect(page.getByText(/한 클립으로는 1초 부족/)).toContainText('1초만 남기고 7초');
    await page.getByLabel('모델에서 확인한 클립 길이(초)').fill('6');
    await expect(page.getByText(/한 클립으로는 3초 부족/)).toBeVisible();
    await expectNoOverflow(page);
    expect(writes).toEqual([`PUT /api/v1/revisions/${revisionId}/scenes/${scenes[0].sceneId}/video-tool`]);
  });
}
