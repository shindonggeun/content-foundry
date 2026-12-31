import { createHash, randomBytes, randomUUID } from 'node:crypto';
import { readFileSync } from 'node:fs';
import { createServer, type IncomingMessage, type Server, type ServerResponse } from 'node:http';
import { expect, test } from '@playwright/test';
import type { VideoInput } from '../src/api/scene-video-links';
import { expectNoOverflow } from './support';

// 저장소가 켜진 API 를 흉내 낸다. 프록시와 브라우저는 실제다
test.use({ baseURL: 'http://127.0.0.1:3001' });

const channel = { channelId: randomUUID(), slug: 'history', name: '역사 이야기', locale: 'ko-KR', zoneId: 'Asia/Seoul', createdAt: '2026-10-01T03:04:05Z' };
const session = {
  user: { userId: randomUUID(), loginId: 'fake', admin: false },
  csrfToken: 'fake-csrf',
  expiresAt: new Date(Date.now() + 3_600_000).toISOString(),
  mfa: { enrolled: false, pending: false, verifiedAt: null },
};

type Stored = { fields: Record<string, unknown>; body: Buffer | null; ready: boolean };
let server: Server;
let assets: Map<string, Stored>;
let ranges: string[];
let sceneApi: ReturnType<typeof sceneFixture> | undefined;
/** 다음 올리기를 이만큼 받고 끊는다. */
let cutAfter: number | null;
/** 지우기를 거절할 사용처. */
let references: { path: string; reason: string }[];
/** 다음 지우기는 지운 뒤 응답 없이 끊는다. */
let cutDelete: boolean;
let deletes: number;

test.beforeEach(async () => {
  assets = new Map();
  ranges = [];
  sceneApi = undefined;
  cutAfter = null;
  references = [];
  cutDelete = false;
  deletes = 0;
  server = createServer((req, res) => void answer(req, res).catch(() => res.destroy()));
  await new Promise<void>((resolve) => server.listen(18081, '127.0.0.1', resolve));
});
test.afterEach(async () => {
  server.closeAllConnections();
  await new Promise((resolve) => server.close(resolve));
});

const view = (assetId: string, { fields, body, ready }: Stored) => ({
  assetId,
  durationMs: null,
  ...fields,
  sourceMode: 'MANUAL_IMPORT',
  rightsStatus: 'REVIEW_REQUIRED',
  status: ready ? 'READY' : 'PENDING',
  uploaded: body !== null,
  createdAt: channel.createdAt,
  expiresAt: session.expiresAt,
  readyAt: ready ? channel.createdAt : null,
  uploadUrl: ready ? null : `/api/v1/assets/${assetId}/content`,
  contentUrl: ready ? `/api/v1/assets/${assetId}/content` : null,
});

// 올릴 때 받은 값은 타입이 없다
type View = ReturnType<typeof view> & { kind: string; sizeBytes: number };

function usage(items: View[]) {
  const sum = (of: View[]) => ({ fileCount: of.length, totalBytes: of.reduce((total, item) => total + item.sizeBytes, 0) });
  const byKind = ['VIDEO', 'AUDIO', 'IMAGE', 'CAPTION'].map((kind) => ({ kind, ...sum(items.filter((item) => item.kind === kind)) }));
  return { ...sum(items), byKind };
}

async function answer(req: IncomingMessage, res: ServerResponse) {
  const json = (status: number, body: unknown) => res.writeHead(status, { 'Content-Type': 'application/json' }).end(JSON.stringify(body));
  const [, id = '', action = ''] = /^\/api\/v1\/assets\/([^/?]+)\/?(\w*)/.exec(req.url!) ?? [];
  const chunks: Buffer[] = [];
  let received = 0;
  for await (const chunk of req) {
    chunks.push(chunk);
    received += chunk.length;
    if (action === 'content' && cutAfter !== null && received > cutAfter) {
      cutAfter = null;
      return req.socket.destroy();
    }
  }
  const body = Buffer.concat(chunks);

  if (req.url === '/api/v1/auth/session') return json(200, session);
  if (req.url === '/api/v1/channels') return json(200, { items: [channel], nextCursor: null });
  const url = new URL(req.url!, 'http://api');
  if (sceneApi && !url.pathname.startsWith('/api/v1/assets/')) {
    return sceneApi.respond(req, res, url.pathname, body, json);
  }
  const ready = [...assets].filter(([, stored]) => stored.ready).map(([assetId, stored]) => view(assetId, stored) as View);
  if (url.pathname === `/api/v1/channels/${channel.channelId}/assets`) {
    const [kind, rights] = [url.searchParams.get('kind'), url.searchParams.get('rightsStatus')];
    const items = ready.filter((item) => (!kind || item.kind === kind) && (!rights || item.rightsStatus === rights));
    return json(200, { items, nextCursor: null });
  }
  if (url.pathname === `/api/v1/channels/${channel.channelId}/storage-usage`) return json(200, usage(ready));
  if (id === 'uploads') {
    const assetId = randomUUID();
    assets.set(assetId, { fields: JSON.parse(body.toString()), body: null, ready: false });
    return json(201, view(assetId, assets.get(assetId)!));
  }
  const asset = assets.get(id);
  if (!asset) return json(404, { code: 'RESOURCE_NOT_FOUND', message: '찾을 수 없음', traceId: randomUUID(), details: [] });
  if (req.method === 'DELETE') {
    deletes++;
    if (references.length > 0) {
      return json(409, { code: 'ASSET_STATE_CONFLICT', message: '사용 중', traceId: randomUUID(), details: references });
    }
    assets.delete(id);
    if (cutDelete) return req.socket.destroy();
    return res.writeHead(204).end();
  }
  if (req.method === 'PUT') {
    asset.body = body;
    return res.writeHead(204).end();
  }
  if (action === 'complete') asset.ready = true;
  if (action !== 'content') return json(200, view(id, asset));

  const content = asset.body!;
  const [, first, last] = /^bytes=(\d+)-(\d*)$/.exec(req.headers.range ?? '') ?? [];
  ranges.push(req.headers.range ?? '');
  const start = Number(first ?? 0);
  const end = last ? Number(last) : content.length - 1;
  res.writeHead(first === undefined ? 200 : 206, {
    'Content-Type': String(asset.fields.mediaType),
    'Content-Length': end - start + 1,
    ...(first === undefined ? {} : { 'Content-Range': `bytes ${start}-${end}/${content.length}` }),
    ...(url.searchParams.has('download') ? { 'Content-Disposition': `attachment; filename="${id}.mp4"` } : {}),
    'Accept-Ranges': 'bytes',
  });
  res.end(content.subarray(start, end + 1));
}

const sha256 = (bytes: Buffer) => createHash('sha256').update(bytes).digest('hex');

test('10MB 를 넘는 파일이 그대로 도착하고, 올리다 끊기면 완료로 보이지 않으며 다시 시도로 끝난다', async ({ page }) => {
  const buffer = randomBytes(15 * 1024 * 1024);
  cutAfter = 12 * 1024 * 1024;
  await page.goto('/files');
  await page.getByLabel('채널', { exact: true }).selectOption('역사 이야기');
  await page.getByLabel('파일', { exact: true }).setInputFiles({ name: 'scene.png', mimeType: 'image/png', buffer });
  await page.getByLabel('출처 메모').fill('시험 파일');
  await page.getByRole('button', { name: '가져오기' }).click();

  await expect(page.locator('main [role=alert]')).toContainText('API 에 연결하지 못했습니다');
  await expect(page.getByText('가져왔습니다')).toHaveCount(0);
  expect([...assets.values()].map(({ body, ready }) => ({ body, ready }))).toEqual([{ body: null, ready: false }]);

  await page.getByRole('button', { name: '다시 시도' }).click();
  await expect(page.getByText('가져왔습니다')).toBeVisible();
  await expect(page.getByText('이용 권리 확인 안 됨')).toBeVisible();
  expect(assets.size).toBe(1);
  const [{ fields, body }] = assets.values();
  expect(body!.length).toBe(buffer.length);
  expect(sha256(body!)).toBe(sha256(buffer));
  expect(fields).toMatchObject({ sizeBytes: buffer.length, sha256: sha256(buffer) });

  await page.getByRole('link', { name: '열기' }).click();
  await expect(page.getByRole('link', { name: '내려받기' })).toBeVisible();
});

test('음성을 앞뒤로 넘기면 그 구간을 Range 로 받는다', async ({ page }) => {
  // 다 받아 두지 못할 만큼 길어야 넘길 때 새로 요청한다
  const [rate, seconds] = [48_000 * 2 * 2, 150];
  const header = Buffer.alloc(44);
  header.write('RIFF', 0);
  header.writeUInt32LE(36 + rate * seconds, 4);
  header.write('WAVEfmt ', 8);
  header.writeUInt32LE(16, 16);
  header.writeUInt16LE(1, 20);
  header.writeUInt16LE(2, 22);
  header.writeUInt32LE(48_000, 24);
  header.writeUInt32LE(rate, 28);
  header.writeUInt16LE(4, 32);
  header.writeUInt16LE(16, 34);
  header.write('data', 36);
  header.writeUInt32LE(rate * seconds, 40);
  const id = randomUUID();
  const body = Buffer.concat([header, Buffer.alloc(rate * seconds)]);
  const fields = { channelId: channel.channelId, kind: 'AUDIO', mediaType: 'audio/wav', sizeBytes: body.length, sourceNote: '녹음' };
  assets.set(id, { fields, body, ready: true });

  await page.goto(`/files/view?id=${id}`);
  const audio = page.locator('audio');
  const seek = (time: number) =>
    audio.evaluate(async (media: HTMLAudioElement, target) => {
      const seeked = new Promise((resolve) => media.addEventListener('seeked', resolve, { once: true }));
      media.currentTime = target;
      await seeked;
      return media.currentTime;
    }, time);
  await expect.poll(() => audio.evaluate((media: HTMLAudioElement) => media.duration)).toBe(seconds);
  expect(await seek(120)).toBe(120);
  const starts = () => ranges.map((range) => Number(/^bytes=(\d+)-/.exec(range)?.[1] ?? NaN));
  expect(Math.max(...starts())).toBeGreaterThan(rate * 100);
  expect(await seek(5)).toBe(5);
  await expect(page.getByText(/재생하지 못하는/)).toHaveCount(0);
});

test.describe('폰', () => {
  test.use({ isMobile: true, hasTouch: true });

  test('보관함에서 연 세로 영상을 손으로 넘기고 원본 파일을 내려받는다', async ({ page }) => {
    // 45초. 15초마다 빨강, 초록, 파랑으로 바뀐다. H.264 가 없는 Chromium 빌드도 있어 VP9 다
    const body = readFileSync(new URL('./portrait.mp4', import.meta.url));
    const id = randomUUID();
    const fields = {
      channelId: channel.channelId,
      kind: 'VIDEO',
      mediaType: 'video/mp4',
      sizeBytes: body.length,
      sourceNote: '세로 영상',
      durationMs: 60_000,
    };
    assets.set(id, { fields, body, ready: true });

    await page.goto(`/channels/files?id=${channel.channelId}&kind=VIDEO&rights=REVIEW_REQUIRED`);
    await page.getByRole('link', { name: '세로 영상 열기' }).tap();
    await expect(page).toHaveURL(`/files/view?id=${id}`);
    await expect(page.getByText('이용 권리 확인 안 됨')).toBeVisible();
    const video = page.locator('video');
    await expect.poll(() => video.evaluate((media: HTMLVideoElement) => media.duration)).toBe(45);
    await expect(video).toBeInViewport({ ratio: 1 });

    const shown = () =>
      video.evaluate((media: HTMLVideoElement) => {
        const context = document.createElement('canvas').getContext('2d')!;
        context.drawImage(media, 0, 0);
        const [red, green, blue, alpha] = context.getImageData(0, 0, 1, 1).data;
        if (alpha === 0) return '아직 없음';
        const rgb = [red, green, blue];
        return ['빨강', '초록', '파랑'][rgb.indexOf(Math.max(...rgb))];
      });
    // 이동 막대는 브라우저가 그려 요소로 찾을 수 없다. 아래 가장자리에 영상 너비만큼 있다
    const touchBar = async (ratio: number) => {
      const { x, y, width, height } = (await video.boundingBox())!;
      await page.touchscreen.tap(x + width * ratio, y + height - 20);
    };
    await expect.poll(shown).toBe('빨강');
    await touchBar(0.8);
    await expect.poll(shown).toBe('파랑');
    await touchBar(0.5);
    await expect.poll(shown).toBe('초록');
    await touchBar(0.2);
    await expect.poll(shown).toBe('빨강');

    const back = page.getByRole('button', { name: '10초 뒤로' });
    const forward = page.getByRole('button', { name: '10초 앞으로' });
    await expect(back).toBeInViewport({ ratio: 1 });
    await expect(forward).toBeInViewport({ ratio: 1 });
    const expectTime = (seconds: number) =>
      expect.poll(() => video.evaluate((media: HTMLVideoElement) => (media.seeking ? null : media.currentTime))).toBe(seconds);

    await back.tap();
    await expectTime(0);
    await forward.tap();
    await expectTime(10);
    await forward.tap();
    await expectTime(20);
    await expect.poll(shown).toBe('초록');
    await back.tap();
    await expectTime(10);
    await expect.poll(shown).toBe('빨강');
    for (const time of [20, 30, 40, 45]) {
      await forward.tap();
      await expectTime(time);
    }
    await expect.poll(shown).toBe('파랑');
    await expectNoOverflow(page);

    const downloadEvent = page.waitForEvent('download');
    await page.getByRole('link', { name: '내려받기' }).tap();
    const download = await downloadEvent;
    expect(new URL(download.url()).searchParams.has('download')).toBe(true);
    expect(readFileSync(await download.path())).toEqual(body);
  });
});

test('보관함에서 거른 조건은 파일을 열었다 돌아와도 남는다', async ({ page }) => {
  const add = (kind: string, mediaType: string, sourceNote: string) =>
    assets.set(randomUUID(), {
      fields: { channelId: channel.channelId, kind, mediaType, sizeBytes: 3, sourceNote },
      body: Buffer.from('abc'),
      ready: true,
    });
  const note = '긴메모'.repeat(40);
  add('IMAGE', 'image/png', note);
  add('CAPTION', 'text/vtt', '자막 파일');

  await page.goto(`/channels/files?id=${channel.channelId}`);
  await expect(page.getByText('전체 2개, 6B')).toBeVisible();
  await expect(page.getByText('자막 파일')).toBeVisible();
  await page.getByRole('group', { name: '종류' }).getByRole('button', { name: '이미지' }).click();
  await expect(page.getByText('자막 파일')).toHaveCount(0);
  await expectNoOverflow(page);

  await page.getByRole('link', { name: `${note} 열기` }).click();
  await expect(page.getByRole('link', { name: '내려받기' })).toBeVisible();
  await page.goBack();
  await expect(page).toHaveURL(`/channels/files?id=${channel.channelId}&kind=IMAGE`);
  await expect(page.getByRole('group', { name: '종류' }).getByRole('button', { name: '이미지' })).toHaveAttribute('aria-pressed', 'true');
  await expect(page.getByText(note, { exact: true })).toBeVisible();
  await expect(page.getByText('자막 파일')).toHaveCount(0);
});

function sceneFixture(replacing: boolean) {
  const body = readFileSync(new URL('./portrait.mp4', import.meta.url));
  const addVideo = (sourceNote: string) => {
    const assetId = randomUUID();
    const fields = {
      channelId: channel.channelId, kind: 'VIDEO', mediaType: 'video/mp4', sizeBytes: body.length,
      durationMs: 45000, sourceNote, sha256: sha256(body),
    };
    assets.set(assetId, { fields, body, ready: true });
    return assetId;
  };
  const assetId = addVideo('연결할 영상');
  const previous = replacing ? addVideo('기존 영상') : null;
  const concurrent = replacing ? addVideo('다른 곳에서 고른 영상') : null;
  const contentId = randomUUID();
  const revisionId = randomUUID();
  const sceneId = randomUUID();
  const summary = {
    revisionId, revisionNo: 2, title: '밤하늘 대본', sceneCount: 1, contentHash: 'a'.repeat(64), createdAt: channel.createdAt,
  };
  const content = {
    contentId, channelId: channel.channelId, topic: { topicId: randomUUID(), title: '별 관측' },
    currentRevision: summary, state: 'DRAFT', version: 5, createdAt: channel.createdAt, updatedAt: channel.createdAt,
  };
  const scene = { sceneId, seq: 1, durationMs: 5000, caption: '북쪽 하늘', narration: '먼저 북쪽을 찾습니다.' };
  const revision = `/api/v1/revisions/${revisionId}`;
  const dimensions = { width: 180, height: 320, durationMs: 45000 };
  const input: VideoInput = { assetId, tool: replacing ? 'GOOGLE_FLOW' : 'MUSE', visibleWatermark: replacing, ...dimensions,
    ...(replacing && { hasAudio: true, voiceChecked: true }) };
  const existing = (id: string): VideoInput => ({ assetId: id, tool: 'MUSE', visibleWatermark: false, ...dimensions });
  let linked = previous ? existing(previous) : null;
  let version = 3;
  const writes: { etag?: string; csrf?: string | string[]; input: unknown }[] = [];

  function respond(req: IncomingMessage, res: ServerResponse, path: string, bytes: Buffer, json: (code: number, data: unknown) => void) {
    if (req.method === 'GET' && path === `/api/v1/channels/${channel.channelId}/contents`) {
      return json(200, { items: [content], nextCursor: null });
    }
    if (req.method === 'GET' && path === `/api/v1/contents/${contentId}/revisions/2`) {
      return json(200, { ...summary, contentId, scenes: [scene] });
    }
    if (req.method === 'PUT' && path === `${revision}/scenes/${sceneId}/video`) {
      const etag = req.headers['if-match'];
      const submitted = JSON.parse(bytes.toString()) as VideoInput;
      writes.push({ etag, csrf: req.headers['x-csrf-token'], input: submitted });
      // 첫 교체 요청 직전에 다른 편집자가 저장했다. 새 연결을 읽고 다시 확인해야 한다.
      if (concurrent && version === 3) {
        linked = existing(concurrent);
        version++;
      }
      if (etag !== `"${version}"`) {
        return json(409, { code: 'VERSION_CONFLICT', message: '연결 상태 변경', traceId: randomUUID(), details: [] });
      }
      linked = submitted;
      version++;
    } else if (req.method !== 'GET' || path !== `${revision}/scene-videos`) {
      return json(404, { code: 'RESOURCE_NOT_FOUND', message: '찾을 수 없음', traceId: randomUUID(), details: [] });
    }
    res.setHeader('ETag', `"${version}"`);
    return json(200, {
      revisionId, remainingScenes: linked ? 0 : 1, voiceSource: replacing ? 'SCENE_VIDEO' : 'APP_SPEECH',
      scenes: [{ sceneId, seq: 1, durationMs: scene.durationMs, ready: !!linked,
        video: linked ? { hasAudio: false, voiceChecked: false, ...linked, includeSourceAudio: !!linked.voiceChecked } : null }],
    });
  }
  return { assetId, previous, concurrent, contentId, sceneId, input, writes, respond };
}

for (const width of [360, 1280]) {
  for (const replacing of [false, true]) {
    test(`장면 연결 · ${replacing ? '교체 취소와 충돌 뒤 재확인' : '빈 장면에 보관함 영상 연결'} (${width}px)`, async ({ page }) => {
      await page.setViewportSize({ width, height: 800 });
      const fixture = sceneFixture(replacing);
      sceneApi = fixture;
      const { assetId, contentId, sceneId, input, writes } = fixture;
      const button = (name: string) => page.getByRole('button', { name, exact: true });
      const select = (name: string) => page.getByRole('combobox', { name, exact: true });
      await page.goto(`/files/view?id=${assetId}`);
      await button('장면에 연결하기').click();
      await select('콘텐츠').selectOption(contentId);
      await select('장면').selectOption(sceneId);
      await select('제작 도구').selectOption(input.tool);
      await select('보이는 워터마크').selectOption(replacing ? 'yes' : 'no');
      const voice = select('영상의 목소리');
      if (replacing) {
        await expect(page.getByText('먼저 북쪽을 찾습니다.')).toBeVisible();
        await expect(button('교체 검토')).toBeDisabled();
        await voice.selectOption('checked');
      } else {
        await expect(voice).toHaveCount(0);
      }
      await expectNoOverflow(page);
      const first = { etag: '"3"', csrf: session.csrfToken, input };
      if (replacing) {
        const preview = page.getByLabel('현재 연결 영상', { exact: true });
        await expect(preview).toHaveAttribute('src', `/api/v1/assets/${fixture.previous}/content`);
        await expect(preview).toHaveJSProperty('duration', 45);
        await button('교체 검토').click();
        await button('교체 취소').click();
        await expect(button('교체 검토')).toBeVisible();
        expect(writes).toEqual([]);

        await button('교체 검토').click();
        await button('교체 확정').click();
        await expect(page.getByText(/다른 곳에서 연결 상태가 변경되었습니다\./)).toBeVisible();
        await expect(preview).toHaveAttribute('src', `/api/v1/assets/${fixture.concurrent}/content`);
        await expect(select('콘텐츠')).toHaveValue(contentId);
        await expect(select('장면')).toHaveValue(sceneId);
        await expect(select('제작 도구')).toHaveValue(input.tool);
        await expect(select('보이는 워터마크')).toHaveValue('yes');
        await expect(voice).toHaveValue('checked');
        await expect(button('교체 확정')).toHaveCount(0);
        await expectNoOverflow(page);
        await button('교체 검토').click();
        expect(writes).toEqual([first]);
        await button('교체 확정').click();
      } else {
        expect(writes).toEqual([]);
        await button('이 장면에 연결').click();
      }
      await expect(page.getByText('장면 1에 연결했습니다.')).toBeVisible();
      expect(writes).toEqual(replacing ? [first, { ...first, etag: '"4"' }] : [first]);
      await expectNoOverflow(page);
    });
  }
}

for (const width of [360, 1280]) {
  test.describe(`파일 지우기 (${width}px)`, () => {
    test.use({ viewport: { width, height: 800 } });
    const note = `지울그림${'긴메모'.repeat(40)}`;
    const library = `/channels/files?id=${channel.channelId}`;

    test.beforeEach(async ({ page }) => {
      for (const sourceNote of [note, '남길 그림']) {
        const fields = { channelId: channel.channelId, kind: 'IMAGE', mediaType: 'image/png', sizeBytes: 3, sourceNote };
        assets.set(randomUUID(), { fields, body: Buffer.from('abc'), ready: true });
      }
      await page.goto(library);
      await expect(page.getByText('전체 2개, 6B')).toBeVisible();
      await page.getByRole('link', { name: `${note} 열기` }).click();
      await page.getByRole('button', { name: '파일 지우기' }).click();
      await expect(page.getByText('지우면 되돌릴 수 없습니다.')).toBeVisible();
      await expectNoOverflow(page);
    });

    test('취소하면 남고, 확인하면 목록과 용량에서 빠진다', async ({ page }) => {
      await page.getByRole('button', { name: '취소' }).click();
      await expect(page.getByText('지우면 되돌릴 수 없습니다.')).toHaveCount(0);
      expect([deletes, assets.size]).toEqual([0, 2]);

      await page.getByRole('button', { name: '파일 지우기' }).click();
      await page.getByRole('button', { name: '파일 지우기' }).click();
      await expect(page.getByRole('heading', { name: '파일을 지웠습니다' })).toBeFocused();
      await expectNoOverflow(page);
      await page.getByRole('link', { name: '이 채널의 파일 보관함' }).click();
      await expect(page).toHaveURL(library);
      await expect(page.getByText('전체 1개, 3B')).toBeVisible();
      await expect(page.getByText('남길 그림')).toBeVisible();
      await expect(page.getByText(note)).toHaveCount(0);
      expect(deletes).toBe(1);
    });

    test('쓰이는 파일은 지우지 않고 어디에서 쓰는지 보인다', async ({ page }) => {
      const [track, content, job] = [randomUUID(), randomUUID(), randomUUID()];
      references = [
        { path: '/references/SCENE_VIDEO', reason: randomUUID() },
        { path: '/references/MUSIC', reason: track },
        { path: '/references/PUBLISHED_CONTENT_CONTEXT', reason: content },
        { path: '/references/ACTIVE_RENDER', reason: job },
        { path: '/references/RENDER_INPUT_UNVERIFIED', reason: randomUUID() },
      ];
      await page.getByRole('button', { name: '파일 지우기' }).click();
      // 시험 파일은 그림이 아니라 미리보기 오류도 alert 로 뜬다
      const box = page.getByRole('alert').filter({ hasText: '지우지 않았습니다' });
      await expect(box.getByRole('list', { name: '쓰이는 곳', exact: true }).getByRole('listitem')).toHaveCount(3);
      await expect(box.getByRole('list', { name: '썼는지 확인할 수 없는 곳' }).getByRole('listitem')).toHaveCount(2);
      for (const [name, href] of [
        ['음악 열기', `/sounds/view?id=${track}`],
        ['공개한 콘텐츠 열기', `/contents/view?id=${content}`],
        ['합성 작업 열기', `/jobs/view?id=${job}`],
      ]) await expect(box.getByRole('link', { name })).toHaveAttribute('href', href);
      await expectNoOverflow(page);
      expect(assets.size).toBe(2);
      await page.getByRole('link', { name: '이 채널의 파일 보관함' }).click();
      await expect(page.getByText(note)).toBeVisible();
    });

    test('지운 뒤 응답이 끊기면 파일이 없는 것을 읽어 알린다', async ({ page }) => {
      cutDelete = true;
      await page.getByRole('button', { name: '파일 지우기' }).click();
      await expect(page.getByText(/파일이 지워졌거나 볼 권한이 없어졌습니다/)).toBeVisible();
      await expectNoOverflow(page);
      expect([deletes, assets.size]).toEqual([1, 1]);
    });
  });
}
