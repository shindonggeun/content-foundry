import { randomUUID } from 'node:crypto';
import { createServer, type IncomingMessage, type Server, type ServerResponse } from 'node:http';
import { expect, test, type Page } from '@playwright/test';
import { createChannel, expectNoOverflow, newSlug, notice, openLoggedIn } from './support';

test('새 채널의 소리 목록은 비어 있다', async ({ page }) => {
  const slug = newSlug().padEnd(80, 'x');
  await openLoggedIn(page);
  const channelName = await createChannel(page, slug);
  await page.getByRole('link', { name: `${channelName} 음악과 효과음` }).click();
  await expect(page.getByRole('heading', { name: `음악과 효과음 ${channelName}` })).toBeVisible();
  await expect(page.getByText('등록한 소리가 없습니다')).toBeVisible();
  await page.getByRole('button', { name: '효과음', exact: true }).click();
  await expect(page.getByText('등록한 효과음이 없습니다')).toBeVisible();
  await expectNoOverflow(page);
});

const channel = { channelId: randomUUID(), slug: 'history', name: '역사 이야기', locale: 'ko-KR', zoneId: 'Asia/Seoul', createdAt: '2026-10-01T03:04:05Z' };
const session = {
  user: { userId: randomUUID(), loginId: 'fake', admin: false },
  csrfToken: 'fake-csrf',
  expiresAt: new Date(Date.now() + 3_600_000).toISOString(),
  mfa: { enrolled: false, pending: false, verifiedAt: null },
};
const AUDIO_TRACKS = `/api/v1/channels/${channel.channelId}/audio-tracks`;

type Fields = Record<string, unknown>;
type Stored = { fields: Fields; body: Buffer; ready: boolean };
let server: Server;
let assets: Map<string, Stored>;
let tracks: Fields[];
let posts: { path: string; key: string; body: Fields }[];
/** 등록과 권리 기록의 다음 답. lose 는 기록한 뒤 답하지 않고 끊는다. */
let next: 'lose' | 'forbid' | null;

const assetView = (assetId: string, { fields, body, ready }: Stored) => ({
  assetId,
  durationMs: null,
  ...fields,
  sourceMode: 'MANUAL_IMPORT',
  rightsStatus: 'REVIEW_REQUIRED',
  status: ready ? 'READY' : 'PENDING',
  uploaded: body.length > 0,
  createdAt: channel.createdAt,
  expiresAt: session.expiresAt,
  readyAt: ready ? channel.createdAt : null,
  uploadUrl: ready ? null : `/api/v1/assets/${assetId}/content`,
  contentUrl: ready ? `/api/v1/assets/${assetId}/content` : null,
});

function newTrack(body: Fields): Fields {
  const track = {
    trackId: randomUUID(),
    channelId: channel.channelId,
    mood: null,
    bpm: null,
    loudnessLufs: null,
    effectPurpose: null,
    ...body,
    durationMs: assets.get(String(body.assetId))?.fields.durationMs ?? 1000,
    rightsStatus: 'REVIEW_REQUIRED',
    rights: null,
    createdAt: new Date().toISOString(),
  };
  tracks.unshift(track);
  return track;
}

async function answer(req: IncomingMessage, res: ServerResponse) {
  const json = (status: number, body: unknown) => res.writeHead(status, { 'Content-Type': 'application/json' }).end(JSON.stringify(body));
  const chunks: Buffer[] = [];
  for await (const chunk of req) chunks.push(chunk);
  const raw = Buffer.concat(chunks);
  const url = new URL(req.url!, 'http://api');
  const path = url.pathname;

  if (path === '/api/v1/auth/session') return json(200, session);
  if (path === '/api/v1/channels') return json(200, { items: [channel], nextCursor: null });
  if (path === AUDIO_TRACKS && req.method === 'GET') {
    const kind = url.searchParams.get('kind');
    return json(200, { items: tracks.filter((track) => !kind || track.kind === kind), nextCursor: null });
  }

  const [, trackId] = /^\/api\/v1\/audio-tracks\/([^/]+)/.exec(path) ?? [];
  if (trackId && req.method === 'GET') return json(200, tracks.find((track) => track.trackId === trackId));
  if (trackId || path === AUDIO_TRACKS) {
    const body = JSON.parse(raw.toString()) as Fields;
    posts.push({ path, key: String(req.headers['idempotency-key']), body });
    const now = next;
    next = null;
    if (now === 'forbid') {
      return json(403, { code: 'CHANNEL_ACCESS_DENIED', message: '이 채널에서 할 수 없는 일입니다', traceId: randomUUID(), details: [] });
    }
    let track: Fields;
    if (trackId) {
      track = tracks.find((item) => item.trackId === trackId)!;
      const empty = { licenseName: null, source: null, attributionText: null, evidenceAssetId: null, expiresAt: null, note: null };
      const confirmed = { confirmedBy: session.user.userId, confirmedAt: new Date().toISOString(), expired: false };
      const expiresAt = typeof body.expiresAt === 'string' ? body.expiresAt.replace('.000Z', 'Z') : null;
      Object.assign(track, { rightsStatus: body.decision, rights: { ...empty, ...body, expiresAt, ...confirmed } });
    } else {
      track = newTrack(body);
    }
    return now === 'lose' ? req.socket.destroy() : json(201, track);
  }

  const [, id, action = ''] = /^\/api\/v1\/assets\/([^/]+)\/?(\w*)/.exec(path)!;
  if (id === 'uploads') {
    const assetId = randomUUID();
    assets.set(assetId, { fields: JSON.parse(raw.toString()), body: Buffer.alloc(0), ready: false });
    return json(201, assetView(assetId, assets.get(assetId)!));
  }
  const asset = assets.get(id)!;
  if (req.method === 'PUT') {
    asset.body = raw;
    return res.writeHead(204).end();
  }
  if (action === 'complete') asset.ready = true;
  if (action !== 'content') return json(200, assetView(id, asset));
  res.writeHead(200, { 'Content-Type': String(asset.fields.mediaType), 'Content-Length': asset.body.length }).end(asset.body);
}

/** 1초짜리 무음 */
function wav(): Buffer {
  const rate = 8000;
  const header = Buffer.alloc(44);
  header.write('RIFF', 0);
  header.writeUInt32LE(36 + rate * 2, 4);
  header.write('WAVEfmt ', 8);
  header.writeUInt32LE(16, 16);
  header.writeUInt16LE(1, 20);
  header.writeUInt16LE(1, 22);
  header.writeUInt32LE(rate, 24);
  header.writeUInt32LE(rate * 2, 28);
  header.writeUInt16LE(2, 32);
  header.writeUInt16LE(16, 34);
  header.write('data', 36);
  header.writeUInt32LE(rate * 2, 40);
  return Buffer.concat([header, Buffer.alloc(rate * 2)]);
}

const press = (page: Page, name: string) => page.getByRole('button', { name, exact: true }).click();
const rightsPosts = () => posts.filter(({ path }) => path.endsWith('/rights'));

/** 파일을 거치지 않고 등록해 둔 소리를 연다. */
async function openTrack(page: Page) {
  const track = newTrack({ assetId: randomUUID(), kind: 'EFFECT', title: '휙', effectPurpose: 'TRANSITION' });
  await page.goto(`/sounds/view?id=${track.trackId}`);
  await page.getByRole('radio', { name: '사용 불가' }).check();
  await page.getByLabel('메모', { exact: true }).fill('계약 해지');
  await press(page, '내용 확인');
}

test.describe('저장소가 켜진 가짜 API', () => {
  // 프록시와 브라우저는 실제다
  test.use({ baseURL: 'http://127.0.0.1:3001' });

  test.beforeEach(async () => {
    [assets, tracks, posts, next] = [new Map(), [], [], null];
    server = createServer((req, res) => void answer(req, res).catch(() => res.destroy()));
    await new Promise<void>((resolve) => server.listen(18081, '127.0.0.1', resolve));
  });
  test.afterEach(async () => {
    server.closeAllConnections();
    await new Promise((resolve) => server.close(resolve));
  });

  for (const viewport of [{ width: 360, height: 740 }, { width: 1280, height: 800 }]) {
    test.describe(`너비 ${viewport.width}px`, () => {
      test.use({ viewport });

      test('가져온 음성을 등록하고, 증빙을 올려 권리를 기록하면 목록에 보인다', async ({ page }) => {
        await page.goto('/files');
        await page.getByLabel('채널', { exact: true }).selectOption('역사 이야기');
        await page.getByLabel('파일', { exact: true }).setInputFiles({ name: 'piano.wav', mimeType: 'audio/wav', buffer: wav() });
        await page.getByLabel('출처 메모').fill('직접 녹음');
        await press(page, '가져오기');
        await page.getByRole('link', { name: '음악·효과음으로 등록' }).click();

        const title = `${'긴제목'.repeat(20)}piano`;
        await page.getByRole('radio', { name: '음악' }).check();
        await page.getByLabel('제목').fill(title);
        await page.getByLabel('분위기').fill('calm');
        await page.getByLabel('통합 음량(LUFS)').fill('-14');
        await expectNoOverflow(page);
        await press(page, '내용 확인');
        await expect(page.getByRole('heading', { name: '이 내용으로 등록할까요?' })).toBeFocused();
        await expect(page.getByLabel('제목')).toBeHidden();
        await expectNoOverflow(page);
        expect(posts).toEqual([]);
        await press(page, '등록');

        await expect(page.getByRole('heading', { name: title })).toBeVisible();
        await expect(page.getByText('권리 기록 없음')).toBeVisible();
        const source = `https://music.example/${'a'.repeat(200)}`;
        await page.getByRole('radio', { name: '사용 가능' }).check();
        await page.getByLabel('라이선스 이름').fill('CC BY 4.0');
        await page.getByLabel('출처', { exact: true }).fill(source);
        await page.getByLabel('설명란 표시 문구').fill('음악: 피아노 (CC BY 4.0)');
        await page.getByLabel('쓸 수 있는 마지막 날').fill('2999-01-31');
        await page.getByLabel('올릴 이미지').setInputFiles('public/icon-192.png');
        await press(page, '이미지 올리기');
        await page.getByRole('radio', { name: /^icon-192\.png/ }).check();
        await expect(page.getByLabel('라이선스 이름')).toHaveValue('CC BY 4.0');
        await expectNoOverflow(page);
        await press(page, '내용 확인');

        await expect(page.getByRole('heading', { name: '이 내용으로 기록할까요?' })).toBeFocused();
        const preview = page.getByAltText('고른 증빙 이미지');
        await expect.poll(() => preview.evaluate((image: HTMLImageElement) => image.naturalWidth)).toBe(192);
        await expect(page.getByText(/2999\. 2\. 1\. .*부터 만료로 봅니다/)).toBeVisible();
        await expectNoOverflow(page);
        expect(rightsPosts()).toEqual([]);
        await press(page, '기록');

        await expect(page.getByText('기록했습니다')).toBeVisible();
        await expectNoOverflow(page);
        const expiresAt = await page.evaluate(() => new Date(2999, 1, 1).toISOString());
        expect(rightsPosts().map(({ body }) => body)).toEqual([
          {
            decision: 'CLEARED',
            licenseName: 'CC BY 4.0',
            source,
            attributionText: '음악: 피아노 (CC BY 4.0)',
            evidenceAssetId: [...assets.keys()][1],
            expiresAt,
          },
        ]);

        await page.getByRole('link', { name: '이 채널의 음악과 효과음' }).click();
        for (const text of ['음악', '1초', 'calm', '-14 LUFS']) {
          await expect(page.getByRole('main').getByRole('listitem').getByText(text, { exact: true })).toBeVisible();
        }
        await expect(page.getByText('사용 가능으로 기록됨')).toBeVisible();
        await expectNoOverflow(page);
        await press(page, '효과음');
        await expect(page.getByText('등록한 효과음이 없습니다')).toBeVisible();
      });

      test('권리를 기록할 수 없는 역할이면 알리고 입력을 남긴다', async ({ page }) => {
        await openTrack(page);
        next = 'forbid';
        await press(page, '기록');
        await expect(notice(page)).toContainText('REVIEWER 이상만');
        await expect(notice(page)).toContainText('HTTP 403 · CHANNEL_ACCESS_DENIED');
        await expect(page.getByLabel('메모', { exact: true })).toHaveValue('계약 해지');
        await expect(page.getByText('권리 기록 없음')).toBeVisible();
        await expectNoOverflow(page);
      });
    });
  }

  test('권리 기록의 응답을 잃어도 다시 보내지 않고 기록됐는지 확인한다', async ({ page }) => {
    await openTrack(page);
    next = 'lose';
    await press(page, '기록');
    await expect(page.getByText('기록했습니다')).toBeVisible();
    await expect(page.getByText('사용 불가로 기록됨')).toBeVisible();
    expect(rightsPosts()).toHaveLength(1);
  });

  test('등록의 응답을 잃어도 다시 보내지 않고 목록에서 찾는다', async ({ page }) => {
    const assetId = randomUUID();
    const fields = { channelId: channel.channelId, kind: 'AUDIO', mediaType: 'audio/wav', sizeBytes: 16_044, sourceNote: '녹음', durationMs: 1000 };
    assets.set(assetId, { fields, body: wav(), ready: true });
    await page.goto(`/sounds/new?asset=${assetId}`);
    await page.getByRole('radio', { name: '효과음' }).check();
    await page.getByLabel('제목').fill('휙');
    await page.getByRole('radio', { name: '전환' }).check();
    await press(page, '내용 확인');
    next = 'lose';
    await press(page, '등록');
    await page.getByRole('link', { name: '휙 상세' }).click();
    await expect(page.getByText('권리 기록 없음')).toBeVisible();
    expect(posts).toHaveLength(1);
  });
});
