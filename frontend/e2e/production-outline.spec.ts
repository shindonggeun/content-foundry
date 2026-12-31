import { randomUUID } from 'node:crypto';
import { expect, test, type Page } from '@playwright/test';
import type { Content } from '../src/api/conversations';
import { chooseVoiceSource, expectNoOverflow, newSlug, openLoggedIn } from './support';

async function openPaste(page: Page, voiceSource: 'APP_SPEECH' | 'SCENE_VIDEO' = 'APP_SPEECH') {
  await openLoggedIn(page, '/scripts');
  const session = await page.request.get('/api/v1/auth/session');
  const { csrfToken } = await session.json();
  async function create(path: string, data?: object) {
    const response = await page.request.post('/api/v1/' + path, {
      headers: { 'X-CSRF-Token': csrfToken, 'Idempotency-Key': randomUUID() }, data,
    });
    expect(response.status()).toBe(201);
    return response.json();
  }
  const { channelId } = await create('channels', { slug: newSlug(), locale: 'ko-KR', zoneId: 'Asia/Seoul' });
  // 제작안의 지시로 초안을 채우는 것은 앱 음성을 쓰는 채널이다. 영상의 목소리를 쓰면 저장한 설명으로만 만든다.
  await chooseVoiceSource(page, channelId, voiceSource);
  const { topicId } = await create(`channels/${channelId}/topics`, { title: '지구 관측' });
  const { contentId } = await create(`topics/${topicId}/contents`);
  await page.reload();
  await page.getByRole('combobox', { name: '채널', exact: true }).selectOption(channelId);
  await page.getByRole('combobox', { name: '소재', exact: true }).selectOption(contentId);
  await page.getByRole('button', { name: '대본 붙여넣기', exact: true }).click();
  return contentId;
}

const durations = [8, 5, 5, 6, 8, 6, 9, 9, 9, 7, 7];
const time = (n: number) => new Date(n * 1000).toISOString().slice(14, 19);
const narration = (n: number) => `관측 지점 ${n}에서 지구를 봅니다.\n바다가 보입니다.`;
const common = '9:16 · 1080×1920 · 30fps · 목표 79초\n남색과 금빛을 사용하고 위성 디자인을 동일하게 유지한다.';
const visual = (n: number) => `푸른 바다 위의 위성 ${n}호를 따라 카메라가 이동한다.`;
const outline = [
  '## 제목 후보', '- 우주에서 바라본 지구', '- ' + '띄어쓰기없는긴제목'.repeat(8), '## 공통 제작 지침', common,
  ...durations.map((seconds, index) => {
    const start = durations.slice(0, index).reduce((a, b) => a + b, 0);
    return [
      `### SCENE ${String(index + 1).padStart(2, '0')} | ${time(start)}~${time(start + seconds)}`,
      `**나레이션:** ${narration(index + 1)}`, `**영상:** ${visual(index + 1)}`, `**강조 자막:** 관측점 ${index + 1}번`,
      `**효과음 및 전환:** 바람 소리 ${index + 1}번 · 전환 ${index + 1}번`,
    ].join('\n');
  }),
].join('\n\n');

for (const width of [360, 1280]) {
  test(`제작안 ${width}px · 원문을 보존하고 계획 시간과 읽을 문장만 대본에 반영한다`, async ({ page }) => {
    await page.setViewportSize({ width, height: 800 });
    const contentId = await openPaste(page);
    const raw = page.getByRole('textbox', { name: '대본 원문', exact: true });
    const preview = page.getByRole('region', { name: '제작안 미리보기' });
    await raw.fill('SCENE 01 | 00:00~\n영상: 하늘\nSCENE 01 | 00:08~00:10\n내레이션: 달');
    await expect(preview.getByRole('status')).toBeVisible();
    await expect(preview.getByText('확인된 계획 시간')).toBeVisible();
    if (width === 360) {
      await raw.selectText();
      await raw.evaluate((field, source) => {
        const clipboardData = new DataTransfer();
        clipboardData.setData('text/plain', source);
        field.dispatchEvent(new ClipboardEvent('paste', { bubbles: true, cancelable: true, clipboardData }));
      }, outline.replaceAll('\n', '\r\n'));
    } else await raw.fill(outline);
    await expect(preview.getByText('79초', { exact: true })).toBeVisible();
    await expect(preview.getByText('전체 추정 낭독 시간')).toBeVisible();
    await expect(preview.getByText('우주에서 바라본 지구')).toBeVisible();
    await preview.getByText('공통 제작 지침').click();
    await expect(preview.getByText('9:16 · 1080×1920 · 30fps')).toBeVisible();
    await preview.getByText('연출 정보', { exact: true }).first().click();
    await expect(preview.getByText('바람 소리').first()).toBeVisible();
    await expect(preview.getByRole('heading', { name: /^장면 / })).toHaveCount(11);
    await expectNoOverflow(page);
    const title = page.getByRole('textbox', { name: '대본 제목', exact: true });
    await expect(title).toHaveValue('지구 관측');
    await title.fill('먼저 적은 제목');
    await page.reload();
    await expect(title).toHaveValue('먼저 적은 제목');
    const candidate = preview.getByRole('button', { name: '제목으로 사용 · 우주에서 바라본 지구', exact: true });
    await candidate.click();
    await expect(candidate).toHaveAttribute('aria-pressed', 'true');
    await expect(title).toHaveValue('우주에서 바라본 지구');
    await expectNoOverflow(page);
    await preview.getByRole('button', { name: '다음 · 장면 검토하기' }).click();
    await expect(title).toHaveCount(1);
    await expect(title).toBeFocused();
    await expect(title).toHaveValue('우주에서 바라본 지구');
    const firstScene = page.getByRole('group', { name: '장면 1', exact: true });
    await expect(firstScene.getByText('장면 길이 8초')).toBeVisible();
    await expect(firstScene.getByRole('textbox')).toHaveCount(1);
    await title.fill('내가 정한 제목');
    await page.reload();
    await expect(raw).toHaveValue(outline);
    await expect(title).toHaveValue('내가 정한 제목');
    await expect(preview.getByText('79초', { exact: true })).toBeVisible();
    const saved = page.waitForResponse(response => response.request().method() === 'PATCH' &&
      new URL(response.url()).pathname === `/api/v1/contents/${contentId}`);
    await page.getByRole('button', { name: '새 버전으로 저장', exact: true }).click();
    const response = await saved;
    expect(response.status()).toBe(200);
    expect(response.request().postDataJSON()).toEqual({
      title: '내가 정한 제목',
      scenes: durations.map((seconds, i) => ({
        narration: narration(i + 1), caption: narration(i + 1), durationMs: seconds * 1000,
        imagePrompt: null, videoPrompt: null,
      })),
    });
    const revision = await page.request.get(`/api/v1/contents/${contentId}/revisions/1`);
    expect(revision.status()).toBe(200);
    expect((await revision.json()).scenes).toMatchObject(durations.map((seconds, i) => ({
      narration: narration(i + 1), durationMs: seconds * 1000,
    })));
    await expect(raw).toHaveValue(outline);
    await expectNoOverflow(page);

    await page.getByRole('link', { name: '장면 영상 만들기', exact: true }).click();
    await expect(page).toHaveURL(url => url.pathname.startsWith('/scene-videos') && url.searchParams.get('id') === contentId);
    const imported = page.getByRole('region', { name: '가져온 제작안', exact: true });
    const field = page.getByRole('textbox', { name: '영상 프롬프트', exact: true });
    async function expectScene(n: number) {
      await expect(imported.getByText(`장면 ${String(n).padStart(2, '0')}`, { exact: true })).toBeVisible();
      await expect(imported.getByText(visual(n), { exact: true })).toBeVisible();
      await expect(imported.getByText(`관측점 ${n}번`, { exact: true })).toBeVisible();
      await expect(imported.getByText(`바람 소리 ${n}번 · 전환 ${n}번`, { exact: true })).toBeVisible();
      await expect(page.getByText('가져온 제작안의 공통 지침과 이 장면의 영상 지시로 채웠습니다.')).toBeVisible();
      await expect(page.getByText('장면에 영상 또는 이미지 설명을 적어 주세요')).toHaveCount(0);
      await expect(page.getByRole('link', { name: 'Muse 직접 열기 (새 탭)', exact: true })).toBeVisible();
      const text = await field.inputValue();
      expect(text).toContain(common);
      expect(text).toContain(`이 장면의 계획 시간은 ${durations[n - 1]}초다.`);
      for (let i = 1; i <= 11; i++) {
        if (i === n) expect(text).toContain(visual(i));
        else expect(text).not.toContain(visual(i));
      }
      await expect(page.getByRole('button', { name: '영상 프롬프트 복사', exact: true })).toBeEnabled();
      await expectNoOverflow(page);
    }
    await expectScene(1);
    const titles = page.getByRole('region', { name: '게시 준비 · 제목 후보', exact: true });
    await expect(titles.getByRole('listitem')).toHaveCount(2);
    await expect(titles.getByText('우주에서 바라본 지구', { exact: true })).toBeVisible();
    await expect(titles.getByRole('button', { name: '제목 복사 · 우주에서 바라본 지구', exact: true })).toBeEnabled();
    await expect(titles.getByText('대본 제목', { exact: true })).toHaveCount(0);
    await imported.getByText('공통 제작 지침', { exact: true }).click();
    await expect(imported.getByText('9:16 · 1080×1920 · 30fps')).toBeVisible();
    await expectNoOverflow(page);
    await page.reload();
    await expectScene(1);
    await page.getByRole('button', { name: '장면 7', exact: true }).click();
    await expectScene(7);
  });
}

for (const width of [360, 1280]) {
  test(`영상의 목소리 ${width}px · 제작안 지시를 검토해 설명으로 저장하고 내레이션을 읽는 프롬프트를 복사한다`, async ({ page, context }) => {
    await context.grantPermissions(['clipboard-read', 'clipboard-write']);
    await page.setViewportSize({ width, height: 800 });
    const contentId = await openPaste(page, 'SCENE_VIDEO');
    await page.getByRole('textbox', { name: '대본 원문', exact: true }).fill([
      '## 공통 제작 지침', '1080×1920 · 30fps', '남색과 금빛을 사용한다.',
      '### SCENE 01 | 00:00~00:08', '**나레이션:** 지구를 봅니다.', '**영상:** 푸른 바다 위를 난다.',
      '### SCENE 02 | 00:08~00:14', '**나레이션:** 별을 봅니다.', '**영상:** 별자리를 3× 확대한다.',
    ].join('\n'));
    await page.getByRole('button', { name: '다음 · 장면 검토하기' }).click();
    await page.getByRole('button', { name: '새 버전으로 저장', exact: true }).click();
    await page.getByRole('link', { name: '장면 영상 만들기', exact: true }).click();

    const panel = page.getByRole('region', { name: '제작안 지시를 장면 설명으로 저장', exact: true });
    const field = page.getByRole('textbox', { name: '영상 프롬프트', exact: true });
    await expect(field).toHaveCount(0);
    await panel.getByRole('button', { name: '장면 설명 2개 검토하기', exact: true }).click();
    await expect(panel.getByRole('listitem').filter({ hasText: '1080×1920 · 30fps' })).toContainText('쓸 수 없는 글자가 있습니다: × ·');
    const second = panel.getByRole('textbox', { name: '장면 2 설명', exact: true });
    await expect(second).toHaveValue('남색과 금빛을 사용한다. 별자리를 3× 확대한다.');
    await expect(second).toHaveAccessibleDescription(/쓸 수 없는 글자가 있습니다: ×/);
    const save = panel.getByRole('button', { name: '장면 설명 2개 저장', exact: true });
    await expect(save).toBeDisabled();
    await expectNoOverflow(page);
    await second.fill('남색과 금빛을 사용한다. 별자리를 세 배로 확대한다.');
    await save.click();
    await expect(page.getByText('장면 2개의 설명을 새 대본 버전으로 저장했습니다.')).toBeFocused();
    await expect(panel).toHaveCount(0);
    await expect(page.getByText(/· 대본 버전 2$/)).toBeVisible();

    const copy = page.getByRole('button', { name: '영상 프롬프트 복사', exact: true });
    for (const [n, visual, spoken] of [
      [1, '푸른 바다 위를 난다.', '지구를 봅니다.'], [2, '별자리를 세 배로 확대한다.', '별을 봅니다.'],
    ] as const) {
      await page.getByRole('button', { name: `장면 ${n}`, exact: true }).click();
      await expect(field).toHaveValue(new RegExp(visual));
      const text = await field.inputValue();
      expect(text).toContain('with Korean voice-over');
      expect(text).toContain('남색과 금빛을 사용한다.');
      expect(text).toContain(spoken);
      await copy.click();
      expect(await page.evaluate(() => navigator.clipboard.readText())).toBe(text);
      await expect(page.getByRole('region', { name: '가져온 제작안', exact: true })).not.toContainText('대본이 바뀌었습니다');
      await expectNoOverflow(page);
    }
    const saved = await (await page.request.get(`/api/v1/contents/${contentId}/revisions/2`)).json();
    expect(saved.scenes).toMatchObject([
      { narration: '지구를 봅니다.', durationMs: 8000, videoPrompt: '남색과 금빛을 사용한다. 푸른 바다 위를 난다.' },
      { narration: '별을 봅니다.', durationMs: 6000, videoPrompt: '남색과 금빛을 사용한다. 별자리를 세 배로 확대한다.' },
    ]);
  });
}

for (const width of [360, 1280]) {
  test(`장면별 연출 ${width}px · 공통 스타일을 유지하고 선택한 장면의 지시만 복사한다`, async ({ page }) => {
    await page.setViewportSize({ width, height: 800 });
    const channelId = randomUUID();
    const contentId = randomUUID();
    const at = '2026-12-30T00:00:00Z';
    const channel = { channelId, slug: 'outline', locale: 'ko-KR', zoneId: 'Asia/Seoul', createdAt: at };
    const content = {
      contentId, channelId, topic: { topicId: randomUUID(), title: '지구 관측' },
      state: 'DRAFT', version: 1, currentRevision: null, createdAt: at, updatedAt: at,
    };
    const responses = new Map<string, unknown>([
      ['/api/v1/auth/session', {
        user: { userId: randomUUID(), loginId: 'local', admin: false }, csrfToken: 'local',
        expiresAt: new Date(Date.now() + 3600000).toISOString(), mfa: { enrolled: false, pending: false, verifiedAt: null },
      }],
      ['/api/v1/channels', { items: [channel], nextCursor: null }],
      [`/api/v1/channels/${channelId}/contents`, { items: [content], nextCursor: null }],
      [`/api/v1/contents/${contentId}`, content],
    ]);
    const unexpected: string[] = [];
    await page.route('**/api/v1/**', route => {
      const request = route.request();
      const path = new URL(request.url()).pathname;
      if (request.method() === 'GET' && responses.has(path)) return route.fulfill({ json: responses.get(path) });
      unexpected.push(request.method() + ' ' + path);
      return route.abort();
    });
    await page.addInitScript(() => {
      let copied = '';
      Object.defineProperty(navigator, 'clipboard', { value: {
        writeText: async (value: string) => { copied = value; },
        readText: async () => copied,
      } });
    });
    await page.goto(`/scripts?channel=${channelId}&id=${contentId}`);
    await page.getByRole('button', { name: '대본 붙여넣기', exact: true }).click();
    const raw = page.getByRole('textbox', { name: '대본 원문', exact: true });
    await raw.fill(outline);
    const preview = page.getByRole('region', { name: '제작안 미리보기' });
    await expect(preview.getByText('79초', { exact: true })).toBeVisible();
    const directions = preview.getByText('연출 정보', { exact: true });
    await expect(directions).toHaveCount(11);

    async function copy(label: string, n: number) {
      const field = preview.getByRole('textbox', { name: label + ' 프롬프트', exact: true });
      const text = await field.inputValue();
      await preview.getByRole('button', { name: label + ' 프롬프트 복사', exact: true }).click();
      expect(await page.evaluate(() => navigator.clipboard.readText())).toBe(text);
      expect(text).toContain(common);
      expect(text).toContain(visual(n));
      if (label === '영상') expect(text).toContain(`이 장면의 계획 시간은 ${durations[n - 1]}초다.`);
      for (let i = 1; i <= 11; i++) if (i !== n) expect(text).not.toContain(visual(i));
      expect(text).not.toMatch(/관측점|바람 소리|전환|관측 지점|우주에서 바라본 지구/);
      return text;
    }

    for (const n of [1, 7, 11]) {
      await directions.nth(n - 1).click();
      await expect(preview.getByText(`관측점 ${n}번`, { exact: true })).toBeVisible();
      await expect(preview.getByText(`바람 소리 ${n}번 · 전환 ${n}번`)).toBeVisible();
      await expect(preview.getByRole('heading', { name: '후반 작업' })).toHaveCount(1);
      expect(await copy('시작 이미지', n)).toContain('참조 이미지');
      expect(await copy('영상', n)).toContain('시작 프레임');
      await expectNoOverflow(page);
      await preview.getByRole('button', { name: '텍스트로 영상 만들기' }).click();
      expect(await copy('영상', n)).not.toContain('시작 프레임');
      await expectNoOverflow(page);
    }
    await expect(raw).toHaveValue(outline);
    expect(unexpected).toEqual([]);
  });
}

async function mockOutlineContents(page: Page) {
  const channelId = randomUUID();
  const at = '2026-12-30T00:00:00Z';
  const channel = { channelId, slug: 'handoff', locale: 'ko-KR', zoneId: 'Asia/Seoul', createdAt: at };
  const session = {
    user: { userId: randomUUID(), loginId: 'writer', admin: false }, csrfToken: 'local',
    expiresAt: new Date(Date.now() + 3600000).toISOString(), mfa: { enrolled: false, pending: false, verifiedAt: null },
  };
  const examples = [
    { title: '새벽 항구', style: '남색 수채화로 통일한다.', first: '등대를 향해 전진한다.', next: '어선을 비춘다.' },
    { title: '가을 숲', style: '금빛 종이 모형을 사용한다.', first: '단풍잎을 따라 내려간다.', next: '다람쥐를 비춘다.' },
  ].map(({ title, style, first, next }) => ({
    contentId: randomUUID(), title, style, first, next,
    source: [
      '## 공통 제작 지침', style,
      '### SCENE 01 | 00:00~00:04', '내레이션: ' + title + '입니다.', '영상: ' + first,
      '### SCENE 02 | 00:04~00:10', '내레이션: 가까이 봅니다.', '영상: ' + next,
    ].join('\n'),
  }));
  const contents: Content[] = examples.map(({ contentId, title }) => ({
    contentId, channelId, topic: { topicId: randomUUID(), title }, createdAt: at, updatedAt: at,
    state: 'DRAFT', version: 1, currentRevision: null,
  }));
  const tools = [{
    tool: 'MUSE', name: 'Muse', enabled: true, manual: true, openUrl: 'https://www.meta.ai/',
    minDurationMs: 4000, maxDurationMs: 30000, aspectRatios: ['9:16'],
  }];
  type SavedScene = { sceneId: string; seq: number; durationMs: number };
  const revisions: { contentId: string; revisionId: string; scenes: SavedScene[] }[] = [];
  const unexpected: string[] = [];
  await page.route('**/api/v1/**', route => {
    const req = route.request();
    const path = new URL(req.url()).pathname;
    const json = (value: unknown) => route.fulfill({ json: value });
    const target = contents.find(item => path === '/api/v1/contents/' + item.contentId);
    if (req.method() === 'GET') {
      if (path === '/api/v1/auth/session') return json(session);
      if (path === '/api/v1/channels') return json({ items: [channel], nextCursor: null });
      if (path === `/api/v1/channels/${channelId}/contents`) return json({ items: contents, nextCursor: null });
      if (target) return json(target);
      if (path === '/api/v1/video-tools') return json(tools);
      const revision = revisions.find(item => path === `/api/v1/contents/${item.contentId}/revisions/1` ||
        path.startsWith(`/api/v1/revisions/${item.revisionId}/`));
      if (revision && path.endsWith('/revisions/1')) return json(revision);
      if (revision && path.endsWith('/scene-videos')) return route.fulfill({ headers: { ETag: '"1"' }, json: {
        revisionId: revision.revisionId, remainingScenes: revision.scenes.length,
        scenes: revision.scenes.map(({ sceneId, seq, durationMs }) => ({ sceneId, seq, durationMs, ready: false, video: null })),
      } });
      const scene = revision?.scenes.find(item => path.endsWith(`/scenes/${item.sceneId}/video-prompt`));
      if (scene) return route.fulfill({ headers: { ETag: '"1-0"' }, json: {
        selection: { sceneId: scene.sceneId, tool: 'MUSE', version: 0, settingsVersion: 1 },
        text: null, problem: '장면에 영상 또는 이미지 설명을 적어 주세요',
        durationMs: scene.durationMs, aspectRatio: '9:16', audio: false,
      } });
    }
    if (req.method() === 'PATCH' && target && !target.currentRevision) {
      expect(req.headers()['if-match']).toBe('"1"');
      expect(req.headers()['x-csrf-token']).toBe(session.csrfToken);
      const { title, scenes } = req.postDataJSON();
      expect(title).toBe(target.topic.title);
      expect(scenes).toMatchObject([
        { narration: title + '입니다.', durationMs: 4000 },
        { narration: '가까이 봅니다.', durationMs: 6000 },
      ]);
      target.version++;
      target.state = 'SCRIPT_READY';
      target.currentRevision = {
        revisionId: randomUUID(), revisionNo: 1, title, sceneCount: scenes.length,
        contentHash: 'a'.repeat(64), createdAt: at,
      };
      revisions.push({
        ...target.currentRevision, contentId: target.contentId,
        scenes: scenes.map((scene: object, index: number) => ({ ...scene, sceneId: randomUUID(), seq: index + 1 })),
      });
      return json(target);
    }
    unexpected.push(req.method() + ' ' + path);
    return route.abort();
  });
  return { channelId, examples, contents, unexpected };
}

for (const width of [360, 1280]) {
  test(`저장한 제작안 ${width}px · 새로고침 후 소재별 첫 장면의 공통 설정과 연출을 복원한다`, async ({ page }) => {
    await page.setViewportSize({ width, height: 800 });
    const { channelId, examples, contents, unexpected } = await mockOutlineContents(page);
    await page.goto(`/scripts?channel=${channelId}&id=${examples[0].contentId}`);
    const topic = page.getByRole('combobox', { name: '소재', exact: true });
    const raw = page.getByRole('textbox', { name: '대본 원문', exact: true });
    const saved = page.getByText('대본 버전 1 · 저장했습니다.', { exact: true });
    for (const item of examples) {
      await topic.selectOption(item.contentId);
      await page.getByRole('button', { name: '대본 붙여넣기', exact: true }).click();
      await raw.fill(item.source);
      await page.getByRole('button', { name: '다음 · 장면 검토하기' }).click();
      await page.getByRole('button', { name: '새 버전으로 저장', exact: true }).click();
      await expect(saved).toBeVisible();
    }
    expect(contents.map(item => item.version)).toEqual([2, 2]);

    for (const item of examples) {
      await topic.selectOption(item.contentId);
      await expect(page).toHaveURL(url => url.searchParams.get('id') === item.contentId);
      await page.reload();
      await expect(topic).toHaveValue(item.contentId);
      await expect(saved).toBeVisible();
      await expect(raw).toHaveValue(item.source);
      const preview = page.getByRole('region', { name: '제작안 미리보기' });
      const firstScene = preview.getByRole('listitem').filter({
        has: page.getByRole('heading', { name: '장면 01', exact: true }),
      });
      await firstScene.getByText('연출 정보', { exact: true }).click();
      for (const name of ['시작 이미지 프롬프트', '영상 프롬프트']) {
        const field = firstScene.getByRole('textbox', { name, exact: true });
        await expect(field).toBeVisible();
        const text = await field.inputValue();
        expect(text).toContain(item.style);
        expect(text).toContain(item.first);
        for (const other of examples) {
          expect(text).not.toContain(other.next);
          if (other !== item) {
            expect(text).not.toContain(other.style);
            expect(text).not.toContain(other.first);
          }
        }
      }
      await expectNoOverflow(page);
    }

    for (const item of examples) {
      await page.goto(`/scene-videos?id=${item.contentId}`);
      const imported = page.getByRole('region', { name: '가져온 제작안', exact: true });
      const field = page.getByRole('textbox', { name: '영상 프롬프트', exact: true });
      for (const [seq, own, sibling] of [[1, item.first, item.next], [2, item.next, item.first]] as const) {
        await page.getByRole('button', { name: `장면 ${seq}`, exact: true }).click();
        await expect(imported.getByText(own, { exact: true })).toBeVisible();
        const text = await field.inputValue();
        expect(text).toContain(item.style);
        expect(text).toContain(own);
        expect(text).not.toContain(sibling);
        for (const other of examples) if (other !== item) {
          for (const value of [other.style, other.first, other.next]) expect(text).not.toContain(value);
          await expect(page.getByText(other.first)).toHaveCount(0);
        }
        await expect(page.getByRole('link', { name: 'Muse 직접 열기 (새 탭)', exact: true })).toBeVisible();
      }
      await expectNoOverflow(page);
    }
    expect(unexpected).toEqual([]);
  });
}
