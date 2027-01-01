import { randomUUID } from 'node:crypto';
import { readFileSync } from 'node:fs';
import { expect, test, type Page } from '@playwright/test';
import { expectNoOverflow } from './support';

const mp4 = readFileSync(new URL('./portrait.mp4', import.meta.url));
const [contentId, channelId, topicId, userId, revisionId, evidenceId, other, ...ids] = Array.from({ length: 20 }, () => randomUUID());
const at = '2026-11-01T00:00:00Z';
const hash = (letter: string) => letter.repeat(64);
const long = 'very-long-word'.repeat(20);
const scenes = [1, 2, 3].map((seq) => ({
  sceneId: `scene-${seq}`, seq, durationMs: 6000, narration: `장면 ${seq}의 내레이션 세종은 1443년에 글자를 만들었습니다`,
  caption: seq === 3 ? long : `자막 ${seq}`, imagePrompt: null, videoPrompt: `영상 설명 ${long}`, claims: [],
}));
const LABEL = '1차 확인 승인하고 제작 시작';
/** 8kHz 모노 16비트 WAV. 브라우저가 실제로 끝까지 재생한다. */
function wav(seconds: number) {
  const size = seconds * 16000;
  const file = Buffer.alloc(44 + size);
  file.write('RIFF', 0);
  file.writeUInt32LE(36 + size, 4);
  file.write('WAVEfmt ', 8);
  [[16, 4], [1, 2], [1, 2], [8000, 4], [16000, 4], [2, 2], [16, 2]].reduce((at, [value, bytes]) => file.writeUIntLE(value!, at, bytes!), 16);
  file.write('data', 36);
  file.writeUInt32LE(size, 40);
  for (let n = 0; n < size / 2; n++) file.writeInt16LE(Math.round(8000 * Math.sin(n / 3)), 44 + n * 2);
  return file;
}
const voiceIds: string[] = Array.from({ length: 5 }, () => randomUUID());
const lineOf = (lineNo: number, seq: number, assetId = voiceIds[lineNo - 1]!) => ({
  lineNo, sceneId: `scene-${seq}`, displayText: `자막 줄 ${lineNo}`, narrationText: `자막 줄 ${lineNo}`, spokenText: lineNo === 2 ? `자막 줄 이 ${long}` : `자막 줄 ${lineNo}`,
  audio: { assetId, durationMs: 400 },
});

/** 접수를 서버처럼 한다. lost 는 저장한 뒤 응답을 잃은 것이고, off 는 접수를 켜지 않은 것, stopped 는 제작을 멈춘 것이다. */
async function open(page: Page) {
  const server = {
    state: 'AWAITING_SCRIPT_REVIEW', clips: ids.slice(0, 3), production: hash('d'), approved: false, jobs: [] as { jobId: string; status: string; [name: string]: unknown }[], off: false, stopped: false, lost: false,
    /** 있으면 앱 음성을 쓰는 제작이다. 대본은 이미 승인했다. */
    lines: null as ReturnType<typeof lineOf>[] | null, track: randomUUID(), seconds: 0.4,
    broken: '', valid: true, problems: [] as { sceneNo: number | null; reason: string }[], rejections: [] as string[],
  };
  const sent: { key: string | undefined; body: Record<string, unknown> }[] = [];
  const target = (subjectId: string, subjectVersion: number, subjectHash: string, approved = server.approved) => (
    { subjectId, subjectVersion, subjectHash, approvalId: approved ? evidenceId : null });

  // 가짜 세션이라 하나라도 실제 API 로 가면 401 을 받아 로그인 화면으로 바뀐다
  await page.route('**/api/v1/**', (route) => {
    const request = route.request();
    const path = new URL(request.url()).pathname.slice('/api/v1'.length);
    const fail = (status: number, code: string) => route.fulfill({ status, json: { code, message: '처리할 수 없습니다', details: [], traceId: 'test' } });
    const asset = /^\/assets\/([^/]+)\/content$/.exec(path)?.[1];
    if (asset === server.broken) return fail(503, 'STORAGE_UNAVAILABLE');
    if (asset && voiceIds.includes(asset)) {
      // 구간으로 답하지 않으면 브라우저가 탐색하지 못한다
      const [file, from] = [wav(server.seconds), Number(/^bytes=(\d+)/.exec(request.headers().range ?? '')?.[1] ?? 0)];
      return route.fulfill({
        status: 206, contentType: 'audio/wav', body: file.subarray(from),
        headers: { 'Accept-Ranges': 'bytes', 'Content-Range': `bytes ${from}-${file.length - 1}/${file.length}` },
      });
    }
    if (asset) return route.fulfill({ contentType: 'video/mp4', body: mp4 });
    if (path === '/auth/session') return route.fulfill({ json: {
      user: { userId, loginId: 'tester', admin: false }, mfa: { enrolled: false, pending: false, verifiedAt: null },
      csrfToken: 'b'.repeat(64), expiresAt: '2099-01-01T00:00:00Z',
    } });
    if (path === '/channels') return route.fulfill({ json: { nextCursor: null, items: [
      { channelId, slug: 'history', name: '역사 채널', language: 'ko', timezone: 'Asia/Seoul', platform: 'YOUTUBE', mode: 'SEMI_AUTO', archivedAt: null, version: 1 }] } });
    if (path === `/channels/${channelId}/jobs`) return route.fulfill({ json: { items: server.jobs, nextCursor: null } });
    if (path.startsWith('/jobs/')) return route.fulfill({ json: server.jobs[0] });
    if (path === `/contents/${contentId}`) return route.fulfill({ headers: { ETag: '"3"' }, json: {
      contentId, channelId, state: server.state, version: 3, createdAt: at, updatedAt: at, archivedAt: null,
      topic: { topicId, title: `한글은 누가 만들었나 ${long}`, status: 'TRIAGED' },
      currentRevision: { revisionId, revisionNo: 3, title: '한글을 만든 까닭', authorType: 'HUMAN', scriptSubjectHash: hash('c'), createdAt: at },
    } });
    if (path === `/contents/${contentId}/revisions/3`) return route.fulfill({ json: {
      revisionId, contentId, revisionNo: 3, title: '한글을 만든 까닭', authorType: 'HUMAN', scriptSubjectHash: hash('c'), createdAt: at, scenes } });
    if (path === `/contents/${contentId}/first-review`) return route.fulfill({ json: {
      topic: { ...target(topicId, 1, hash('a')), title: `한글은 누가 만들었나 ${long}`, brief: `글자를 만든 사람을 다룹니다.\n${long}` }, evidence: target(topicId, 4, hash('b'), true), script: target(revisionId, 3, hash('c'), server.approved || !!server.lines),
      production: target(revisionId, 3, server.production), productionSettingsVersion: 7, voiceSource: server.lines ? 'APP_SPEECH' : 'SCENE_VIDEO', captionPresetId: 'caption-bold-01',
      scenes: scenes.map(({ sceneId, seq }, index) => ({
        sceneId, sceneNo: seq, assetId: server.clips[index], voiceChecked: true, tool: index ? 'MUSE' : 'GOOGLE_FLOW', visibleWatermark: index === 0, willGenerate: false })),
      problems: server.problems, narrationTrackId: server.lines && server.track, lastScriptDecisionId: server.approved || server.lines ? evidenceId : server.rejections[0] ?? null, acceptanceEnabled: !server.off,
      currentProduction: server.jobs[0] ? { productionId: other, productionNo: 1, valid: server.valid, finished: false, jobId: server.jobs[0].jobId, jobStatus: server.jobs[0].status, scenes: [] } : null,
    } });
    if (path === `/revisions/${revisionId}/narration-plan`) return route.fulfill({ json: {
      revisionId, approved: true, voiceSource: 'APP_SPEECH', voiceId: 'fake-ko', dictionaryVersion: 1, trackId: server.track, problems: [], lines: server.lines } });
    if (path === `/revisions/${revisionId}/script-approvals`) return route.fulfill({ json: { effectiveApprovalId: null, reapproval: null, items: server.rejections.map((approvalId, index) => (
      { approvalId, subjectId: revisionId, subjectVersion: 3, subjectHash: hash('c'), decision: 'REJECT', decidedAt: at, notes: `반려 ${server.rejections.length - index}번 ${long}` })) } });
    if (path === `/contents/${contentId}/first-approvals` && request.method() === 'POST') {
      const body = request.postDataJSON();
      sent.push({ key: request.headers()['idempotency-key'], body });
      if (body.productionHash !== server.production || (!server.approved && !server.lines && body.lastScriptDecisionId !== (server.rejections[0] ?? null))) return fail(409, 'APPROVAL_STALE');
      if (server.off || server.stopped) return fail(409, 'JOB_STATE_CONFLICT');
      const jobId = randomUUID();
      server.jobs.unshift({ jobId, channelId, topicId: null, contentId, revisionId, subjectType: 'REVISION', type: 'RENDER_FINAL', status: 'READY',
        actions: { retry: { allowed: false, reasonCode: null }, cancel: { allowed: false, reasonCode: null } }, attempts: [], dispatchGeneration: 1,
        lastErrorCode: null, nextRunAt: null, createdAt: at, updatedAt: at });
      Object.assign(server, { approved: true, state: 'RENDER_READY' });
      return server.lost ? route.abort() : route.fulfill({ status: 202, json: { productionId: other, productionNo: 1, finished: false, jobId, jobStatus: 'READY' } });
    }
    return fail(404, 'RESOURCE_NOT_FOUND');
  });
  return { server, sent };
}

const BODY = { topicHash: hash('a'), researchRevision: 4, evidenceHash: hash('b'), revisionNo: 3, scriptHash: hash('c'), productionHash: hash('d'), productionSettingsVersion: 7, lastScriptDecisionId: null };
const area = (page: Page) => page.locator('#approval');
/** 보낸 결과. 합성 작업의 상태도 status 라 자리로 고른다. */
const result = (page: Page) => page.locator('#approval-result');
const approve = (page: Page) => area(page).getByRole('button', { name: LABEL });
/** 재생 버튼 대신 재생한다. 브라우저의 조작 막대는 접근성 이름으로 누를 수 없다. */
const play = (page: Page, sceneNo: number) => page.getByLabel(`장면 ${sceneNo} 영상`).evaluate((video: HTMLVideoElement) => {
  video.muted = true;
  return video.play();
});
const fits = async (page: Page) => {
  for (const control of await page.locator('main').locator('button, a, summary, label:has(input)').all()) {
    if (await control.isVisible()) expect((await control.boundingBox())!.height, await control.innerText()).toBeGreaterThanOrEqual(44);
  }
  await expectNoOverflow(page);
};

for (const width of [360, 1280]) {
  test(`모든 장면을 재생해 보고 승인하면 접수한 제작을 보인다 (${width}px)`, async ({ page }) => {
    await page.setViewportSize({ width, height: 740 });
    const { server, sent } = await open(page);
    await page.goto(`/contents/first-review?id=${contentId}`);
    await expect(approve(page)).toBeVisible();
    await expect(page.getByRole('region', { name: '주제' })).toContainText('글자를 만든 사람을 다룹니다.');
    for (const sceneNo of [1, 2, 3]) {
      await expect(page.locator(`#scene-${sceneNo}`)).toContainText(`장면 ${sceneNo}의 내레이션`);
      await play(page, sceneNo);
      await expect.poll(() => page.getByLabel(`장면 ${sceneNo} 영상`).evaluate((video: HTMLVideoElement) => video.videoWidth)).toBeGreaterThan(0);
    }
    await page.getByText('승인이 묶이는 해시 4개').click();
    await expect(page.getByText(BODY.productionHash)).toBeVisible();
    await page.locator('#scene-1').getByText('이미지와 영상 프롬프트').click();
    await page.getByRole('link', { name: '승인으로 가기' }).click();
    await expect(approve(page)).toBeInViewport();
    await approve(page).click();
    const confirmation = page.getByRole('group', { name: `${LABEL} 확인` });
    await expect(confirmation).toBeFocused();
    await expect(confirmation).toContainText('대본에 제작 설정 버전 7번');
    await fits(page);
    await approve(page).dblclick();
    await expect(result(page)).toHaveText('제작 1번이 접수돼 있습니다.');
    await expect(area(page)).toBeFocused();
    await expect(area(page).getByRole('link', { name: '합성 작업 보기' })).toBeVisible();
    await expect(approve(page)).toHaveCount(0);
    await fits(page);
    expect(sent).toEqual([{ key: expect.stringMatching(/^[0-9a-f]{32}$/), body: BODY }]);

    await page.reload();
    await expect(area(page)).toContainText('합성 작업 · 실행 대기');
    await expect(approve(page)).toHaveCount(0);

    server.valid = false;
    await page.reload();
    await expect(area(page)).toContainText('접수한 뒤 내용이나 승인이 바뀌어 앞의 제작은 쓸 수 없습니다');
    await approve(page).click();
    await expect(page.getByRole('group', { name: `${LABEL} 확인` })).toContainText('끝나지 않은 앞의 작업이 있으면 취소되고');
    await fits(page);
  });

  test(`확인하는 사이 장면 영상이 바뀌면 보내지 않고 바뀐 영상을 다시 확인받는다 (${width}px)`, async ({ page }) => {
    await page.setViewportSize({ width, height: 740 });
    const { server, sent } = await open(page);
    await page.goto(`/contents/first-review?id=${contentId}`);
    await approve(page).click();
    Object.assign(server, { clips: [ids[0], ids[5], ids[2]], production: hash('e') });
    await approve(page).click();
    await expect(result(page)).toHaveText(
      '확인하는 사이 내용이 바뀌어 승인을 보내지 않았습니다. 앞에서 본 것과 다릅니다. 바뀐 것: 장면 2의 영상. 위의 새 내용을 확인하세요.');
    await expect(area(page)).toBeFocused();
    expect(sent).toHaveLength(0);
    const seen = page.getByRole('checkbox', { name: /^바뀐 내용을 모두 확인했습니다/ });
    await expect(seen).toBeDisabled();
    await fits(page);
    await area(page).getByRole('link', { name: '장면 2' }).click();
    await expect(page.getByLabel('장면 2 영상')).toBeInViewport();
    await expect(page.getByLabel('장면 2 영상')).toHaveAttribute('src', new RegExp(ids[5]!));
    await play(page, 2);
    // 표시하면 사라져 check() 는 쓸 수 없다
    await seen.click();
    await expect(seen).toHaveCount(0);
    await approve(page).click();
    await approve(page).click();
    await expect(result(page)).toHaveText('제작 1번이 접수돼 있습니다.');
    expect(sent.map(({ body }) => body)).toEqual([{ ...BODY, productionHash: hash('e') }]);
  });

  test(`반려됐던 대본은 메모를 보고 접수하고, 확인하는 사이 또 반려됐으면 다시 확인받는다 (${width}px)`, async ({ page }) => {
    await page.setViewportSize({ width, height: 740 });
    const { server, sent } = await open(page);
    const [first, second] = [randomUUID(), randomUUID()];
    server.rejections = [first];
    await page.goto(`/contents/first-review?id=${contentId}`);
    const script = page.getByRole('region', { name: '대본', exact: true });
    await expect(script).toContainText('반려됐습니다. 그 뒤 고치지 않고 다시 검수를 요청했습니다.');
    await expect(script).toContainText('반려 메모: 반려 1번');
    await approve(page).click();
    server.rejections = [second, first];
    await approve(page).click();
    await expect(result(page)).toContainText('바뀐 것: 마지막 대본 결정.');
    await expect(script).toContainText('반려 메모: 반려 2번');
    await expect(approve(page)).toHaveCount(0);
    expect(sent).toHaveLength(0);
    await fits(page);
    await page.getByRole('checkbox', { name: /바뀐 내용을 모두 확인했습니다/ }).click();
    await approve(page).click();
    await approve(page).click();
    await expect(result(page)).toHaveText('제작 1번이 접수돼 있습니다.');
    expect(sent.map(({ body }) => body)).toEqual([{ ...BODY, lastScriptDecisionId: second }]);
  });

  test(`접수가 꺼져 있으면 누르기 전에 알리고, 제작을 멈췄으면 거절된 뒤 같은 요청으로 다시 보낸다 (${width}px)`, async ({ page }) => {
    await page.setViewportSize({ width, height: 740 });
    const { server, sent } = await open(page);
    server.off = true;
    await page.goto(`/contents/first-review?id=${contentId}`);
    await expect(area(page)).toContainText('이 환경은 지금 접수를 받지 않아 승인할 수 없습니다.');
    await expect(approve(page)).toHaveCount(0);
    await fits(page);
    Object.assign(server, { off: false, stopped: true });
    await area(page).getByRole('button', { name: '다시 읽기' }).click();
    await approve(page).click();
    await expect(area(page)).not.toContainText('접수를 받지 않아');
    await approve(page).click();
    await expect(area(page)).toContainText('이번 승인으로 저장된 것은 없습니다.');
    await expect(area(page)).toContainText('관리자가 제작을 멈춰 두어 지금은 접수할 수 없습니다');
    await expect(area(page)).toBeFocused();
    await expect(page.getByRole('group', { name: `${LABEL} 확인` })).toHaveCount(0);
    await fits(page);
    server.stopped = false;
    await approve(page).click();
    await approve(page).click();
    await expect(result(page)).toHaveText('제작 1번이 접수돼 있습니다.');
    await expect(area(page)).not.toContainText('저장된 것은 없습니다');
    expect(new Set(sent.map(({ key }) => key)).size).toBe(1);
    expect(sent).toHaveLength(2);
  });

  test(`응답을 잃으면 다시 보내지 않고 접수된 제작이 있는지 읽어 알린다 (${width}px)`, async ({ page }) => {
    await page.setViewportSize({ width, height: 740 });
    const { server, sent } = await open(page);
    server.lost = true;
    await page.goto(`/contents/first-review?id=${contentId}`);
    await approve(page).click();
    await approve(page).click();
    await expect(result(page)).toContainText('새로 접수된 제작이 있습니다. 보낸 승인으로 접수됐는지, 다른 사람이 접수했는지는 알 수 없습니다.');
    await expect(area(page).getByRole('link', { name: '합성 작업 보기' })).toBeVisible();
    await expect(approve(page)).toHaveCount(0);
    await expect(area(page)).toBeFocused();
    await fits(page);
    expect(sent).toHaveLength(1);
  });

  test(`영상을 열지 못하거나 승인할 수 없는 이유가 있으면 막는다 (${width}px)`, async ({ page }) => {
    await page.setViewportSize({ width, height: 740 });
    const { server } = await open(page);
    server.broken = ids[1]!;
    await page.goto(`/contents/first-review?id=${contentId}`);
    const scene = page.locator('#scene-2');
    await expect(scene).toContainText('장면 2의 영상을 재생하지 못했습니다');
    await expect(area(page)).toContainText('재생하지 못한 영상이 있어 승인할 수 없습니다');
    await expect(approve(page)).toHaveCount(0);
    await fits(page);
    await scene.getByRole('checkbox').check();
    await expect(approve(page)).toBeVisible();
    await scene.getByRole('checkbox').uncheck();
    await expect(approve(page)).toHaveCount(0);
    server.broken = '';
    await scene.getByRole('button', { name: '다시 열기' }).click();
    await expect(approve(page)).toBeVisible();
    await expect(scene).toBeFocused();

    server.problems = [{ sceneNo: 2, reason: '영상이 5000ms로 장면 6000ms보다 짧습니다' }, { sceneNo: null, reason: '보류하거나 반려한 주제입니다' }];
    await page.reload();
    await expect(area(page)).toContainText('지금은 승인할 수 없습니다. 이유 2개');
    await expect(scene.getByRole('link', { name: '장면 영상 만들기에서 고치기' })).toBeVisible();
    await expect(approve(page)).toHaveCount(0);
    await fits(page);
  });

  test(`앱 음성을 모두 끝까지 듣고 승인하고, 그사이 바뀐 줄은 다시 듣는다 (${width}px)`, async ({ page }) => {
    await page.setViewportSize({ width, height: 740 });
    const { server, sent } = await open(page);
    Object.assign(server, { state: 'ASSETS_PENDING', lines: [lineOf(1, 1), lineOf(2, 1), lineOf(3, 3)] });
    await page.goto(`/contents/first-review?id=${contentId}`);
    await expect(area(page)).toContainText('남은 줄이 3개입니다');
    await expect(approve(page)).toHaveCount(0);
    await fits(page);
    await area(page).getByRole('link', { name: '장면 1의 1번째 줄' }).click();
    await expect(page.locator('#line-1')).toBeInViewport();
    await expect(page.locator('#line-1')).toBeFocused();
    const bar = page.getByRole('group', { name: '앱 음성 듣기' });
    const start = bar.getByRole('button');
    await expect(start).toBeInViewport({ ratio: 1 });
    // 붙어 있는 막대가 장면 목록에서 초점을 받은 것을 가리지 않는다
    const list = page.locator('#scene-1, #scene-2, #scene-3').locator('a, button, summary, video, input');
    for (const item of await list.all()) {
      await item.focus();
      const [box, over] = [(await item.boundingBox())!, (await bar.boundingBox())!];
      expect(box.y + box.height).toBeLessThanOrEqual(over.y);
    }
    await page.setViewportSize({ width: 740, height: 360 });
    await expect(bar).toHaveCSS('position', 'static');
    await page.setViewportSize({ width, height: 740 });
    await start.click();
    await expect(bar).toContainText('3줄 가운데 3줄을 들었습니다');
    await expect(page.locator('#line-3')).toHaveAttribute('aria-current', 'true');
    await fits(page);

    await approve(page).click();
    Object.assign(server, { track: randomUUID(), production: hash('e'), lines: [lineOf(1, 1), lineOf(2, 1), lineOf(3, 3, voiceIds[3])] });
    await approve(page).click();
    await expect(result(page)).toContainText('바뀐 것: 앱 음성.');
    const seen = page.getByRole('checkbox', { name: /^바뀐 내용을 모두 확인했습니다/ });
    await expect(seen).toBeDisabled();
    await fits(page);
    await area(page).getByRole('link', { name: '장면 3의 1번째 줄' }).click();
    await page.getByRole('button', { name: '장면 3의 1번째 줄 듣기' }).click();
    await expect(bar).toContainText('3줄 가운데 3줄을 들었습니다');
    await seen.click();
    await approve(page).click();
    await approve(page).click();
    await expect(result(page)).toHaveText('제작 1번이 접수돼 있습니다.');
    expect(sent.map(({ body }) => body)).toEqual([{ ...BODY, productionHash: hash('e'), lastScriptDecisionId: evidenceId }]);
  });

  test(`장면의 영상과 앱 음성은 하나씩만 울리고, 같은 파일의 다음 줄은 처음부터 들려준다 (${width}px)`, async ({ page }) => {
    await page.setViewportSize({ width, height: 740 });
    const { server } = await open(page);
    Object.assign(server, { state: 'ASSETS_PENDING', lines: [lineOf(1, 1), lineOf(2, 1, voiceIds[0])] });
    await page.goto(`/contents/first-review?id=${contentId}`);
    const bar = page.getByRole('group', { name: '앱 음성 듣기' });
    await bar.getByRole('button', { name: '처음부터 듣기' }).click();
    await expect(bar).toContainText('2줄 가운데 2줄을 들었습니다');
    server.seconds = 30;
    await bar.getByRole('button', { name: '처음부터 다시 듣기' }).click();
    const paused = () => page.locator('audio, video').evaluateAll((all) => all.map((media) => (media as HTMLMediaElement).paused));
    await expect.poll(paused).toEqual([true, true, true, false]);
    // 영상의 정보만 다시 읽는 것은 음성을 멈추지 않는다
    const video = page.getByLabel('장면 1 영상');
    await video.evaluate((media: HTMLVideoElement) => new Promise((done) => {
      media.addEventListener('loadedmetadata', done, { once: true });
      media.load();
    }));
    expect(await paused()).toEqual([true, true, true, false]);
    for (const [seq, now] of [[1, [false, true, true, true]], [2, [true, false, true, true]]] as const) {
      await page.getByLabel(`장면 ${seq} 영상`).evaluate((media: HTMLVideoElement) => {
        media.loop = true;
        void media.play();
      });
      await expect.poll(paused).toEqual(now);
    }
    await bar.getByRole('button').click();
    await expect.poll(paused).toEqual([true, true, true, false]);
    const at = () => bar.locator('audio').evaluate((media: HTMLAudioElement) => media.currentTime);
    await bar.locator('audio').evaluate((media: HTMLAudioElement) => void (media.currentTime = 20));
    await page.getByRole('button', { name: '장면 1의 1번째 줄 듣기' }).click();
    expect(await at()).toBeGreaterThanOrEqual(20);
    await page.getByRole('button', { name: '장면 1의 2번째 줄 듣기' }).click();
    expect(await at()).toBeLessThan(5);
  });

  test(`앱 음성을 재생하지 못하거나 건너뛰면 승인을 열지 않는다 (${width}px)`, async ({ page }) => {
    await page.setViewportSize({ width, height: 740 });
    const { server } = await open(page);
    Object.assign(server, { state: 'ASSETS_PENDING', lines: [lineOf(1, 1), lineOf(2, 2)], broken: voiceIds[1] });
    await page.goto(`/contents/first-review?id=${contentId}`);
    const bar = page.getByRole('group', { name: '앱 음성 듣기' });
    await bar.getByRole('button', { name: '처음부터 듣기' }).click();
    await expect(bar).toContainText('이 줄을 재생하지 못했습니다');
    await bar.getByRole('link', { name: '장면 2의 1번째 줄' }).click();
    await expect(page.locator('#line-2')).toContainText('파일 저장소를 쓸 수 없습니다');
    await expect(bar).toContainText('2줄 가운데 1줄을 들었습니다');
    await expect(area(page)).toContainText('재생하지 못한 줄이 1개입니다');
    await expect(approve(page)).toHaveCount(0);
    await fits(page);
    // 끝나기 전에 탐색할 수 있게 길게 만든다
    Object.assign(server, { broken: '', seconds: 30 });
    await page.getByRole('button', { name: '장면 2의 1번째 줄 다시 열기' }).click();
    const audio = page.getByLabel('장면 2의 1번째 줄 음성');
    await expect.poll(() => audio.evaluate((media: HTMLAudioElement) => media.currentTime)).toBeGreaterThan(0);
    await audio.evaluate((media: HTMLAudioElement) => void (media.currentTime = media.duration));
    await expect(bar).toContainText('건너뛴 부분이 있어 들은 것으로 세지 않았습니다');
    await expect(bar).toContainText('2줄 가운데 1줄을 들었습니다');
    await expect(approve(page)).toHaveCount(0);
    // 받다가 끊긴 파일은 끝까지 재생해도 서버가 잰 길이보다 짧다
    server.seconds = 0.2;
    await bar.getByRole('button', { name: '이어서 듣기' }).click();
    await expect(bar).toContainText('이 줄을 재생하지 못했습니다');
    await expect(page.locator('#line-2')).toContainText('받다가 끊겼거나');
    server.seconds = 0.4;
    await bar.getByRole('button', { name: '이어서 듣기' }).click();
    await expect(bar).toContainText('2줄 가운데 2줄을 들었습니다');
    await expect(approve(page)).toBeVisible();
  });
}
