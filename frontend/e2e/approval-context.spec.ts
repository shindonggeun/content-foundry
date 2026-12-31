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
      channelId, usingDefaults: false, settings: { productionModePriority: ['AI_VIDEO_INCLUDED', 'IMAGE_CENTRIC'] },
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
      expect(path).toBe(`/revisions/${current.revisionId}/script-approvals`);
      expect(request.method()).toBe('POST');
      expect(request.headers()['x-csrf-token']).toBe(csrfToken);
      const key = request.headers()['idempotency-key'];
      expect(key).toBeTruthy();
      expect(keys).not.toContain(key);
      keys.push(key);
      expect(request.postDataJSON()).toEqual({
        decision: 'APPROVE', subjectVersion: current.revisionNo, subjectHash: current.scriptSubjectHash,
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
  expect(keys).toHaveLength(2);
});
