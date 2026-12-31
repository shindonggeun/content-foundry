import { createHash, randomUUID } from 'node:crypto';
import { expect, test, type Page } from '@playwright/test';
import type { Content } from '../src/api/conversations';
import { expectNoOverflow, fakeClock, newSlug, openLoggedIn } from './support';

// ffmpeg의 16×24 단색 영상 1프레임. 외부 파일이나 음원 없이 브라우저 디코딩을 확인한다.
const samples = [
  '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',
];
const video = (name: string, index: number) => ({
  name, mimeType: 'video/mp4', buffer: Buffer.from(samples[index], 'base64'),
});

const scenes = [
  { durationMs: 5000, caption: '북쪽 하늘', narration: '먼저 북쪽을 찾습니다.' },
  { durationMs: 6000, caption: '북극성', narration: '별이 있는 곳을 살펴봅니다.' },
];

async function prepareScript(page: Page) {
  await openLoggedIn(page);
  const session = await page.request.get('/api/v1/auth/session');
  expect(session.status()).toBe(200);
  const { csrfToken } = await session.json() as { csrfToken: string };
  const post = async (path: string, data?: object) => {
    const response = await page.request.post(path, {
      headers: { 'X-CSRF-Token': csrfToken, 'Idempotency-Key': randomUUID() }, data,
    });
    expect(response.status(), path).toBe(201);
    return await response.json();
  };
  const { channelId } = await post('/api/v1/channels', {
    slug: newSlug(), name: '영상 선택 테스트 채널', locale: 'ko-KR', zoneId: 'Asia/Seoul',
  });
  const { topicId } = await post(`/api/v1/channels/${channelId}/topics`, { title: '별 관측' });
  const content = await post(`/api/v1/topics/${topicId}/contents`) as Content;
  const path = `/api/v1/contents/${content.contentId}`;
  const save = async (version: number, title: string) => {
    const result = await page.request.patch(path, {
      headers: { 'X-CSRF-Token': csrfToken, 'If-Match': `"${version}"` },
      data: { title, scenes },
    });
    expect(result.status()).toBe(200);
    return await result.json() as Content;
  };
  const current = await save(content.version, '밤하늘 대본');
  return { current, save };
}

const profiles = [
  { name: 'PC 1280px', viewport: { width: 1280, height: 800 }, hasTouch: false, isMobile: false },
  { name: '모바일 390px', viewport: { width: 390, height: 664 }, hasTouch: true, isMobile: true },
];

for (const { name, ...profile } of profiles) {
  test.describe(name, () => {
    test.use(profile);
    test('장면 영상 파일을 여러 개 골라 미리 보고 제안 순서를 바꾼다', async ({ page }) => {
      const { current, save } = await prepareScript(page);
      await page.goto(`/scene-videos?id=${current.contentId}`);
      const panel = page.getByRole('region', { name: '영상 파일 고르기', exact: true });
      await expect(panel).toBeVisible();

      const sideEffects: string[] = [];
      await page.route(/^https?:\/\//, route => {
        const request = route.request();
        const url = new URL(request.url());
        const assetRequest = url.pathname.startsWith('/api/v1/') &&
          url.pathname.split('/').some(part => ['assets', 'uploads', 'attachments'].includes(part));
        if (url.origin !== 'http://127.0.0.1:3000' || assetRequest || !['GET', 'HEAD'].includes(request.method())) {
          sideEffects.push(`${request.method()} ${url.pathname}`);
          return route.abort();
        }
        return route.continue();
      });

      const opened = page.waitForEvent('filechooser');
      await panel.getByLabel('영상 파일 선택', { exact: true }).click();
      const chooser = await opened;
      expect(chooser.isMultiple()).toBe(true);
      await chooser.setFiles([
        video('01-빨강.mp4', 0), video('02-파랑.mp4', 1), video('03-초록.mp4', 2),
        { name: '메모.txt', mimeType: 'text/plain', buffer: Buffer.from('테스트 메모') },
      ]);

      const candidate = (filename: string) => panel.getByRole('list', { name: '영상 파일과 장면 제안' }).getByRole('listitem').filter({ hasText: filename });
      const red = candidate('01-빨강.mp4');
      const blue = candidate('02-파랑.mp4');
      const green = candidate('03-초록.mp4');
      await expect(red).toContainText('장면 1');
      await expect(blue).toContainText('장면 2');
      await expect(green).toContainText('배치할 장면 없음');
      await expect(panel.getByText(/메모\.txt/)).toBeVisible();

      const play = red.locator('video');
      await expect(play).toHaveAttribute('src', /^blob:/);
      await expect.poll(() => play.evaluate((element: HTMLVideoElement) =>
        [element.videoWidth, element.videoHeight])).toEqual([16, 24]);
      await play.evaluate(async (element: HTMLVideoElement) => {
        element.muted = true;
        await element.play();
      });
      await expect.poll(() => play.evaluate((element: HTMLVideoElement) => element.currentTime)).toBeGreaterThan(0);
      await expectNoOverflow(page);

      await green.getByRole('button', { name: /위로/ }).click();
      await expect(green).toContainText('장면 2');
      await expect(blue).toContainText('배치할 장면 없음');
      await red.getByRole('button', { name: /목록에서 빼기/ }).click();
      await expect(red).toHaveCount(0);
      await expect(green).toContainText('장면 1');
      await expect(blue).toContainText('장면 2');

      await page.getByRole('button', { name: '장면 2', exact: true }).click();
      await expect(green).toContainText('장면 1');
      if (!profile.isMobile) {
        const read = `**/api/v1/contents/${current.contentId}`;
        await page.route(read, route => route.fulfill({
          status: 503,
          json: { code: 'INTERNAL_ERROR', message: '일시적인 읽기 실패', traceId: 'fake-read', details: [] },
        }));
        await page.getByRole('button', { name: '최신 상태 불러오기', exact: true }).click();
        const retry = page.getByRole('button', { name: '다시 불러오기', exact: true });
        await expect(retry).toBeVisible();
        await expect(green).toContainText('장면 1');
        await page.unroute(read);
        await retry.click();
        await expect(page.getByRole('button', { name: '최신 상태 불러오기', exact: true })).toBeVisible();
      }

      const next = await save(current.version, '새 밤하늘 대본');
      expect(next.currentRevision?.revisionId).not.toBe(current.currentRevision?.revisionId);
      await page.getByRole('button', { name: '최신 상태 불러오기', exact: true }).click();
      await expect(page.getByText(/새 밤하늘 대본 · 대본 버전/)).toBeVisible();
      await expect(green).toHaveCount(0);
      await expect(blue).toHaveCount(0);
      expect(sideEffects).toEqual([]);
    });
  });
}

for (const [width, watch] of [[360, false], [1280, false], [1280, true]] as const) {
  test(`가짜 API로 ${watch ? '폴더 영상은 자동으로 올리고 확인한 뒤에만' : '직접 고른 영상은 확인한 뒤에만 올리고'} 장면에 연결한다 (${width}px)`, async ({ page }) => {
    await page.setViewportSize({ width, height: 800 });
    const contentId = randomUUID();
    const channelId = randomUUID();
    const revisionId = randomUUID();
    const sceneId = randomUUID();
    const assetId = randomUUID();
    const file = video('밤하늘.mp4', 0);
    const scene = { ...scenes[0], sceneId, seq: 1, imagePrompt: '북쪽 하늘', videoPrompt: null };
    const summary = { revisionId, revisionNo: 1, title: '밤하늘 대본', sceneCount: 1 };
    const session = {
      user: { userId: randomUUID(), loginId: 'operator', admin: true },
      csrfToken: 'fake-csrf', expiresAt: new Date(Date.now() + 3_600_000).toISOString(),
      mfa: { enrolled: false, pending: false, verifiedAt: null },
    };
    const content = `/api/v1/contents/${contentId}`;
    const revision = `/api/v1/revisions/${revisionId}`;
    const link = `${revision}/scenes/${sceneId}/video`;
    const asset = `/api/v1/assets/${assetId}`;
    const upload = '/api/v1/assets/uploads';
    const fields = {
      channelId, kind: 'VIDEO', mediaType: file.mimeType, sizeBytes: file.buffer.length, durationMs: 6000,
      sha256: createHash('sha256').update(file.buffer).digest('hex'),
    };
    const writes: string[] = [];
    const uploads = [`POST ${upload}`, `PUT ${asset}/content`, `POST ${asset}/complete`];
    const visibleWatermark = width === 360;
    // 직접 고르는 대본은 영상의 목소리를, 폴더로 받는 대본은 앱 음성을 쓴다.
    const voiced = !watch;
    const input = {
      assetId, tool: 'MUSE', visibleWatermark, width: 1080, height: 1920, durationMs: 6000,
      ...(voiced && { hasAudio: true, voiceChecked: true }),
    };
    const ready = { ...fields, assetId, status: 'READY', uploaded: true, contentUrl: `${asset}/content` };
    let stored = false;
    let linked = false;
    const status = () => ({
      revisionId, remainingScenes: linked ? 0 : 1, voiceSource: voiced ? 'SCENE_VIDEO' : 'APP_SPEECH',
      scenes: [{ sceneId, seq: 1, durationMs: scene.durationMs, ready: linked,
        video: linked ? { hasAudio: false, voiceChecked: false, ...input, includeSourceAudio: voiced } : null }],
    });

    // 짧은 단색 샘플의 표시 크기와 길이만 대체한다. 파일 선택과 해시 계산은 브라우저가 수행한다.
    await page.addInitScript(() => {
      const clip = () => (window as Window & { clip?: number[] }).clip ?? [1080, 1920, 6];
      Object.defineProperties(HTMLVideoElement.prototype, {
        videoWidth: { get: () => clip()[0] }, videoHeight: { get: () => clip()[1] }, duration: { get: () => clip()[2] },
      });
    });
    await page.route(/^https?:\/\//, async route => {
      const request = route.request();
      const { origin, pathname } = new URL(request.url());
      if (origin !== 'http://127.0.0.1:3000') return route.abort();
      if (request.method() === 'GET') {
        if (!pathname.startsWith('/api/')) return route.continue();
        if (pathname === '/api/v1/auth/session') return route.fulfill({ json: session });
        if (pathname === `/api/v1/channels/${channelId}/assets`) return route.fulfill({ json: { items: stored ? [ready] : [], nextCursor: null } });
        if (pathname === content) return route.fulfill({ json: { contentId, channelId, currentRevision: summary } });
        if (pathname === `${content}/revisions/1`) return route.fulfill({ json: { ...summary, contentId, scenes: [scene] } });
        if (pathname === '/api/v1/video-tools') return route.fulfill({ json: [{
          tool: 'MUSE', name: 'Muse', enabled: true, manual: true, openUrl: null,
          minDurationMs: 1000, maxDurationMs: 10000, aspectRatios: ['9:16'],
        }] });
        if (pathname === `${link}-prompt`) return route.fulfill({
          headers: { ETag: '"1-0"' },
          json: {
            selection: { sceneId, tool: 'MUSE', version: 0, settingsVersion: 1 },
            text: '북쪽 하늘', problem: null, durationMs: scene.durationMs, aspectRatio: '9:16', audio: voiced,
          },
        });
        if (pathname === `${revision}/scene-videos`) return route.fulfill({
          headers: { ETag: linked ? '"4"' : '"3"' }, json: status(),
        });
        return route.fulfill({ status: 404, json: { code: 'RESOURCE_NOT_FOUND', details: [] } });
      }

      writes.push(`${request.method()} ${pathname}`);
      expect(request.headers()['x-csrf-token']).toBe(session.csrfToken);
      if (pathname === upload) {
        expect(request.postDataJSON()).toMatchObject(fields);
        return route.fulfill({ status: 201, json: {
          ...request.postDataJSON(), assetId, status: 'PENDING', uploaded: false, uploadUrl: `${asset}/content`,
        } });
      }
      if (pathname === `${asset}/content`) {
        expect(request.headers()['content-type']).toBe('application/octet-stream');
        return route.fulfill({ status: 204 });
      }
      if (pathname === `${asset}/complete`) {
        stored = true;
        return route.fulfill({ json: ready });
      }
      if (pathname === link) {
        expect(request.headers()['if-match']).toBe('"3"');
        expect(request.postDataJSON()).toEqual(input);
        linked = true;
        return route.fulfill({ headers: { ETag: '"4"' }, json: status() });
      }
      return route.abort();
    });

    if (watch) {
      await page.addInitScript(({ name, base64 }) => {
        const bytes = Uint8Array.from(atob(base64), char => char.charCodeAt(0));
        let scans = 0;
        Object.defineProperty(window, 'folderScans', { get: () => scans });
        Object.defineProperty(window, 'showDirectoryPicker', { value: async () => ({
          name: '장면 영상', queryPermission: async () => 'granted',
          async *values() {
            if (++scans === 1) return;
            for (const filename of [name, '복사본.mp4']) {
              yield { kind: 'file', name: filename, getFile: async () =>
                new File([bytes], filename, { lastModified: 1, type: 'video/mp4' }) };
            }
          },
        }) });
      }, { name: file.name, base64: file.buffer.toString('base64') });
    }
    const forward = watch ? await fakeClock(page) : null;
    /** 화면은 폴더를 2초마다 읽는다. */
    const scanAgain = async (times: number) => {
      const scans = () => page.evaluate(() => (window as Window & { folderScans?: number }).folderScans ?? 0);
      for (const last = await scans() + times; await scans() < last;) await forward!(2000);
    };
    await page.goto(`/scene-videos?id=${contentId}`);
    if (watch) {
      await page.getByRole('button', { name: '영상 폴더 선택' }).click();
      await expect(page.getByText('새 MP4 영상 확인 중')).toBeVisible();
      await scanAgain(1);
      await expect(page.getByText('다운로드가 끝났는지 확인 중…')).toBeVisible();
      await scanAgain(2);
      await expect(page.getByLabel(`${file.name} 제작 도구`)).toBeVisible();
      await expect(page.getByText('복사본.mp4')).toHaveCount(0);
      await expect(page.getByText('업로드 완료')).toBeVisible();
      await scanAgain(2);
    } else {
      const field = page.getByLabel('영상 파일 선택', { exact: true });
      await field.setInputFiles({ name: '아이폰.MOV', mimeType: 'video/quicktime', buffer: file.buffer });
      await expect(page.getByText(/아이폰\.MOV · MOV는 받지 않습니다/)).toBeVisible();
      await page.evaluate(() => { Object.assign(window, { clip: [1920, 1080, 4] }); });
      await field.setInputFiles({ ...file, name: '가로.mp4' });
      const wrong = page.getByRole('listitem', { name: '가로.mp4', exact: true });
      await expect(wrong).toContainText('가로 영상입니다.');
      await expect(wrong).toContainText('영상이 장면보다 1초 짧습니다. 5초 이상으로 다시 만드세요.');
      await page.getByLabel('가로.mp4 제작 도구').selectOption('GOOGLE_FLOW');
      await expect(wrong).toContainText('한국에서 만든 Flow 영상에는');
      await page.getByLabel('가로.mp4 워터마크').selectOption('yes');
      await expect(page.getByRole('button', { name: '확인하고 연결', exact: true })).toBeDisabled();
      await expectNoOverflow(page);
      await page.evaluate(() => { Object.assign(window, { clip: undefined }); });
      await page.getByLabel('가로.mp4 교체').setInputFiles(file);
      await expect(wrong).toHaveCount(0);
    }
    await page.getByLabel(`${file.name} 제작 도구`).selectOption('MUSE');
    await page.getByLabel(`${file.name} 워터마크`).selectOption(visibleWatermark ? 'yes' : 'no');
    const confirm = page.getByRole('button', { name: '확인하고 연결', exact: true });
    const voice = page.getByLabel(`${file.name} 영상의 목소리`);
    if (voiced) {
      await expect(page.getByRole('listitem', { name: file.name, exact: true })).toContainText(scene.narration);
      await expect(confirm).toBeDisabled();
      await voice.selectOption({ label: '듣고 확인함 · 내레이션과 같음' });
    } else {
      await expect(voice).toHaveCount(0);
    }
    await expect(confirm).toBeEnabled();
    await expectNoOverflow(page);
    expect(writes).toEqual(watch ? uploads : []);
    await confirm.click();
    await expect(page.getByText('장면 1 연결 완료')).toBeVisible();
    await expect(page.getByText('목소리 확인함')).toHaveCount(voiced ? 2 : 0);
    if (watch) await scanAgain(2);
    expect(writes).toEqual([...uploads, `PUT ${link}`]);
    await expectNoOverflow(page);
  });
}
