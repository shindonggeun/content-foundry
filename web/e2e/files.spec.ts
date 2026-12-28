import { createHash, randomBytes, randomUUID } from 'node:crypto';
import { createServer, type IncomingMessage, type Server, type ServerResponse } from 'node:http';
import { expect, test } from '@playwright/test';

// 저장소가 켜진 API 를 흉내 낸다. 프록시와 브라우저는 실제다
test.use({ baseURL: 'http://127.0.0.1:3001' });

const channel = { channelId: randomUUID(), slug: 'history', locale: 'ko-KR', zoneId: 'Asia/Seoul', createdAt: '2026-10-01T03:04:05Z' };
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
/** 다음 올리기를 이만큼 받고 끊는다. */
let cutAfter: number | null;

test.beforeEach(async () => {
  assets = new Map();
  ranges = [];
  cutAfter = null;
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
  if (id === 'uploads') {
    const assetId = randomUUID();
    assets.set(assetId, { fields: JSON.parse(body.toString()), body: null, ready: false });
    return json(201, view(assetId, assets.get(assetId)!));
  }
  const asset = assets.get(id)!;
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
  res.writeHead(206, {
    'Content-Type': String(asset.fields.mediaType),
    'Content-Length': end - start + 1,
    'Content-Range': `bytes ${start}-${end}/${content.length}`,
    'Accept-Ranges': 'bytes',
  });
  res.end(content.subarray(start, end + 1));
}

const sha256 = (bytes: Buffer) => createHash('sha256').update(bytes).digest('hex');

test('10MB 를 넘는 파일이 그대로 도착하고, 올리다 끊기면 완료로 보이지 않으며 다시 시도로 끝난다', async ({ page }) => {
  const buffer = randomBytes(15 * 1024 * 1024);
  cutAfter = 12 * 1024 * 1024;
  await page.goto('/files');
  await page.getByLabel('채널', { exact: true }).selectOption('history');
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
