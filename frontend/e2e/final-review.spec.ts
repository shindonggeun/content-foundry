import { randomUUID } from 'node:crypto';
import { readFileSync } from 'node:fs';
import { expect, test, type Page } from '@playwright/test';
import { expectNoOverflow } from './support';

const mp4 = readFileSync(new URL('./portrait.mp4', import.meta.url));
const [contentId, channelId, topicId, userId, revisionId, renderId, assetId, productionId, approvalId] = Array.from({ length: 9 }, () => randomUUID());
const at = '2026-11-01T00:00:00Z';
const hash = (letter: string) => letter.repeat(64);
const long = 'very-long-word'.repeat(20);
const APPROVE = '완성본 승인';
const REJECT = '완성본 반려';

/** 결정을 서버처럼 받는다. */
async function open(page: Page) {
  const server = {
    state: 'REVIEW_REQUIRED', subjectHash: hash('a'), broken: false, problems: [] as { sceneNo: number | null; reason: string }[],
    last: null as { approvalId: string; [name: string]: unknown } | null,
  };
  const sent: { path: string; body: Record<string, unknown> }[] = [];
  // 가짜 세션이라 하나라도 실제 API 로 가면 401 을 받아 로그인 화면으로 바뀐다
  await page.route('**/api/v1/**', (route) => {
    const request = route.request();
    const path = new URL(request.url()).pathname.slice('/api/v1'.length);
    const fail = (status: number, code: string) => route.fulfill({ status, json: { code, message: '처리할 수 없습니다', details: [], traceId: 'test' } });
    if (path === `/assets/${assetId}/content`) {
      // 받을 수는 있지만 재생할 수 없는 파일이다
      if (server.broken) return route.fulfill({ contentType: 'video/mp4', body: 'broken' });
      // 범위를 나눠 주지 않으면 재생 위치를 옮길 수 없다
      const from = Number(/^bytes=(\d+)-/.exec(request.headers().range ?? '')?.[1] ?? 0);
      return route.fulfill({ status: 206, contentType: 'video/mp4', body: mp4.subarray(from), headers: {
        'Accept-Ranges': 'bytes', 'Content-Range': `bytes ${from}-${mp4.length - 1}/${mp4.length}` } });
    }
    if (path === '/auth/session') return route.fulfill({ json: {
      user: { userId, loginId: 'tester', admin: false }, mfa: { enrolled: false, pending: false, verifiedAt: null },
      csrfToken: 'b'.repeat(64), expiresAt: '2099-01-01T00:00:00Z',
    } });
    if (path === '/channels') return route.fulfill({ json: { nextCursor: null, items: [
      { channelId, slug: 'history', name: '역사 채널', language: 'ko', timezone: 'Asia/Seoul', platform: 'YOUTUBE', mode: 'SEMI_AUTO', archivedAt: null, version: 1, myRole: 'REVIEWER' }] } });
    if (path === `/contents/${contentId}`) return route.fulfill({ headers: { ETag: '"3"' }, json: {
      contentId, channelId, state: server.state, version: 3, createdAt: at, updatedAt: at, archivedAt: null,
      topic: { topicId, title: `한글은 누가 만들었나 ${long}`, status: 'TRIAGED' },
      currentRevision: { revisionId, revisionNo: 3, title: '한글을 만든 까닭', authorType: 'HUMAN', scriptSubjectHash: hash('c'), createdAt: at },
    } });
    if (path === `/contents/${contentId}/final-review`) return route.fulfill({ json: {
      contentId, state: server.state, lastDecision: server.last, problems: server.problems,
      video: { renderId, productionId, productionNo: 2, revisionId, revisionNo: 3, assetId, sha256: hash('f'), sizeBytes: mp4.length, durationMs: 45000, createdAt: at, subjectHash: server.subjectHash },
    } });
    if (path === `/renders/${renderId}/approvals` && request.method() === 'POST') {
      const { notes = null, ...body } = request.postDataJSON();
      sent.push({ path, body: { ...body, notes } });
      if (body.subjectHash !== server.subjectHash) return fail(409, 'APPROVAL_STALE');
      server.last = { approvalId, subjectId: renderId, subjectVersion: 2, subjectHash: body.subjectHash, decision: body.decision, decidedAt: at, notes };
      server.state = body.decision === 'APPROVE' ? 'APPROVED' : 'ASSETS_PENDING';
      return route.fulfill({ status: 201, json: { approvalId, subjectId: renderId, subjectVersion: 2, subjectHash: body.subjectHash, decision: body.decision, decidedAt: at } });
    }
    return fail(404, 'RESOURCE_NOT_FOUND');
  });
  await page.goto(`/contents/final-review?id=${contentId}`);
  return { server, sent };
}

const area = (page: Page) => page.locator('#decision');
const result = (page: Page) => page.locator('#decision-result');
const press = (page: Page, name: string) => area(page).getByRole('button', { name });
const video = (page: Page) => page.getByLabel('완성본 영상');
/** 브라우저의 조작 막대는 접근성 이름으로 누를 수 없다. 45초를 다 기다리지 않게 빠르게 재생하고, 재생이 멈추거나 끝날 때까지 기다린다. */
const play = (page: Page, from: number, to: number) => video(page).evaluate(async (media: HTMLVideoElement, [from, to]) => {
  media.muted = true;
  media.playbackRate = 16;
  media.currentTime = from!;
  await media.play();
  await new Promise<void>((done) => {
    const check = () => {
      if (!media.ended && media.currentTime < to!) return;
      media.pause();
      media.removeEventListener('timeupdate', check);
      media.removeEventListener('ended', check);
      done();
    };
    media.addEventListener('timeupdate', check);
    media.addEventListener('ended', check);
  });
}, [from, to]);
const fits = async (page: Page) => {
  for (const control of await page.locator('main').locator('button, a, textarea, label:has(input)').all()) {
    if (await control.isVisible()) expect((await control.boundingBox())!.height, await control.innerText()).toBeGreaterThanOrEqual(44);
  }
  await expectNoOverflow(page);
};

for (const width of [360, 1280]) {
  test(`완성본을 끝까지 재생해야 승인하고, 권리가 바뀌면 승인이 끝났다고 알린다 (${width}px)`, async ({ page }) => {
    await page.setViewportSize({ width, height: 740 });
    const { server, sent } = await open(page);
    await expect(press(page, REJECT)).toBeVisible();
    await play(page, 40, 45);
    await expect(press(page, APPROVE)).toHaveCount(0);
    await fits(page);
    await play(page, 0, 41);
    await expect(page.getByText('완성본을 끝까지 재생했습니다.')).toBeVisible();
    await press(page, APPROVE).click();
    const confirmation = page.getByRole('group', { name: `${APPROVE} 확인` });
    await expect(confirmation).toBeFocused();
    await expect(confirmation).toContainText('승인해도 영상을 올리거나 공개하지 않습니다');

    // 확인하는 사이 권리가 바뀌었다
    server.subjectHash = hash('b');
    await press(page, APPROVE).click();
    await expect(result(page)).toContainText('승인을 보내지 않았습니다. 앞에서 본 것과 다릅니다. 바뀐 것: 완성본에 넣은 음악이나 효과음의 권리 기록.');
    expect(sent).toHaveLength(0);
    await press(page, APPROVE).click();
    await fits(page);
    await press(page, APPROVE).dblclick();
    await expect(result(page)).toHaveText('제작 2번의 완성본을 승인했습니다.');
    await expect(area(page)).toContainText('이 완성본의 승인이 유효합니다.');
    await expect(area(page)).toBeFocused();
    expect(sent).toEqual([{ path: `/renders/${renderId}/approvals`, body: { decision: 'APPROVE', subjectVersion: 2, subjectHash: hash('b'), lastDecisionId: null, notes: null } }]);
    await fits(page);

    server.subjectHash = hash('c');
    await page.reload();
    await expect(area(page)).toContainText('앞의 승인이 끝났습니다. 지금 유효한 승인이 없습니다.');
    await expect(area(page).getByRole('link', { name: '장면 영상 만들기' })).toHaveAttribute('href', `/scene-videos?id=${contentId}`);
    await expect(area(page).getByRole('button')).toHaveCount(0);
    await fits(page);
  });

  test(`승인할 수 없고 재생하지 못해도 이유를 적으면 반려한다 (${width}px)`, async ({ page }) => {
    await page.setViewportSize({ width, height: 740 });
    const { server, sent } = await open(page);
    Object.assign(server, { broken: true, problems: [{ sceneNo: null, reason: `완성본에 넣은 소리 '${long}'의 이용 기한이 지났습니다` }, { sceneNo: 2, reason: '이용 권리를 아직 확인하지 않았습니다' }] });
    await page.reload();
    await expect(page.getByText('완성본을 재생하지 못했습니다.')).toBeVisible();
    await page.getByRole('checkbox', { name: /다른 방법으로 끝까지 확인했습니다/ }).check();
    await expect(area(page)).toContainText('지금은 승인할 수 없습니다.');
    await expect(press(page, APPROVE)).toHaveCount(0);
    await fits(page);
    await press(page, REJECT).click();
    // 이유를 적기 전에는 눌러도 보내지 않는다
    await expect(press(page, REJECT)).toHaveAttribute('aria-disabled', 'true');
    await press(page, REJECT).click({ force: true });
    await page.getByLabel('반려하는 이유').fill(`2번 장면의 자막이 틀렸습니다\n${long}`);
    expect(sent).toHaveLength(0);
    await fits(page);
    await press(page, REJECT).click();
    await expect(result(page)).toHaveText('제작 2번의 완성본을 반려했습니다.');
    await expect(area(page)).toContainText('이 완성본을 반려했습니다. 다시 승인할 수 없습니다.');
    await expect(area(page).getByRole('link', { name: '1차 확인 열기' })).toBeVisible();
    await fits(page);
    expect(sent.map(({ body }) => [body.decision, body.notes])).toEqual([['REJECT', `2번 장면의 자막이 틀렸습니다\n${long}`]]);
  });
}
