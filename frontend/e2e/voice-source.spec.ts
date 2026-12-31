import { expect, test, type Page } from '@playwright/test';
import { expectNoOverflow } from './support';

const channelId = '3f0c2a10-1111-4222-8333-444455556666';
const contentId = '5b0c2a10-1111-4222-8333-444455556666';
const revisionId = '8c7b6a59-4444-4555-8666-ddddeeeeffff';
const settingsPath = `/channels/settings?id=${channelId}`;
const at = '2026-10-01T03:04:05Z';
const hash = '1'.repeat(64);

/** 설정 저장과 대본 승인의 음성 방식 판정만 서버처럼 한다. */
async function fakeApi(page: Page) {
  let version = 1;
  let chosen: string | null = null;
  let approved = false;
  let values: Record<string, unknown> = {
    voiceId: null, captionPresetId: 'default', targetDurationSeconds: 45, targetSceneCount: 8,
    productionModePriority: ['IMAGE_CENTRIC'], discoveryTime: null, dailyTopicCount: 1, defaultPublishTime: null,
    defaultVideoTool: 'MUSE',
  };
  const saves: Record<string, unknown>[] = [];
  const approvals: { key: string; body: unknown }[] = [];
  const voiceSource = () => chosen ?? (values.voiceId ? 'APP_SPEECH' : 'SCENE_VIDEO');

  // 제작 설정은 새 창으로 열리므로 창마다가 아니라 context 에 건다
  await page.context().route('**/api/v1/**', async (route) => {
    const request = route.request();
    const path = new URL(request.url()).pathname.slice('/api/v1'.length);
    const send = (json: unknown, status = 200) => route.fulfill({ status, json });
    const fail = (status: number, code: string, details: unknown[] = []) =>
      send({ code, message: '처리할 수 없습니다', traceId: 'test', details }, status);
    if (path === '/auth/session') return send({
      user: { userId: 'operator', loginId: 'operator', admin: false }, csrfToken: 'b'.repeat(64),
      expiresAt: new Date(Date.now() + 3600000).toISOString(), mfa: { enrolled: false, pending: false, verifiedAt: null },
    });
    if (path === '/channels') return send({
      items: [{ channelId, slug: 'history', name: '역사 채널', locale: 'ko-KR', zoneId: 'Asia/Seoul', createdAt: at }], nextCursor: null,
    });
    if (path === `/channels/${channelId}/production-settings`) {
      if (request.method() === 'PUT') {
        if (request.headers()['if-match'] !== `"${version}"`) return fail(409, 'VERSION_CONFLICT');
        const { voiceSource: next = chosen, ...rest } = request.postDataJSON();
        saves.push(request.postDataJSON());
        chosen = next;
        values = { ...values, ...rest };
        version++;
      }
      return send({
        channelId, version, usingDefaults: version === 1, voiceSourceChosen: chosen !== null, updatedAt: at,
        zoneId: 'Asia/Seoul', settings: { ...values, voiceSource: voiceSource() },
      });
    }
    if (path === `/contents/${contentId}`) return send({
      contentId, channelId, topic: { topicId: revisionId, title: '한글의 역사' }, createdAt: at, updatedAt: at,
      currentRevision: { revisionId, revisionNo: 1, contentHash: '3'.repeat(64) },
      version: approved ? 2 : 1, state: approved ? 'ASSETS_PENDING' : 'AWAITING_SCRIPT_REVIEW',
    });
    if (path.endsWith('/events')) return route.fulfill({ contentType: 'text/event-stream', body: 'retry: 10000\n\n' });
    if (path === `/contents/${contentId}/revisions/1`) return send({
      contentId, revisionId, revisionNo: 1, title: '한글 대본', createdAt: at, sceneCount: 1,
      contentHash: '3'.repeat(64), scriptSubjectHash: hash, source: null,
      scenes: [{ sceneId: channelId, seq: 1, narration: '문장', caption: '자막', durationMs: 3500, imagePrompt: null, videoPrompt: null }],
    });
    if (path === `/revisions/${revisionId}/script-approvals`) {
      if (request.method() === 'GET') return send({ items: [], effectiveApprovalId: null, reapproval: null });
      if (request.postDataJSON().productionSettingsVersion !== version) return fail(409, 'APPROVAL_STALE');
      approvals.push({ key: request.headers()['idempotency-key'], body: request.postDataJSON() });
      if (voiceSource() === 'APP_SPEECH' && !values.voiceId) {
        return fail(422, 'UNPROCESSABLE_REQUEST', [{ path: 'revisionId', reason: '앱이 음성을 만드는 방식인데 등록된 음색이 없습니다' }]);
      }
      approved = true;
      return send({}, 201);
    }
    return fail(404, 'RESOURCE_NOT_FOUND');
  });
  return { saves, approvals };
}

const save = async (page: Page) => {
  await page.getByRole('button', { name: '저장', exact: true }).click();
  await expect(page.getByText('저장했습니다', { exact: true })).toBeVisible();
};

for (const width of [360, 1280]) {
  test(`음성 방식을 고르고, 음색이 없어 막힌 대본을 제작 설정에서 고친 뒤 승인한다 (${width}px)`, async ({ page }) => {
    await page.setViewportSize({ width, height: 740 });
    const { saves, approvals } = await fakeApi(page);
    await page.goto(settingsPath);
    const voices = page.getByRole('radiogroup', { name: '음성 방식' });
    const app = voices.getByRole('radio', { name: /^앱이 만드는 음성/ });
    await expect(voices.getByRole('status')).toContainText('아직 고르지 않았습니다. 음색이 없어 지금 적용되는 방식은 ‘장면 영상에 든 목소리’입니다');
    await expect(voices.getByRole('radio', { checked: true })).toHaveCount(0);
    await expectNoOverflow(page);

    await page.getByLabel('하루 소재 수').fill('2');
    await save(page);
    expect(saves).toHaveLength(1);
    expect(saves[0]).toMatchObject({ dailyTopicCount: 2 });
    expect(saves[0]).not.toHaveProperty('voiceSource');
    await expect(voices.getByRole('radio', { checked: true })).toHaveCount(0);

    // 앞 저장의 결과가 남아 있으면 이번 저장을 기다린 것이 아니다
    await app.check();
    await expect(page.getByText('저장했습니다', { exact: true })).toHaveCount(0);
    await expect(voices.getByRole('status')).toContainText('음색을 정하거나 방식을 바꿀 때까지 대본을 승인할 수 없습니다');
    await expectNoOverflow(page);
    await save(page);
    expect(saves[1]).toMatchObject({ voiceSource: 'APP_SPEECH', voiceId: null });

    await page.goto(`/contents/view?id=${contentId}`);
    const approve = page.getByRole('button', { name: '대본과 장면 승인', exact: true });
    await approve.click();
    const voice = page.getByRole('group', { name: '대본과 장면 승인 확인' }).getByRole('status');
    await expect(voice).toHaveText('이 승인에 함께 고정될 음성: 앱이 만드는 음성 · 음색 없음');
    await approve.click();
    const notice = page.locator('main [role=alert]');
    await expect(notice).toContainText('등록된 음색이 없어 승인하지 못했습니다');
    await expect(notice).toContainText('OWNER 만');
    await expectNoOverflow(page);

    const opened = page.waitForEvent('popup');
    await notice.getByRole('link', { name: /제작 설정 열기/ }).click();
    const settings = await opened;
    await expect(settings).toHaveURL(new RegExp(`${channelId}$`));
    await expect(settings.getByRole('radio', { name: /^앱이 만드는 음성/ })).toBeChecked();
    await settings.getByLabel('음색 ID').fill('fake-ko');
    await save(settings);
    expect(saves[2]).toMatchObject({ voiceId: 'fake-ko' });
    expect(saves[2]).not.toHaveProperty('voiceSource');
    await settings.close();
    // 헤드리스 브라우저는 창을 가리지 않아, 돌아온 것을 직접 알린다
    await page.evaluate(() => window.dispatchEvent(new Event('visibilitychange')));
    // 설정이 바뀌었으니 앞의 확인을 닫고, 바뀐 음성을 보인 뒤 새 키로 승인한다
    await expect(page.getByText(/승인할 대상이 바뀌었습니다/)).toBeVisible();
    await expect(voice).toHaveCount(0);
    await approve.click();
    await expect(voice).toHaveText('이 승인에 함께 고정될 음성: 앱이 만드는 음성 · 음색 fake-ko');
    await expectNoOverflow(page);

    await approve.click();
    await expect(page.getByText('파일 준비 중')).toBeVisible();
    expect(approvals).toHaveLength(2);
    expect(approvals[0].key).toBeTruthy();
    expect(approvals[1].key).not.toBe(approvals[0].key);
    expect(approvals.map(({ body }) => body)).toEqual([3, 4].map((productionSettingsVersion) => (
      { decision: 'APPROVE', subjectVersion: 1, subjectHash: hash, productionSettingsVersion, lastDecisionId: null })));
  });
}

test('키보드로 음성 방식을 고르고 저장하기 전에 취소한다', async ({ page }) => {
  const { saves } = await fakeApi(page);
  await page.goto(settingsPath);
  const voices = page.getByRole('radiogroup', { name: '음성 방식' });
  const scene = voices.getByRole('radio', { name: /^장면 영상에 든 목소리/ });
  await scene.focus();
  await page.keyboard.press('Space');
  await expect(scene).toBeChecked();
  await page.keyboard.press('Tab');
  await expect(voices.getByRole('button', { name: '음성 방식 선택 취소' })).toBeFocused();
  await page.keyboard.press('Enter');
  await expect(voices.getByRole('radio', { checked: true })).toHaveCount(0);
  await expect(scene).toBeFocused();
  expect(saves).toHaveLength(0);
});
