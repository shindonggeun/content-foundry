import { randomUUID } from 'node:crypto';
import { expect, test } from '@playwright/test';
import { expectNoOverflow } from './support';

for (const width of [360, 1280]) {
  test(`대본을 승인한 뒤 두 제작안의 사용량과 거절 사유를 보고 만료되면 다시 확인한다 (${width}px)`, async ({ page }) => {
    await page.setViewportSize({ width, height: 740 });
    // 만료 시각까지 기다리지 않고 화면의 시계를 옮긴다
    await page.clock.install();
    const [contentId, channelId, revisionId] = [randomUUID(), randomUUID(), randomUUID()];
    const createdAt = '2026-10-01T00:00:00Z';
    const csrfToken = 'b'.repeat(64);
    const hash = '1'.repeat(64);
    let version = 1;
    let stale = false;
    let state = 'ASSETS_PENDING';
    const sent: { key: string; match: string }[] = [];
    await page.route('**/api/v1/**', async route => {
      const request = route.request();
      const path = new URL(request.url()).pathname.slice('/api/v1'.length);
      if (path === '/auth/session') return route.fulfill({ json: {
        user: { userId: randomUUID(), loginId: 'plan-tester', admin: true }, csrfToken,
        expiresAt: '2099-01-01T00:00:00Z', mfa: { enrolled: false, pending: false, verifiedAt: null },
      } });
      if (path === '/channels') return route.fulfill({ json: { items: [{ channelId, slug: 'history' }], nextCursor: null } });
      if (path === `/channels/${channelId}/production-settings`) return route.fulfill({ json: {
        channelId, usingDefaults: false, settings: { productionModePriority: ['AI_VIDEO_INCLUDED', 'IMAGE_CENTRIC'] },
      } });
      if (path === `/contents/${contentId}`) return route.fulfill({ json: {
        contentId, channelId, topic: { topicId: randomUUID(), title: '한글의 역사' }, createdAt, updatedAt: createdAt,
        currentRevision: { revisionId, revisionNo: 1, contentHash: '3'.repeat(64) },
        version, state: version === 1 ? 'AWAITING_SCRIPT_REVIEW' : state,
      } });
      if (path.endsWith('/events')) return route.fulfill({ contentType: 'text/event-stream', body: 'retry: 10000\n\n' });
      if (path === `/contents/${contentId}/revisions/1`) return route.fulfill({ json: {
        contentId, revisionId, revisionNo: 1, title: '한글 대본', createdAt, sceneCount: 1,
        contentHash: '3'.repeat(64), scriptSubjectHash: hash, source: null,
        scenes: [{ sceneId: randomUUID(), seq: 1, narration: '문장', caption: '자막', durationMs: 5000, imagePrompt: null, videoPrompt: 'pan' }],
      } });
      if (path === `/revisions/${revisionId}/script-approvals`) {
        if (request.method() === 'GET') return route.fulfill({ json: { items: [], effectiveApprovalId: null, reapproval: null } });
        version = 2;
        return route.fulfill({ status: 201, json: {} });
      }
      if (path === `/revisions/${revisionId}/generation-plans`) {
        const headers = request.headers();
        expect(request.method()).toBe('POST');
        expect(request.postData()).toBeNull();
        expect(headers['x-csrf-token']).toBe(csrfToken);
        sent.push({ key: headers['idempotency-key'], match: headers['if-match'] });
        if (stale) {
          stale = false;
          version += 1;
          return route.fulfill({ status: 409, json: { code: 'VERSION_CONFLICT', message: '콘텐츠 버전이 바뀌었습니다', details: [], traceId: 'test' } });
        }
        const now = await page.evaluate(() => Date.now());
        // 첫 결과는 영상 한도를 모르고, 관리자가 입력한 뒤의 결과는 둘 다 맞는다
        const known = sent.length > 1;
        const plan = { imageCount: 8, speechCharacters: 300, planHash: 'a'.repeat(64), expiresAt: new Date(now + 3_600_000).toISOString() };
        return route.fulfill({ json: {
          revisionId, contentVersion: version, scriptApprovalId: randomUUID(),
          selectedMode: known ? 'AI_VIDEO_INCLUDED' : 'IMAGE_CENTRIC',
          plans: [
            { ...plan, mode: 'AI_VIDEO_INCLUDED', videoSeconds: 15, imageCount: 5, videoCreditsUsd: '1.05', imageCreditsUsd: '0.265', refusal: null,
              ...(!known && { refusal: 'OBSERVATION_MISSING', planHash: null, expiresAt: null }) },
            { ...plan, mode: 'IMAGE_CENTRIC', videoSeconds: 0, videoCreditsUsd: '0', imageCreditsUsd: '0.424', refusal: null },
          ],
        } });
      }
      return route.fulfill({ status: 404, json: { code: 'RESOURCE_NOT_FOUND', message: '없음', details: [], traceId: 'test' } });
    });

    await page.goto(`/contents/view?id=${contentId}`);
    const plan = page.getByRole('region', { name: '제작 계획 미리보기' });
    const approve = page.getByRole('button', { name: '대본과 장면 승인', exact: true });
    await approve.click();
    await expect(plan).toHaveCount(0);
    await approve.click();
    await expect(plan.getByText(/제작 승인이나 한도 예약이 아니며, 제작을 시작하지 않습니다/)).toBeVisible();
    expect(sent).toHaveLength(0);

    await plan.getByRole('button', { name: '예상 사용량 확인' }).click();
    const [video, image] = [plan.getByRole('listitem').nth(0), plan.getByRole('listitem').nth(1)];
    await expect(plan.getByRole('status')).toHaveText('한도에 맞는 안 중 대본을 승인할 때의 우선순위가 가장 높은 안: 이미지 중심');
    await expect(video.getByRole('heading')).toHaveText('AI 영상 포함');
    await expect(video.getByText('한도를 모름')).toBeVisible();
    await expect(video.getByText(/남은 양을 보고 ‘한도’ 화면에 입력하세요/)).toBeVisible();
    await expect(image.getByText('확인한 때 한도에 맞음')).toBeVisible();
    await expect(image.getByText('쓰지 않음(0)')).toBeVisible();
    await expect(plan.getByRole('link', { name: '한도 화면 열기' })).toHaveAttribute('href', '/quotas');
    await expectNoOverflow(page);

    await page.clock.fastForward(3_601_000);
    await expect(image.getByText('만료됨, 다시 확인')).toBeVisible();
    await expect(plan.getByRole('status')).toHaveText('한도에 맞던 결과가 만료됐습니다. 다시 확인하세요.');
    await expect(plan.getByText('확인한 때 한도에 맞음')).toHaveCount(0);
    await expectNoOverflow(page);

    const again = plan.getByRole('button', { name: '다시 확인' });
    await again.click();
    await expect(plan.getByText('확인한 때 한도에 맞음')).toHaveCount(2);
    await expect(plan.getByRole('status')).toHaveText('한도에 맞는 안 중 대본을 승인할 때의 우선순위가 가장 높은 안: AI 영상 포함');
    await expect(again).toBeFocused();

    stale = true;
    await again.click();
    await expect(plan.getByRole('alert')).toContainText('VERSION_CONFLICT');
    await expect(page.getByText(/진행 버전 3/)).toBeVisible();
    await expect(plan.getByText('확인한 때 한도에 맞음')).toHaveCount(0);
    await expectNoOverflow(page);
    await plan.getByRole('button', { name: '예상 사용량 확인' }).click();
    await expect(plan.getByText('확인한 때 한도에 맞음')).toHaveCount(2);
    await expect(plan.getByRole('alert')).toHaveCount(0);
    // 버튼과 구역이 사라져도 이유가 남고 초점이 그리로 간다
    stale = true;
    state = 'RENDER_READY';
    await again.click();
    await expect(page.getByText('렌더 준비됨')).toBeVisible();
    await expect(plan.getByRole('button')).toHaveCount(0);
    await expect(plan.getByRole('alert')).toContainText('VERSION_CONFLICT');
    await expect(plan).toBeFocused();
    await expectNoOverflow(page);
    expect(sent.map(({ match }) => match)).toEqual(['"2"', '"2"', '"2"', '"3"', '"3"']);
    expect(new Set(sent.map(({ key }) => key)).size).toBe(5);
  });
}
