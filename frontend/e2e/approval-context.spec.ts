import { randomUUID } from 'node:crypto';
import { expect, test } from '@playwright/test';
import { expectNoOverflow } from './support';

test('360px 승인 전 요약은 동시 변경 뒤 새 버전과 출처 누락을 표시하고 재확인을 기다린다', async ({ page }) => {
  await page.setViewportSize({ width: 360, height: 740 });
  const userId = randomUUID();
  const channelId = randomUUID();
  const contentId = randomUUID();
  const topic = { topicId: randomUUID(), title: '한글의 역사' };
  const createdAt = new Date().toISOString();
  const csrfToken = 'b'.repeat(64);
  const versions = [1, 2].map(no => ({
    contentId, revisionId: randomUUID(), revisionNo: no, title: `한글 대본 ${no}`, createdAt,
    sceneCount: 1, contentHash: String(no + 2).repeat(64), scriptSubjectHash: String(no).repeat(64),
    scenes: [{ sceneId: randomUUID(), seq: 1, narration: `문장 ${no}`, caption: '자막', durationMs: 3500,
      imagePrompt: null, videoPrompt: 'pan'.repeat(40) }],
    source: no === 1 ? { conversationId: randomUUID(), messageId: randomUUID(), sceneSeq: null,
      template: null, provider: null, model: null, importedFrom: 'OTHER' } : null,
  }));
  let current = versions[0];
  let approved = false;
  const keys: string[] = [];
  await page.route('**/api/v1/**', async route => {
    const request = route.request();
    const path = new URL(request.url()).pathname.slice('/api/v1'.length);
    if (path === '/auth/session') return route.fulfill({ json: {
      user: { userId, loginId: 'tester', admin: false },
      mfa: { enrolled: false, pending: false }, csrfToken, expiresAt: new Date(Date.now() + 3600000).toISOString(),
    } });
    if (path === '/channels') return route.fulfill({ json: { items: [{ channelId, slug: 'history' }], nextCursor: null } });
    if (path === `/channels/${channelId}/production-settings`) return route.fulfill({ json: {
      channelId, version: 4, usingDefaults: false, voiceSourceChosen: true,
      settings: { voiceSource: 'SCENE_VIDEO', voiceId: null, productionModePriority: ['AI_VIDEO_INCLUDED', 'IMAGE_CENTRIC'] },
    } });
    if (path === `/contents/${contentId}`) return route.fulfill({ json: {
      contentId, channelId, topic, currentRevision: current, createdAt, updatedAt: createdAt,
      version: approved ? 3 : current.revisionNo, state: approved ? 'ASSETS_PENDING' : 'AWAITING_SCRIPT_REVIEW',
    } });
    if (path.endsWith('/events')) return route.fulfill({ contentType: 'text/event-stream', body: 'retry: 10000\n\n' });
    if (path.startsWith(`/contents/${contentId}/revisions/`)) {
      return route.fulfill({ json: versions[Number(path.split('/').pop()) - 1] });
    }
    if (path.endsWith('/script-approvals')) {
      // 지난 버전의 이력도 서버는 200 으로 답한다. 결정은 지금 버전에만 보낸다
      if (request.method() === 'GET') return route.fulfill({ json: { items: [], effectiveApprovalId: null, reapproval: null } });
      expect(path).toBe(`/revisions/${current.revisionId}/script-approvals`);
      expect(request.method()).toBe('POST');
      expect(request.headers()['x-csrf-token']).toBe(csrfToken);
      const key = request.headers()['idempotency-key'];
      expect(key).toBeTruthy();
      expect(keys).not.toContain(key);
      keys.push(key);
      expect(request.postDataJSON()).toEqual({
        decision: 'APPROVE', subjectVersion: current.revisionNo, subjectHash: current.scriptSubjectHash,
        productionSettingsVersion: 4, lastDecisionId: null,
      });
      if (keys.length === 1) {
        current = versions[1];
        return route.fulfill({ status: 409, json: { code: 'APPROVAL_STALE', message: '상태 변경', details: [], traceId: 'test' } });
      }
      approved = true;
      return route.fulfill({ status: 201, json: request.postDataJSON() });
    }
    return route.fulfill({ status: 404 });
  });

  await page.goto(`/contents/view?id=${contentId}`);
  const context = page.getByRole('region', { name: '승인 전 확인' });
  const approve = page.getByRole('button', { name: '대본과 장면 승인', exact: true });
  await expect(context.getByText(topic.title)).toBeVisible();
  await expect(context.getByText('대본 전체 · 가져온 답변 연결')).toBeVisible();
  await expect(context.getByText('AI 영상 포함 → 이미지 중심')).toBeVisible();
  await expect(context.getByText(/승인한 뒤 대본 위의 ‘제작 계획 미리보기’에서/)).toBeVisible();
  await expect(context.getByText(/대본 승인만으로 제작이나 공개가 시작되지 않습니다/)).toBeVisible();
  await expect(page.getByRole('region', { name: '제작 계획 미리보기' })).toHaveCount(0);
  await context.getByText(/장면 1개 · 목표 3.5초/).click();
  await expect(context.getByText('내레이션 · 문장 1')).toBeVisible();
  await expectNoOverflow(page);
  const box = await context.boundingBox();
  expect(box!.y + box!.height).toBeLessThanOrEqual((await approve.boundingBox())!.y);
  await approve.click();
  expect(keys).toHaveLength(0);
  await approve.click();
  await expect(page.getByText('이전 · 문장 1')).toBeVisible();
  await expect(page.getByText('현재 · 문장 2')).toBeVisible();
  await expect(context.getByText('한글 대본 2')).toBeVisible();
  await expect(context.getByText('연결된 대화 답변 없음')).toBeVisible();
  await expect(context.getByText(/원문 후보를 조회할 수 없습니다/)).toBeVisible();
  await expect(context.getByText(/가져온 답변|문장별 근거 살펴보기/)).toHaveCount(0);
  await expectNoOverflow(page);
  await approve.click();
  expect(keys).toHaveLength(1);
  await approve.click();
  await expect(page.getByText('파일 준비 중')).toBeVisible();
  await expect(page.getByRole('region', { name: '제작 계획 미리보기' })).toBeVisible();
  const guide = page.getByRole('region', { name: '영상 제작 안내' });
  await expect(guide.getByRole('heading', { name: '영상 제작 준비' })).toBeVisible();
  await expect(guide.getByText('완료', { exact: true })).toHaveCount(2);
  expect(keys).toHaveLength(2);
});

for (const width of [360, 1280]) {
  test(`같은 버전의 주장 연결이 바뀌면 새 해시로 다시 확인받는다 (${width}px)`, async ({ page }) => {
    await page.setViewportSize({ width, height: 740 });
    const contentId = randomUUID();
    const channelId = randomUUID();
    const revisionId = randomUUID();
    const createdAt = '2026-10-01T00:00:00Z';
    let hash = '1'.repeat(64);
    let approved = false;
    // 승인 직전의 조회까지는 옛 해시라서 서버가 거절하는 경우
    let changeAfterRead = false;
    const sent: { hash: string; key: string }[] = [];
    await page.route('**/api/v1/**', async route => {
      const request = route.request();
      const path = new URL(request.url()).pathname.slice('/api/v1'.length);
      if (path === '/auth/session') return route.fulfill({ json: {
        user: { userId: randomUUID(), loginId: 'approval-links', admin: true }, csrfToken: 'b'.repeat(64),
        expiresAt: '2099-01-01T00:00:00Z', mfa: { enrolled: false, pending: false, verifiedAt: null },
      } });
      if (path === '/channels') return route.fulfill({ json: { items: [{ channelId, slug: 'history' }], nextCursor: null } });
      if (path === `/contents/${contentId}`) return route.fulfill({ json: {
        contentId, channelId, topic: { topicId: randomUUID(), title: '주장 연결' }, createdAt, updatedAt: createdAt,
        currentRevision: { revisionId, revisionNo: 1, contentHash: '3'.repeat(64) },
        version: approved ? 2 : 1, state: approved ? 'ASSETS_PENDING' : 'AWAITING_SCRIPT_REVIEW',
      } });
      if (path.endsWith('/events')) return route.fulfill({ contentType: 'text/event-stream', body: 'retry: 10000\n\n' });
      if (path === `/contents/${contentId}/revisions/1`) {
        const scriptSubjectHash = hash;
        if (changeAfterRead) hash = '4'.repeat(64);
        return route.fulfill({ json: {
          contentId, revisionId, revisionNo: 1, title: '한글 대본', createdAt, sceneCount: 1,
          contentHash: '3'.repeat(64), scriptSubjectHash, source: null,
          scenes: [{ sceneId: randomUUID(), seq: 1, narration: '문장', caption: '자막', durationMs: 3500, imagePrompt: null, videoPrompt: null }],
        } });
      }
      if (path === `/revisions/${revisionId}/script-approvals`) {
        if (request.method() === 'GET') return route.fulfill({ json: { items: [], effectiveApprovalId: null, reapproval: null } });
        const { subjectHash, productionSettingsVersion } = request.postDataJSON();
        // 이 시험의 제작 설정은 404 다. 모르는 버전을 지어내지 않는다
        expect(productionSettingsVersion).toBeUndefined();
        sent.push({ hash: subjectHash, key: request.headers()['idempotency-key'] });
        if (subjectHash !== hash) {
          return route.fulfill({ status: 409, json: { code: 'APPROVAL_STALE', message: '대상 변경', details: [], traceId: 'test' } });
        }
        approved = true;
        return route.fulfill({ status: 201, json: {} });
      }
      return route.fulfill({ status: 404, json: { code: 'NOT_FOUND', message: '없음', details: [], traceId: 'test' } });
    });

    await page.goto(`/contents/view?id=${contentId}`);
    const approve = page.getByRole('button', { name: '대본과 장면 승인', exact: true });
    const confirmation = page.getByRole('group', { name: '대본과 장면 승인 확인' });
    const changed = page.getByText(/검수할 대상이 바뀌었습니다/);
    await approve.click();
    hash = '2'.repeat(64);
    await approve.click();
    await expect(page.getByText(/바뀌어 실행하지 않았습니다/)).toBeVisible();
    await expect(changed).toBeVisible();
    await expect(confirmation).toHaveCount(0);
    expect(sent).toHaveLength(0);
    await expectNoOverflow(page);

    await approve.click();
    changeAfterRead = true;
    await approve.click();
    await expect(page.getByText('4'.repeat(64))).toBeVisible();
    await expect(confirmation).toHaveCount(0);
    expect(sent.map(item => item.hash)).toEqual(['2'.repeat(64)]);
    await approve.click();
    await approve.click();
    await expect(page.getByText('파일 준비 중')).toBeVisible();
    expect(sent.map(item => item.hash)).toEqual(['2'.repeat(64), '4'.repeat(64)]);
    expect(sent[1].key).not.toBe(sent[0].key);
    await expectNoOverflow(page);
  });
}
