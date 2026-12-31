import { expect, test, type Page } from '@playwright/test';
import { expectNoOverflow } from './support';

const channelId = '3f0c2a10-1111-4222-8333-444455556666';
const contentId = '5b0c2a10-1111-4222-8333-444455556666';
const topicId = '6c0c2a10-1111-4222-8333-444455556666';
const revisionId = '8c7b6a59-4444-4555-8666-ddddeeeeffff';
const at = '2026-10-01T03:04:05Z';
const hash = '1'.repeat(64);
const PROBLEM = '앱이 음성을 만드는 방식인데 등록된 음색이 없습니다. 제작 설정에서 음색을 고르거나 음성 방식을 바꿔 주세요';

type Voice = { voiceSource: 'SCENE_VIDEO' | 'APP_SPEECH'; voiceId: string | null };

/** 재승인의 판정만 서버처럼 한다. approved 는 앞 승인의 음성이고, 유효한 승인이 없으면 null 이다. */
async function fakeApi(page: Page, approved: Voice | null, now: Voice) {
  const server = { settings: { version: 7, ...now }, version: 4, state: 'RENDER_READY', approved, lost: false };
  const items = [{ approvalId: 'approval-1', decision: 'APPROVE', subjectHash: hash, notes: null as string | null, decidedAt: at }];
  const sent: { key: string; body: Record<string, unknown> }[] = [];
  const reapproval = () => {
    if (!['ASSETS_PENDING', 'RENDER_READY'].includes(server.state)) return null;
    const { version, voiceSource, voiceId } = server.settings;
    const same = server.approved?.voiceSource === voiceSource && (voiceSource === 'SCENE_VIDEO' || server.approved.voiceId === voiceId);
    if (same) return null;
    return {
      reason: server.approved ? 'VOICE_CHANGED' : 'NO_EFFECTIVE_APPROVAL', productionSettingsVersion: version, voiceSource, voiceId,
      problem: voiceSource === 'APP_SPEECH' && !voiceId ? PROBLEM : null,
    };
  };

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
      const again = reapproval();
      if (request.method() === 'GET') return send({
        items, effectiveApprovalId: server.approved && items[0].approvalId, reapproval: again,
      });
      const body = request.postDataJSON();
      sent.push({ key: request.headers()['idempotency-key'], body });
      if (body.productionSettingsVersion !== server.settings.version || body.lastDecisionId !== items[0].approvalId) return fail(409, 'APPROVAL_STALE');
      if (!again || (body.decision === 'REJECT' && again.reason === 'VOICE_CHANGED')) return fail(409, 'CONTENT_STATE_CONFLICT');
      if (body.decision === 'APPROVE' && again.problem) return fail(422, 'UNPROCESSABLE_REQUEST');
      server.state = body.decision === 'APPROVE' ? 'ASSETS_PENDING' : 'SCRIPT_READY';
      server.approved = body.decision === 'APPROVE' ? { ...server.settings } : null;
      server.version++;
      const approvalId = `approval-${items.length + 1}`;
      items.unshift({ approvalId, decision: body.decision, subjectHash: body.subjectHash, notes: body.notes ?? null, decidedAt: at });
      return server.lost ? route.abort() : send({ approvalId }, 201);
    }
    return fail(404, 'RESOURCE_NOT_FOUND');
  });
  return { server, sent };
}

const again = (page: Page) => page.getByRole('region', { name: '대본 다시 승인' });
/** 헤드리스 브라우저는 창을 가리지 않아, 돌아온 것을 직접 알린다. */
const comeBack = (page: Page) => page.evaluate(() => window.dispatchEvent(new Event('visibilitychange')));
const tall = async (page: Page) => {
  for (const button of await again(page).getByRole('button').or(again(page).getByRole('link')).all()) {
    expect((await button.boundingBox())!.height).toBeGreaterThanOrEqual(44);
  }
};

for (const width of [360, 1280]) {
  test(`음성을 바꾼 콘텐츠의 이유와 음성을 확인하고 대본을 고치지 않고 다시 승인한다 (${width}px)`, async ({ page }) => {
    await page.setViewportSize({ width, height: 740 });
    const { server, sent } = await fakeApi(page, { voiceSource: 'SCENE_VIDEO', voiceId: null }, { voiceSource: 'APP_SPEECH', voiceId: 'fake-ko' });
    await page.goto(`/contents/view?id=${contentId}`);
    const region = again(page);
    await expect(region).toContainText('승인한 뒤 음성 방식이나 음색이 바뀌었거나');
    await expect(region).toContainText('다시 승인하면 고정될 음성: 앱이 만드는 음성 · 음색 fake-ko');
    await expect(region.getByText(/^이 버전은 .*에 승인됐습니다/)).toBeVisible();
    await expect(region.getByRole('button', { name: '대본 반려' })).toHaveCount(0);
    await expectNoOverflow(page);
    const approve = region.getByRole('button', { name: '대본 다시 승인' });
    const confirmation = region.getByRole('group', { name: '대본 다시 승인 확인' });
    await approve.click();
    await expect(confirmation).toBeFocused();
    await expect(confirmation).toContainText('‘파일 준비 중’ 단계로 돌아가고');
    await tall(page);
    await expectNoOverflow(page);

    // 확인하는 동안 다른 사람이 음색을 바꿨다
    server.settings = { version: 8, voiceSource: 'APP_SPEECH', voiceId: 'fake-ko-2' };
    await approve.click();
    await expect(region.getByText(/바뀌어 실행하지 않았습니다/)).toBeVisible();
    await expect(confirmation).toHaveCount(0);
    await expect(region).toContainText('음색 fake-ko-2');
    expect(sent).toHaveLength(0);
    await expectNoOverflow(page);

    await approve.click();
    await approve.click();
    await expect(page.getByText('파일 준비 중', { exact: true })).toBeVisible();
    await expect(region.getByRole('status')).toHaveText('대본을 다시 승인했습니다. 콘텐츠는 ‘파일 준비 중’ 단계부터 다시 진행합니다.');
    await expect(region.getByRole('button')).toHaveCount(0);
    await expect(region).toBeFocused();
    await expect(page.getByRole('region', { name: '제작 계획 미리보기' })).toBeVisible();
    await expectNoOverflow(page);
    expect(sent.map(({ body }) => body)).toEqual([
      { decision: 'APPROVE', subjectVersion: 1, subjectHash: hash, productionSettingsVersion: 8, lastDecisionId: 'approval-1' },
    ]);
    expect(sent[0].key).toBeTruthy();
  });

  test(`유효한 승인이 없고 음색이 없어 막힌 대본을 반려한다 (${width}px)`, async ({ page }) => {
    await page.setViewportSize({ width, height: 740 });
    const { server, sent } = await fakeApi(page, null, { voiceSource: 'APP_SPEECH', voiceId: null });
    await page.goto(`/contents/view?id=${contentId}`);
    const region = again(page);
    await expect(region).toContainText('지금 유효한 승인이 없습니다');
    await expect(region).toContainText(PROBLEM);
    await expect(region.getByRole('link', { name: '제작 설정 열기 (새 창)' })).toHaveAttribute('href', `/channels/settings?id=${channelId}`);
    await expect(region.getByRole('link', { name: '연결한 근거 확인하기' })).toHaveAttribute('href', `/topics/research?id=${topicId}&content=${contentId}`);
    const approve = region.getByRole('button', { name: '대본 다시 승인' });
    await expect(approve).toHaveCount(0);
    await tall(page);
    await expectNoOverflow(page);

    // 다른 창에서 음색을 정하고 돌아오면 승인할 수 있고, 되돌리면 다시 막힌다
    server.settings = { version: 8, voiceSource: 'APP_SPEECH', voiceId: 'fake-ko' };
    await comeBack(page);
    await expect(approve).toBeVisible();
    server.settings = { version: 9, voiceSource: 'APP_SPEECH', voiceId: null };
    await comeBack(page);
    await expect(approve).toHaveCount(0);

    const reject = region.getByRole('button', { name: '대본 반려' });
    await reject.click();
    await expect(region.getByRole('group', { name: '대본 반려 확인' })).toContainText('다시 승인하려면 대본 아래에서 검수를 먼저 요청해야 합니다');
    await region.getByLabel('반려 메모 (선택)').fill('근거를 다시 확인한 뒤 고칩니다');
    await tall(page);
    await expectNoOverflow(page);
    // 저장은 됐지만 응답을 잃었다
    server.lost = true;
    await reject.click();
    await expect(page.getByText('대본 준비됨', { exact: true })).toBeVisible();
    await expect(region.getByRole('status')).toContainText('같은 결정(반려)이 저장돼 있습니다. 다른 사람이 한 결정인지는 알 수 없습니다. 콘텐츠는 검수 전인');
    await expect(region.getByRole('button')).toHaveCount(0);
    await expect(region).toBeFocused();
    await expectNoOverflow(page);
    expect(sent.map(({ body }) => body)).toEqual([{
      decision: 'REJECT', subjectVersion: 1, subjectHash: hash, productionSettingsVersion: 9, lastDecisionId: 'approval-1', notes: '근거를 다시 확인한 뒤 고칩니다',
    }]);
  });
}
