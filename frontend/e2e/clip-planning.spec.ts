import { expect, test, type Page } from '@playwright/test';
import { expectNoOverflow } from './support';

const id = '4e2d9881-1111-4222-8333-444455556666';
const revisionId = '4e2d9881-2222-4222-8333-444455556666';
const flow = 'https://labs.google/fx/tools/flow';
const tools = [
  { tool: 'GOOGLE_FLOW', name: 'Google Flow', openUrl: flow, maxDurationMs: 8000 },
  { tool: 'MUSE', name: 'Muse', openUrl: 'https://www.meta.ai/', maxDurationMs: 30000 },
].map(tool => ({ ...tool, aspectRatios: ['9:16'], enabled: true, manual: true, minDurationMs: 4000 }));

async function savedScenes(page: Page) {
  const scenes = [8, 5, 7, 7, 7, 7, 9, 9, 9, 5, 6].map((seconds, index) => ({
    sceneId: `4e2d9881-3333-4222-8333-${String(index + 1).padStart(12, '0')}`,
    durationMs: seconds * 1000, seq: index + 1,
    imagePrompt: index ? '다른 장면의 달' : '푸른 지구 위의 GPS 위성',
    videoPrompt: index ? '달 표면으로 이동' : '카메라가 궤도를 따라 이동한다',
    caption: index ? '달' : 'GPS는 어떻게 작동할까',
    narration: index ? '이어서 살펴봅니다.' : '위성 신호로 위치를 계산한다. '.repeat(5).trim(),
  }));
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
    const tool = scene.seq === 1 && !version ? tools[0] : tools[1];
    return route.fulfill({ headers: { ETag: `"1-${version}"` }, json: {
      selection: { tool: tool.tool, sceneId: scene.sceneId, version, settingsVersion: 1 },
      audio: false, durationMs: scene.durationMs, aspectRatio: '9:16', problem: null,
      text: `${tool.name} · Vertical 9:16, ${scene.durationMs} ms, no audio.\n${scene.videoPrompt}`,
    } });
  });
  await page.goto(`/scene-videos?id=${id}`);
  await expect(page.getByText('장면 11개 · 전체 계획 79초')).toBeVisible();
  return { writes, scenes };
}

for (const width of [360, 1280]) {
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
