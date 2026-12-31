import { randomUUID } from 'node:crypto';
import { readFileSync } from 'node:fs';
import { expect, test, type Page } from '@playwright/test';
import { chooseVoiceSource, expectNoOverflow, newSlug, openLoggedIn } from './support';

async function savedScript(page: Page, voiceSource?: 'APP_SPEECH') {
  await openLoggedIn(page);
  const { csrfToken } = await (await page.request.get('/api/v1/auth/session')).json();
  const post = async (path: string, data?: object) => {
    const result = await page.request.post(path, {
      headers: { 'X-CSRF-Token': csrfToken, 'Idempotency-Key': randomUUID() }, data,
    });
    expect(result.status()).toBe(201);
    return result.json();
  };
  const slug = newSlug();
  const { channelId } = await post('/api/v1/channels', {
    name: '별 관측', slug, locale: 'ko-KR', zoneId: 'Asia/Seoul',
  });
  if (voiceSource) await chooseVoiceSource(page, channelId, voiceSource);
  const title = '밤하늘에서 별을 찾는 방법';
  const { topicId } = await post(`/api/v1/channels/${channelId}/topics`, { title });
  const { contentId, version } = await post(`/api/v1/topics/${topicId}/contents`);
  const scenes = [
    { durationMs: 5000, caption: '북쪽 하늘', narration: '먼저 북쪽을 찾습니다.', imagePrompt: '밤하늘의 별자리' },
    { durationMs: 6000, caption: '북극성', narration: '국자 끝의 두 별을 따라갑니다.', videoPrompt: '별 사이로 움직이는 카메라' },
  ];
  const response = await page.request.patch(`/api/v1/contents/${contentId}`, {
    headers: { 'X-CSRF-Token': csrfToken, 'If-Match': `"${version}"` }, data: { title, scenes },
  });
  expect(response.status()).toBe(200);
  return { channelId, contentId };
}

for (const width of [360, 1280]) {
  test(`저장한 대본에서 장면별 도구를 고르고 작업 중인 장면으로 돌아온다 (${width}px)`, async ({ page, context }) => {
    await page.setViewportSize({ width, height: 800 });
    const { channelId, contentId } = await savedScript(page, 'APP_SPEECH');
    await page.goto('/scripts');
    await page.getByRole('combobox', { name: '채널', exact: true }).selectOption(channelId);
    await page.getByRole('combobox', { name: '소재', exact: true }).selectOption(contentId);
    await page.getByRole('link', { name: '장면 영상 만들기', exact: true }).click();
    await expect(page.getByRole('heading', { name: '장면 영상 만들기' })).toBeVisible();
    const scene = (n: number) => page.getByRole('button', { name: `장면 ${n}`, exact: true });
    const tool = page.getByRole('combobox', { name: '이 장면의 영상 도구', exact: true });
    await expect(tool).toHaveValue('MUSE');
    await expectNoOverflow(page);
    await scene(2).click();
    await expect(page.getByText('국자 끝의 두 별을 따라갑니다.', { exact: true })).toBeVisible();
    await tool.selectOption('GOOGLE_FLOW');
    await page.getByRole('button', { name: '이 장면에 적용' }).click();
    const copy = page.getByRole('button', { name: '프롬프트 복사하고 Flow 열기' });
    await expect(copy).toBeEnabled();
    await expectNoOverflow(page);
    // 새 탭으로 여는 외부 요청은 브라우저에서 가로채고 실제 서비스에는 보내지 않는다.
    const opened: string[] = [];
    await context.route(/^https:\/\//, route => {
      opened.push(route.request().url());
      return route.fulfill({ contentType: 'text/html', body: '<title>Test</title>' });
    });
    await context.grantPermissions(['clipboard-read', 'clipboard-write']);
    await copy.click();
    await expect.poll(() => opened).toEqual(['https://labs.google/fx/tools/flow']);
    await page.bringToFront();
    const text = await page.evaluate(() => navigator.clipboard.readText());
    expect(text).toContain('별 사이로 움직이는 카메라');
    expect(text).not.toContain('국자 끝');
    await page.reload();
    await expect(scene(2)).toHaveAttribute('aria-current', 'step');
    await expect(tool).toHaveValue('GOOGLE_FLOW');
    await scene(1).click();
    await expect(tool).toHaveValue('MUSE');
    await page.getByRole('button', { name: '프롬프트 복사하고 Muse 열기' }).click();
    await expect.poll(() => opened.at(-1)).toBe('https://www.meta.ai/');
    await page.bringToFront();
    expect(await page.evaluate(() => navigator.clipboard.readText())).toContain('밤하늘의 별자리');
    await page.getByRole('combobox', { name: '전체 장면의 영상 도구', exact: true }).selectOption('GOOGLE_FLOW');
    await page.getByRole('button', { name: '전체 장면에 적용' }).click();
    await expect(copy).toBeEnabled();
    await page.reload();
    await expect(tool).toHaveValue('GOOGLE_FLOW');
    await expectNoOverflow(page);
  });
}

for (const width of [360, 1280]) {
  test(`가짜 API로 장면별 연결 상태를 갱신하고 영상 미리보기를 다시 시도한다 (${width}px)`, async ({ page }) => {
    await page.setViewportSize({ width, height: 800 });
    const contentId = randomUUID();
    const channelId = randomUUID();
    const revisionId = randomUUID();
    const summary = { revisionId, revisionNo: 1, title: '밤하늘 대본', sceneCount: 2 };
    const scenes = [
      { sceneId: randomUUID(), seq: 1, durationMs: 5000, caption: '북쪽 하늘', narration: '먼저 북쪽을 찾습니다.' },
      { sceneId: randomUUID(), seq: 2, durationMs: 6000, caption: '북극성', narration: '국자 끝의 두 별을 따라갑니다.' },
    ];
    const session = {
      user: { userId: randomUUID(), loginId: 'operator', admin: true },
      csrfToken: 'fake-csrf', expiresAt: new Date(Date.now() + 3_600_000).toISOString(),
      mfa: { enrolled: false, pending: false, verifiedAt: null },
    };
    const content = `/api/v1/contents/${contentId}`;
    const revision = `/api/v1/revisions/${revisionId}`;
    const unlink = `${revision}/scenes/${scenes[1].sceneId}/video`;
    const assets = [randomUUID(), randomUUID()];
    const bytes = readFileSync(new URL('./portrait.mp4', import.meta.url));
    const link = `${revision}/scenes/${scenes[0].sceneId}/video`;
    const linked = [true, false];
    const unlinked = [false, false];
    let heard = { hasAudio: false, voiceChecked: false };
    let voiced = false;
    let version = 3;
    let failPreview = true;
    const writes: string[] = [];

    await page.route(/^https?:\/\//, route => {
      const request = route.request();
      const { origin, pathname } = new URL(request.url());
      if (origin !== 'http://127.0.0.1:3000') return route.abort();
      const videos = () => route.fulfill({
        headers: { ETag: `"${version}"` },
        json: {
          revisionId, remainingScenes: linked.filter(ready => !ready).length, voiceSource: voiced ? 'SCENE_VIDEO' : 'APP_SPEECH',
          scenes: scenes.map(({ sceneId, seq, durationMs }, index) => ({
            sceneId, seq, durationMs, ready: linked[index], remake: unlinked[index] && !linked[index], video: linked[index] ? {
              assetId: assets[index], tool: 'MUSE', visibleWatermark: false,
              width: 180, height: 320, durationMs: 45000, ...heard, includeSourceAudio: voiced && heard.voiceChecked,
            } : null,
          })),
        },
      });
      if (request.method() !== 'GET') {
        const headers = request.headers();
        writes.push(`${request.method()} ${pathname} ${headers['if-match']} ${headers['x-csrf-token']}`);
        if (request.method() === 'PUT' && pathname === link) {
          const { hasAudio, voiceChecked, ...video } = request.postDataJSON();
          expect(video).toEqual({
            assetId: assets[0], tool: 'MUSE', visibleWatermark: false, width: 180, height: 320, durationMs: 45000,
          });
          heard = { hasAudio, voiceChecked };
        } else if (request.method() === 'DELETE' && pathname === unlink) {
          linked[1] = false;
          unlinked[1] = true;
        } else return route.abort();
        version++;
        return videos();
      }
      if (!pathname.startsWith('/api/')) return route.continue();
      if (pathname === '/api/v1/auth/session') return route.fulfill({ json: session });
      if (pathname === content) return route.fulfill({ json: { contentId, channelId, currentRevision: summary } });
      if (pathname === `${content}/revisions/1`) return route.fulfill({ json: { ...summary, contentId, scenes } });
      if (pathname === '/api/v1/video-tools') return route.fulfill({ json: [{
        tool: 'MUSE', name: 'Muse', enabled: true, manual: true, openUrl: null,
        minDurationMs: 1000, maxDurationMs: 10000, aspectRatios: ['9:16'],
      }] });
      const scene = scenes.find(item => pathname === `${revision}/scenes/${item.sceneId}/video-prompt`);
      if (scene) return route.fulfill({
        headers: { ETag: '"1-0"' },
        json: {
          selection: { sceneId: scene.sceneId, tool: 'MUSE', version: 0, settingsVersion: 1 },
          text: '별이 빛나는 밤', problem: null, durationMs: scene.durationMs, aspectRatio: '9:16', audio: voiced,
        },
      });
      if (pathname === `${revision}/scene-videos`) return videos();
      const index = assets.findIndex(id => pathname === `/api/v1/assets/${id}/content`);
      if (index < 0) return route.fulfill({ status: 404, json: { code: 'RESOURCE_NOT_FOUND', details: [] } });
      if (index === 1 && failPreview) return route.fulfill({ status: 503, body: '' });
      // 브라우저의 일부 구간 요청에도 저장소에 있는 45초 세로 영상으로만 답한다.
      const range = /^bytes=(\d+)-(\d*)$/.exec(request.headers().range ?? '');
      const first = Number(range?.[1] ?? 0);
      const last = Math.min(Number(range?.[2] || bytes.length - 1), bytes.length - 1);
      return route.fulfill({
        status: range ? 206 : 200, contentType: 'video/mp4', body: bytes.subarray(first, last + 1),
        headers: { 'Accept-Ranges': 'bytes', ...(range ? { 'Content-Range': `bytes ${first}-${last}/${bytes.length}` } : {}) },
      });
    });

    await page.goto(`/scene-videos?id=${contentId}`);
    const nav = page.getByRole('navigation', { name: '장면 목록' });
    const button = (seq: number) => nav.getByRole('button', { name: `장면 ${seq}`, exact: true });
    const preview = (seq: number) => page.getByLabel(`장면 ${seq} 연결 영상`, { exact: true });
    const details = page.locator('section[aria-labelledby="scene-details"]');
    await expect(nav).toContainText('남은 장면 1개');
    await expect(button(1)).toContainText('가져옴');
    await expect(button(2)).toContainText('만들 차례');
    await expect(nav.getByText(/다시 만들 장면/)).toHaveCount(0);
    await expect(details.getByText(scenes[0].caption, { exact: true })).toBeVisible();
    await expect(details.getByText(scenes[0].narration, { exact: true })).toBeVisible();
    await expect(preview(1)).toBeVisible();
    await expect(preview(1)).toHaveJSProperty('duration', 45);
    await expectNoOverflow(page);

    await button(2).click();
    await expect(details.getByText(scenes[1].caption, { exact: true })).toBeVisible();
    await expect(details.getByText(scenes[1].narration, { exact: true })).toBeVisible();
    await expect(preview(1)).toHaveCount(0);
    await expect(preview(2)).toHaveCount(0);
    linked[1] = true;
    version++;
    await page.getByRole('button', { name: '최신 상태 불러오기', exact: true }).click();
    await expect(button(2)).toContainText('가져옴');
    await expect(nav).toContainText('남은 장면 0개');
    const failure = page.getByText('연결 영상을 재생할 수 없습니다.', { exact: true });
    await expect(failure).toBeVisible();
    await expectNoOverflow(page);
    failPreview = false;
    await page.getByRole('button', { name: '미리보기 다시 시도', exact: true }).click();
    await expect(preview(2)).toBeVisible();
    await expect(preview(2)).toHaveJSProperty('duration', 45);
    await expect(failure).toHaveCount(0);
    await preview(2).evaluate((video: HTMLVideoElement) => video.play());
    await expect.poll(() => preview(2).evaluate((video: HTMLVideoElement) => video.currentTime)).toBeGreaterThan(0);
    await page.reload();
    await expect(button(2)).toHaveAttribute('aria-current', 'step');
    await expect(nav).toContainText('남은 장면 0개');
    await expect(preview(2)).toHaveAttribute('src', `/api/v1/assets/${assets[1]}/content`);
    await expectNoOverflow(page);
    expect(writes).toEqual([]);

    const remake = page.getByRole('button', { name: '이 장면 다시 만들기', exact: true });
    page.once('dialog', dialog => dialog.dismiss());
    await remake.click();
    await expect(preview(2)).toBeVisible();
    expect(writes).toEqual([]);
    page.once('dialog', dialog => dialog.accept());
    await remake.click();
    await expect(details.getByText(/^장면 2의 영상 연결을 풀어/)).toBeVisible();
    await expect(details.getByRole('heading', { name: /^장면 2/ })).toBeFocused();
    await expect(nav).toContainText('남은 장면 1개');
    await expect(button(2)).toContainText('다시 만들기');
    await expect(nav.getByText(/^이 가운데 다시 만들 장면 1개\(장면 2\) · 영상 연결을 푼 뒤/)).toBeVisible();
    await expect(remake).toHaveCount(0);
    await expectNoOverflow(page);
    await page.reload();
    await expect(nav).toContainText('남은 장면 1개');
    await expect(button(1)).toContainText('가져옴');
    await expect(button(2)).toContainText('다시 만들기');
    await expect(preview(2)).toHaveCount(0);
    expect(writes).toEqual([`DELETE ${unlink} "4" fake-csrf`]);

    // 음성 방식만 바뀌어 ETag 가 같아도 연결한 영상의 목소리를 확인하게 한다.
    await button(1).click();
    await expect(preview(1)).toHaveJSProperty('muted', true);
    const voice = details.getByRole('group', { name: '목소리 확인', exact: true });
    await expect(voice).toHaveCount(0);
    voiced = true;
    await page.getByRole('button', { name: '최신 상태 불러오기', exact: true }).click();
    await expect(preview(1)).toHaveJSProperty('muted', false);
    await expect(nav).toContainText('목소리를 확인할 장면 1개');
    await expect(button(1)).toContainText('목소리 확인 전');
    await expect(voice).toContainText(scenes[0].narration);
    const save = voice.getByRole('button', { name: '목소리 확인 저장', exact: true });
    await expect(save).toBeDisabled();
    await voice.getByRole('combobox', { name: '영상의 목소리', exact: true }).selectOption({ label: '듣고 확인함 · 내레이션과 같음' });
    await expectNoOverflow(page);
    await save.click();
    await expect(details.getByText(/^장면 1 · 목소리를 확인했습니다/)).toBeVisible();
    await expect(details.getByRole('heading', { name: /^장면 1/ })).toBeFocused();
    await expect(button(1)).not.toContainText('목소리 확인 전');
    await expect(nav).not.toContainText('목소리를 확인할 장면');
    await expectNoOverflow(page);
    expect(writes).toEqual([`DELETE ${unlink} "4" fake-csrf`, `PUT ${link} "5" fake-csrf`]);
  });
}
