import { expect, test, type Page } from '@playwright/test';
import { expectNoOverflow } from './support';

const channelId = '3f0c2a10-1111-4222-8333-444455556666';
const contentId = '5b0c2a10-1111-4222-8333-444455556666';
const topicId = '6c0c2a10-1111-4222-8333-444455556666';
const revisionId = '8c7b6a59-4444-4555-8666-ddddeeeeffff';
const at = '2026-10-01T03:04:05Z';
const hash = '1'.repeat(64);

async function fakeApi(page: Page, state = 'SCRIPT_READY') {
  const server = { state, version: 4 };
  const items = [{ approvalId: 'a-1', decision: 'REJECT', subjectHash: hash, notes: '도입의 연도를 다시 확인해 주세요', decidedAt: at }];
  const sent: { key: string; body: unknown }[] = [];
  // 가짜 세션이라 하나라도 실제 API 로 가면 401 을 받아 로그인 화면으로 바뀐다
  await page.route('**/api/v1/**', async (route) => {
    const request = route.request();
    const path = new URL(request.url()).pathname.slice('/api/v1'.length);
    const send = (json: unknown, status = 200) => route.fulfill({ status, json });
    const fail = (status: number, code: string) => send({ code, message: '처리할 수 없습니다', traceId: 'test', details: [] }, status);
    if (path === '/auth/session') return send({
      user: { userId: 'operator', loginId: 'operator', admin: false }, csrfToken: 'b'.repeat(64),
      expiresAt: '2099-01-01T00:00:00Z', mfa: { enrolled: false, pending: false, verifiedAt: null },
    });
    if (path === '/channels') return send({
      items: [{ channelId, slug: 'history', name: '역사 채널', locale: 'ko-KR', zoneId: 'Asia/Seoul', createdAt: at }], nextCursor: null,
    });
    if (path === `/contents/${contentId}`) return send({
      contentId, channelId, topic: { topicId, title: '한글의 역사' }, createdAt: at, updatedAt: at,
      currentRevision: { revisionId, revisionNo: 1, contentHash: '3'.repeat(64) }, version: server.version, state: server.state,
    });
    if (path.endsWith('/events')) return route.fulfill({ contentType: 'text/event-stream', body: 'retry: 10000\n\n' });
    if (path === `/contents/${contentId}/revisions/1`) return send({
      contentId, revisionId, revisionNo: 1, title: '한글 대본', createdAt: at, sceneCount: 1,
      contentHash: '3'.repeat(64), scriptSubjectHash: hash, source: null,
      scenes: [{ sceneId: channelId, seq: 1, narration: '문장', caption: '자막', durationMs: 3500, imagePrompt: null, videoPrompt: null }],
    });
    if (path === `/revisions/${revisionId}/script-approvals`) {
      if (request.method() === 'GET') return send({ items, effectiveApprovalId: null, reapproval: null });
      const body = request.postDataJSON();
      sent.push({ key: request.headers()['idempotency-key'], body });
      items.unshift({ ...items[0], approvalId: 'a-2', decision: body.decision, notes: body.notes });
      server.state = 'SCRIPT_READY';
      server.version++;
      return send({ approvalId: 'a-2' }, 201);
    }
    if (path === `/revisions/${revisionId}/script-review-requests`) {
      sent.push({ key: request.headers()['idempotency-key'], body: request.postDataJSON() });
      // 첫 요청이 닿기 직전에 다른 사람이 콘텐츠를 바꿨다
      if (sent.length === 1) {
        server.version++;
        return fail(409, 'APPROVAL_STALE');
      }
      server.state = 'AWAITING_SCRIPT_REVIEW';
      server.version++;
      return send({ contentId, revisionId, state: server.state, version: server.version });
    }
    return fail(404, 'RESOURCE_NOT_FOUND');
  });
  return sent;
}

for (const width of [360, 1280]) {
  test(`반려된 대본의 검수를 거절된 뒤 다시 확인하고 요청해 승인 구역까지 간다 (${width}px)`, async ({ page }) => {
    await page.setViewportSize({ width, height: 740 });
    const sent = await fakeApi(page);
    await page.goto(`/contents/view?id=${contentId}`);
    const region = page.getByRole('region', { name: '대본 검수 요청' });
    const ask = region.getByRole('button', { name: '대본 검수 요청' });
    const confirmation = region.getByRole('group', { name: '대본 검수 요청 확인' });
    await expect(region).toContainText('서버가 사실을 확인하지 않습니다');
    await expect(region).toContainText('반려 메모: 도입의 연도를 다시 확인해 주세요');
    await ask.click();
    await expect(confirmation).toBeFocused();
    await expect(confirmation).toContainText('요청은 승인이 아닙니다');
    expect((await ask.boundingBox())!.height).toBeGreaterThanOrEqual(44);
    await expectNoOverflow(page);

    await ask.click();
    await expect(region.getByRole('alert')).toContainText('검수를 요청하지 못했습니다');
    await expect(confirmation).toHaveCount(0);
    await expectNoOverflow(page);

    await expect(page.getByText('진행 버전 5')).toBeVisible();
    await ask.click();
    await ask.click();
    await expect(page.getByRole('button', { name: '대본과 장면 승인' })).toBeVisible();
    await expect(region.getByRole('status')).toContainText('대본 검수를 요청했습니다. 아직 승인되지 않았습니다.');
    await expect(region.getByRole('alert')).toHaveCount(0);
    await expect(page.getByText('반려 메모: 도입의 연도를 다시 확인해 주세요')).toBeVisible();
    await expect(region).toBeFocused();
    await expectNoOverflow(page);
    expect(sent.map(({ body }) => body)).toEqual(Array(2).fill({ subjectVersion: 1, subjectHash: hash }));
    expect(sent.every(({ key }) => key)).toBe(true);
  });

  test(`첫 검수에서 메모를 적어 반려하면 대본 준비됨으로 돌아가 메모가 보인다 (${width}px)`, async ({ page }) => {
    await page.setViewportSize({ width, height: 740 });
    // 제작 설정은 404 다. 반려에는 필요 없다
    const sent = await fakeApi(page, 'AWAITING_SCRIPT_REVIEW');
    await page.goto(`/contents/view?id=${contentId}`);
    const reject = page.getByRole('button', { name: '대본 반려' });
    const confirmation = page.getByRole('group', { name: '대본 반려 확인' });
    await reject.click();
    await expect(confirmation).toBeFocused();
    await expect(confirmation).toContainText('승인하려면 대본 아래에서 검수를 먼저 요청해야 합니다');
    await confirmation.getByLabel('반려 메모 (선택)').fill('두 번째 장면의 자막을 줄이세요');
    expect((await reject.boundingBox())!.height).toBeGreaterThanOrEqual(44);
    await expectNoOverflow(page);

    await reject.click();
    await expect(page.getByText('대본 준비됨', { exact: true })).toBeVisible();
    const region = page.getByRole('region', { name: '대본 검수 요청' });
    await expect(region).toContainText('반려 메모: 두 번째 장면의 자막을 줄이세요');
    await expect(region.getByRole('status')).toContainText('대본을 반려했습니다.');
    await expect(region).toBeFocused();
    await expect(reject).toHaveCount(0);
    await expect(page.getByRole('button', { name: '대본과 장면 승인' })).toHaveCount(0);
    await expectNoOverflow(page);
    expect(sent.map(({ body }) => body)).toEqual([{
      decision: 'REJECT', subjectVersion: 1, subjectHash: hash, lastDecisionId: 'a-1', notes: '두 번째 장면의 자막을 줄이세요',
    }]);
  });
}
