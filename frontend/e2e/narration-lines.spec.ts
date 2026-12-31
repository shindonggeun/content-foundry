import { expect, test, type Page } from '@playwright/test';
import { expectNoOverflow } from './support';

const channelId = '3f0c2a10-1111-4222-8333-444455556666';
const contentId = '5b0c2a10-1111-4222-8333-444455556666';
const revisionId = '8c7b6a59-4444-4555-8666-ddddeeeeffff';
const assetId = '7d3c1a52-9b1e-4c6a-8f10-2b3c4d5e6f70';
const sceneIds = ['1a0c2a10-1111-4222-8333-444455556666', '2a0c2a10-1111-4222-8333-444455556666'];
const at = '2026-10-01T03:04:05Z';
const long = '띄어쓰기없는긴문구'.repeat(20);

type Plan = Record<string, unknown>;
const lines = (spoken: string) => [
  { lineNo: 1, sceneId: sceneIds[0], displayText: '1443년', narrationText: '1443년', spokenText: spoken, audio: null },
  { lineNo: 2, sceneId: sceneIds[0], displayText: long, narrationText: long, spokenText: long, audio: { assetId, durationMs: 4200 } },
  { lineNo: 3, sceneId: sceneIds[1], displayText: '첫 줄\n둘째 줄', narrationText: '이어 읽는 문장', spokenText: '이어 읽는 문장', audio: null },
];

/** 줄 계획은 시험이 바꿔 가며 정한다. */
async function fakeApi(page: Page) {
  const server = {
    reads: 0,
    plan: {
      revisionId, approved: false, voiceSource: 'APP_SPEECH', voiceId: 'fake-ko', dictionaryVersion: 0, trackId: null,
      problems: [], lines: lines('천사백사십삼 년'),
    } as Plan,
  };
  await page.context().route('**/api/v1/**', async (route) => {
    const path = new URL(route.request().url()).pathname.slice('/api/v1'.length);
    const send = (json: unknown, status = 200) => route.fulfill({ status, json });
    if (path === '/auth/session') return send({
      user: { userId: 'operator', loginId: 'operator', admin: false }, csrfToken: 'b'.repeat(64),
      expiresAt: new Date(Date.now() + 3600000).toISOString(), mfa: { enrolled: false, pending: false, verifiedAt: null },
    });
    if (path === '/channels') return send({
      items: [{ channelId, slug: 'history', name: '역사 채널', locale: 'ko-KR', zoneId: 'Asia/Seoul', createdAt: at }], nextCursor: null,
    });
    if (path === `/contents/${contentId}`) return send({
      contentId, channelId, topic: { topicId: revisionId, title: '한글의 역사' }, createdAt: at, updatedAt: at,
      currentRevision: { revisionId, revisionNo: 1, contentHash: '3'.repeat(64) }, version: 1, state: 'SCRIPT_READY',
    });
    if (path.endsWith('/events')) return route.fulfill({ contentType: 'text/event-stream', body: 'retry: 10000\n\n' });
    if (path === `/contents/${contentId}/revisions/1`) return send({
      contentId, revisionId, revisionNo: 1, title: '한글 대본', createdAt: at, sceneCount: 2,
      contentHash: '3'.repeat(64), scriptSubjectHash: '1'.repeat(64), source: null,
      scenes: sceneIds.map((sceneId, index) => (
        { sceneId, seq: index + 1, narration: '문장', caption: '자막', durationMs: 3500, imagePrompt: null, videoPrompt: null })),
    });
    if (path === `/revisions/${revisionId}/narration-plan`) {
      server.reads++;
      return send(server.plan);
    }
    return send({ code: 'RESOURCE_NOT_FOUND', message: '처리할 수 없습니다', traceId: 'test', details: [] }, 404);
  });
  return server;
}

for (const width of [360, 1280]) {
  test(`줄마다 읽는 문구를 열어 보고, 사전을 고치고 돌아오면 새로 읽는다 (${width}px)`, async ({ page }) => {
    await page.setViewportSize({ width, height: 740 });
    const server = await fakeApi(page);
    await page.goto(`/contents/view?id=${contentId}`);
    const toggle = page.getByRole('button', { name: '앱 음성으로 읽을 문구' });
    await expect(toggle).toHaveAttribute('aria-expanded', 'false');
    expect(server.reads).toBe(0);
    await toggle.focus();
    await page.keyboard.press('Enter');
    const region = page.getByRole('region', { name: '앱 음성으로 읽을 문구' });
    await expect(region).toContainText('지금 제작 설정의 음성: 앱이 만드는 음성 · 음색 fake-ko');
    const first = region.getByRole('list', { name: '장면 1의 줄' }).getByRole('listitem');
    await expect(first).toHaveCount(2);
    await expect(first.first()).toContainText('대본에 적은 문구');
    await expect(first.first()).toContainText('천사백사십삼 년');
    await expect(first.last()).not.toContainText('대본에 적은 문구');
    await expect(first.last()).toContainText('만든 음성 4.2초');
    await expect(first.last().getByRole('link', { name: /음성 파일 열기/ })).toHaveAttribute('href', `/files/view?id=${assetId}`);
    await expectNoOverflow(page);

    const dictionary = region.getByRole('link', { name: '발음 사전 열기 (새 창)' });
    await expect(dictionary).toHaveAttribute('href', `/channels/pronunciation?id=${channelId}`);
    await expect(dictionary).toHaveAttribute('target', '_blank');
    server.plan = { ...server.plan, dictionaryVersion: 1, lines: lines('일사사삼 년') };
    // 헤드리스 브라우저는 창을 가리지 않아, 돌아온 것을 직접 알린다
    await page.evaluate(() => window.dispatchEvent(new Event('visibilitychange')));
    await expect(first.first()).toContainText('일사사삼 년');

    server.plan = {
      ...server.plan, lines: [],
      problems: [{ sceneSeq: 2, lineNo: 1, reason: `자막을 쓸 수 없습니다 ${long}` }, { sceneSeq: null, lineNo: null, reason: '대본 전체는 200줄까지입니다' }],
    };
    await region.getByRole('button', { name: '문구 다시 읽기' }).click();
    await expect(region.getByRole('heading', { name: '앱 음성으로 만들 수 없는 이유' })).toBeVisible();
    await expect(region.getByRole('listitem').first()).toContainText('장면 2 · 1번째 줄: 자막을 쓸 수 없습니다');
    await expectNoOverflow(page);

    server.plan = { ...server.plan, voiceSource: 'SCENE_VIDEO' };
    await region.getByRole('button', { name: '문구 다시 읽기' }).click();
    await expect(region).toContainText('이 대본에는 해당하지 않습니다');
    await expect(region.getByRole('listitem')).toHaveCount(0);
  });
}
