import { randomUUID } from 'node:crypto';
import { createServer, type IncomingMessage, type Server, type ServerResponse } from 'node:http';
import { expect, test, type Page } from '@playwright/test';
import { createChannel, expectNoOverflow, logIn, newSlug, notice } from './support';

const WIDTHS = [{ width: 360, height: 740 }, { width: 1280, height: 800 }];
const SOURCE = `https://tool.example/${'a'.repeat(200)}`;
const press = (page: Page, name: string) => page.getByRole('button', { name, exact: true }).click();

/** 영상을 가져와 파일 화면을 연다. 저장소가 꺼진 API 면 false 다. */
async function importVideo(page: Page, channelName: string, sourceNote: string): Promise<boolean> {
  await page.goto('/files');
  await page.getByLabel('채널', { exact: true }).selectOption({ label: channelName });
  await page.getByLabel('파일', { exact: true }).setInputFiles('e2e/portrait.mp4');
  await page.getByLabel('출처 메모').fill(sourceNote);
  await press(page, '가져오기');
  const opened = page.getByRole('link', { name: '열기', exact: true });
  await expect(opened.or(notice(page)).first()).toBeVisible();
  if (await notice(page).filter({ hasText: 'STORAGE_UNAVAILABLE' }).count()) return false;
  await opened.click();
  await expect(page).toHaveURL(/\/files\/view\?id=/);
  return true;
}

/** 확인 단계에서 증빙을 보고 직접 확인을 켜서 기록한다. */
async function recordCleared(page: Page) {
  await press(page, '내용 확인');
  await expect(page.getByRole('heading', { name: '이 내용으로 기록할까요?' })).toBeFocused();
  const preview = page.getByAltText('고른 증빙 이미지');
  await expect.poll(() => preview.evaluate((image: HTMLImageElement) => image.naturalWidth)).toBe(192);
  await expectNoOverflow(page);
  const record = page.getByRole('button', { name: '기록', exact: true });
  await expect(record).toHaveAttribute('aria-disabled', 'true');
  await page.getByRole('checkbox', { name: /직접 읽었고/ }).check();
  await expect(record).toHaveAttribute('aria-disabled', 'false');
  await record.click();
  await expect(page.getByRole('heading', { name: '마지막 권리 기록' })).toBeFocused();
  await expect(page.getByText('기록했습니다')).toBeVisible();
  await expect(page.getByText('사용 가능으로 기록됨')).toBeVisible();
  await expectNoOverflow(page);
}

/** 첫 영상은 이미 파일 화면에 열려 있다. */
async function walk(page: Page, channelName: string, refusal: RegExp) {
  await expect(page.getByText('이용 권리 확인 안 됨')).toBeVisible();
  await expectNoOverflow(page);
  await page.getByRole('link', { name: '이용 권리 확인하기' }).click();
  await expect(page).toHaveURL(/\/files\/rights\?id=/);
  await expect(page.getByText('권리 기록 없음')).toBeVisible();
  await expect(page.locator('video')).toBeVisible();
  await expectNoOverflow(page);

  await page.getByRole('radio', { name: '사용 가능' }).check();
  await page.getByLabel('만든 도구').fill('영상 도구');
  await page.getByLabel('이용 조건의 이름').fill('유료 요금제 약관');
  await page.getByLabel('이용 조건을 본 곳').fill(SOURCE);
  await page.getByLabel('쓸 수 있는 마지막 날').fill('2999-01-31');
  await page.getByLabel('올릴 이미지').setInputFiles('public/icon-192.png');
  await press(page, '이미지 올리기');
  await page.getByRole('radio', { name: /^icon-192\.png/ }).check();
  await expectNoOverflow(page);
  await recordCleared(page);

  // 기한이 있는 확인은 파일의 값에는 나타나지 않지만 파일 화면은 확인됨으로 보인다
  await page.getByRole('link', { name: '파일 열기' }).click();
  await expect(page.getByText('이용 권리 확인됨')).toBeVisible();

  await importVideo(page, channelName, '둘째 장면');
  await page.getByRole('link', { name: '이용 권리 확인하기' }).click();
  await page.getByRole('radio', { name: '사용 가능' }).check();
  await press(page, '다른 영상의 기록 불러오기');
  await page.getByRole('radio', { name: /^첫 장면/ }).check();
  await press(page, '고른 영상의 기록으로 채우기');
  await expect(page.getByText(/칸을 채웠습니다/)).toBeVisible();
  await expect(page.getByLabel('이용 조건을 본 곳')).toHaveValue(SOURCE);
  await expect(page.getByLabel('쓸 수 있는 마지막 날')).toHaveValue('2999-01-31');
  await expect(page.getByRole('radio', { name: '불러온 기록의 증빙 이미지' })).toBeChecked();
  await expectNoOverflow(page);
  await recordCleared(page);

  // 이미 기록이 있는 영상을 다시 확인한다. 앞 기록이 칸을 채우고 기한은 비어 있다
  await page.getByRole('radio', { name: '사용 가능' }).check();
  await expect(page.getByText(/이미 확인한 영상입니다/).filter({ visible: true })).toBeVisible();
  await page.getByRole('radio', { name: '마지막 기록의 증빙 이미지' }).check();
  await recordCleared(page);
  await expect(page.getByText('기한 없음', { exact: true })).toBeVisible();

  await page.getByRole('radio', { name: '사용 불가(앞의 확인 거두기)' }).check();
  await page.getByLabel('메모', { exact: true }).fill('다시 확인할 때까지 쓰지 않음');
  await press(page, '내용 확인');
  await expect(page.getByText(/최종 영상 승인이 모두 끝나고/).filter({ visible: true })).toBeVisible();
  await expectNoOverflow(page);
  await press(page, '기록');
  await expect(page.getByText('사용 불가로 기록됨')).toBeVisible();

  await page.getByRole('link', { name: '파일 열기' }).click();
  await expect(page.getByText('공개할 수 없음')).toBeVisible();
  await press(page, '파일 지우기');
  await page.getByRole('group', { name: '파일 지우기 확인' }).getByRole('button', { name: '파일 지우기' }).click();
  await expect(notice(page)).toContainText('지우지 않았습니다');
  await expect(notice(page)).toContainText(refusal);
  await expectNoOverflow(page);
}

// 너비마다의 모양은 아래의 가짜 API 가 본다
test.describe('실제 API', () => {
  test('없는 파일은 찾을 수 없다고 하고 폼을 열지 않는다', async ({ page }) => {
    await logIn(page, `/files/rights?id=${randomUUID()}`);
    await expect(notice(page)).toContainText('HTTP 404 · RESOURCE_NOT_FOUND');
    await expect(page.getByRole('radio')).toHaveCount(0);
    await expectNoOverflow(page);
  });

  // CI 의 API 는 저장소가 꺼져 있다. 같은 흐름을 아래에서 가짜 API 로도 본다
  test('가져온 영상의 권리를 기록하고, 다른 영상에서 불러오고, 거둔다', async ({ page }) => {
    await logIn(page);
    const channelName = await createChannel(page, newSlug());
    const stored = await importVideo(page, channelName, '첫 장면');
    test.skip(!stored, '이 API 의 저장소가 꺼져 있다');
    // 서버가 삭제를 켜지 않았으면 사용처를 세기 전에 거절한다
    await walk(page, channelName, /이 영상의 이용 권리 기록 1건|파일 삭제를 켜지 않은/);
  });
});

const channel = {
  channelId: randomUUID(), slug: 'history', name: '역사 이야기', locale: 'ko-KR', zoneId: 'Asia/Seoul', createdAt: '2026-10-01T03:04:05Z',
};
const session = {
  user: { userId: randomUUID(), loginId: 'fake', admin: false },
  csrfToken: 'fake-csrf',
  expiresAt: new Date(Date.now() + 3_600_000).toISOString(),
  mfa: { enrolled: false, pending: false, verifiedAt: null },
};
const NOTHING = {
  toolName: null, licenseName: null, source: null, attributionText: null, evidenceAssetId: null, expiresAt: null, note: null,
};

type Fields = Record<string, unknown>;
type Stored = { fields: Fields; body: Buffer; ready: boolean; rights: Fields | null };
let server: Server;
let assets: Map<string, Stored>;
let posts: Fields[];
let myRole: string;

/** 기한이 있는 확인은 파일의 값에 나타나지 않는다. */
const fileStatus = (rights: Fields | null) => (!rights || (rights.decision === 'CLEARED' && rights.expiresAt) ? 'REVIEW_REQUIRED' : rights.decision);

const view = (assetId: string, { fields, body, ready, rights }: Stored) => ({
  assetId,
  durationMs: null,
  ...fields,
  sourceMode: 'MANUAL_IMPORT',
  rightsStatus: fileStatus(rights),
  status: ready ? 'READY' : 'PENDING',
  uploaded: body.length > 0,
  createdAt: channel.createdAt,
  expiresAt: session.expiresAt,
  readyAt: ready ? channel.createdAt : null,
  uploadUrl: ready ? null : `/api/v1/assets/${assetId}/content`,
  contentUrl: ready ? `/api/v1/assets/${assetId}/content` : null,
});

async function answer(req: IncomingMessage, res: ServerResponse) {
  const json = (status: number, body: unknown) => res.writeHead(status, { 'Content-Type': 'application/json' }).end(JSON.stringify(body));
  const fail = (status: number, code: string, details: { path: string; reason: string }[] = []) =>
    json(status, { code, message: '거절', traceId: randomUUID(), details });
  const chunks: Buffer[] = [];
  for await (const chunk of req) chunks.push(chunk);
  const raw = Buffer.concat(chunks);
  const url = new URL(req.url!, 'http://api');

  if (url.pathname === '/api/v1/auth/session') return json(200, session);
  if (url.pathname === '/api/v1/channels') return json(200, { items: [{ ...channel, myRole }], nextCursor: null });
  if (url.pathname === `/api/v1/channels/${channel.channelId}/assets`) {
    const kind = url.searchParams.get('kind');
    const items = [...assets].filter(([, { fields, ready }]) => ready && (!kind || fields.kind === kind));
    return json(200, { items: items.map(([id, stored]) => view(id, stored)), nextCursor: null });
  }

  const [, id = '', action = ''] = /^\/api\/v1\/assets\/([^/]+)\/?(\w*)/.exec(url.pathname) ?? [];
  if (id === 'uploads') {
    const assetId = randomUUID();
    assets.set(assetId, { fields: JSON.parse(raw.toString()), body: Buffer.alloc(0), ready: false, rights: null });
    return json(201, view(assetId, assets.get(assetId)!));
  }
  const asset = assets.get(id);
  if (!asset) return fail(404, 'RESOURCE_NOT_FOUND');
  if (action === 'rights') {
    if (req.method === 'POST') {
      const { lastRightsId = null, ...body } = JSON.parse(raw.toString()) as Fields;
      posts.push({ ...body, lastRightsId });
      if (body.decision === 'CLEARED' && lastRightsId !== (asset.rights?.rightsId ?? null)) return fail(409, 'APPROVAL_STALE');
      asset.rights = {
        ...NOTHING, ...body, rightsId: randomUUID(), confirmedBy: session.user.userId, confirmedAt: new Date().toISOString(), expired: false,
      };
    }
    return json(req.method === 'POST' ? 201 : 200, {
      assetId: id, rightsStatus: asset.rights?.decision ?? 'REVIEW_REQUIRED', rights: asset.rights,
    });
  }
  if (req.method === 'DELETE') {
    return fail(409, 'ASSET_STATE_CONFLICT', [{ path: '/references/ASSET_RIGHTS', reason: String(asset.rights?.rightsId) }]);
  }
  if (req.method === 'PUT') {
    asset.body = raw;
    return res.writeHead(204).end();
  }
  if (action === 'complete') asset.ready = true;
  if (action !== 'content') return json(200, view(id, asset));
  res.writeHead(200, { 'Content-Type': String(asset.fields.mediaType), 'Content-Length': asset.body.length }).end(asset.body);
}

test.describe('저장소가 켜진 가짜 API', () => {
  // 프록시와 브라우저는 실제다
  test.use({ baseURL: 'http://127.0.0.1:3001' });

  test.beforeEach(async () => {
    [assets, posts, myRole] = [new Map(), [], 'REVIEWER'];
    server = createServer((req, res) => void answer(req, res).catch(() => res.destroy()));
    await new Promise<void>((resolve) => server.listen(18081, '127.0.0.1', resolve));
  });
  test.afterEach(async () => {
    server.closeAllConnections();
    await new Promise((resolve) => server.close(resolve));
  });

  for (const viewport of WIDTHS) {
    test.describe(`너비 ${viewport.width}px`, () => {
      test.use({ viewport });

      test('가져온 영상의 권리를 기록하고, 다른 영상에서 불러오고, 거둔다', async ({ page }) => {
        expect(await importVideo(page, channel.name, '첫 장면')).toBe(true);
        await walk(page, channel.name, /이 영상의 이용 권리 기록 1건/);
        const expiresAt = await page.evaluate(() => new Date(2999, 1, 1).toISOString());
        const unlimited = {
          decision: 'CLEARED',
          toolName: '영상 도구',
          licenseName: '유료 요금제 약관',
          source: SOURCE,
          evidenceAssetId: [...assets].find(([, { fields }]) => fields.kind === 'IMAGE')![0],
          lastRightsId: null,
        };
        const cleared = { ...unlimited, expiresAt };
        const last = expect.stringMatching(/^[0-9a-f-]{36}$/) as unknown;
        expect(posts).toEqual([
          cleared,
          cleared,
          { ...unlimited, lastRightsId: last },
          { decision: 'NOT_PUBLISHABLE', note: '다시 확인할 때까지 쓰지 않음', lastRightsId: null },
        ]);
      });
    });
  }

  test('EDITOR 에게는 기록 폼 없이 지금 권리만 보인다', async ({ page }) => {
    myRole = 'EDITOR';
    await importVideo(page, channel.name, '첫 장면');
    await page.getByRole('link', { name: '이용 권리 보기' }).click();
    await expect(page.getByText('권리 기록 없음')).toBeVisible();
    await expect(page.getByText(/REVIEWER 이상만 기록할 수 있습니다/)).toBeVisible();
    await expect(page.getByRole('radio')).toHaveCount(0);
    await expectNoOverflow(page);
  });
});
