import { randomUUID } from 'node:crypto';
import { readFileSync } from 'node:fs';
import { expect, test, type Page } from '@playwright/test';
import type { ContentState } from '@/api/contents';
import type { Job } from '@/api/jobs';
import type { MadeScene } from '@/jobs/first-review-data';
import { expectNoOverflow, fakeClock, fulfillWav } from './support';

const mp4 = readFileSync(new URL('./portrait.mp4', import.meta.url));
const [contentId, channelId, topicId, userId, revisionId, evidenceId, productionId, clip, first, second] = Array.from({ length: 10 }, () => randomUUID()) as
  [string, string, string, string, string, string, string, string, string, string];
const at = '2026-11-01T00:00:00Z';
const hash = (letter: string) => letter.repeat(64);
const scene = { sceneId: 'scene-1', seq: 1, durationMs: 6000, narration: '내레이션', caption: '자막', imagePrompt: null, videoPrompt: null, claims: [] };
/** 앱이 만들 장면. 영상은 연결하지 않고 프롬프트만 있다. */
const madeScenes = [2, 3].map((seq) => ({ ...scene, sceneId: `scene-${seq}`, seq, imagePrompt: `장면 ${seq}의 궁궐과 학자들`, videoPrompt: `장면 ${seq}에서 카메라가 천천히 다가간다` }));
const [trackId, ...voiceIds] = Array.from({ length: 4 }, () => randomUUID());
const lines = [1, 2, 3].map((n) => ({
  lineNo: n, sceneId: `scene-${n}`, displayText: `자막 줄 ${n}`, narrationText: `자막 줄 ${n}`, spokenText: `자막 줄 ${n}`, audio: { assetId: voiceIds[n - 1], durationMs: 400 } }));
const LABEL = '1차 확인 승인하고 제작 시작';
const allowed = { allowed: true, reasonCode: null };
const wrongState = { allowed: false, reasonCode: 'JOB_STATE_CONFLICT' as const };

const jobOf = (jobId: string, status: Job['status'], values: Partial<Job> = {}): Job => ({
  jobId, channelId, topicId: null, contentId, revisionId, subjectType: 'REVISION', type: 'RENDER_FINAL', status,
  actions: { retry: status === 'FAILED' ? allowed : wrongState, cancel: wrongState }, attempts: [], dispatchGeneration: 1,
  lastErrorCode: null, nextRunAt: null, createdAt: at, updatedAt: at, ...values,
});
const attempt = (attemptNo: number, errorCode: string | null = null) => (
  { attemptNo, startedAt: '2026-11-01T01:00:00Z', endedAt: errorCode && '2026-11-01T01:05:00Z', outcome: errorCode && ('RETRYABLE_ERROR' as const), errorCode });

type Step = MadeScene['steps'][number];
const stepIds = Array.from({ length: 8 }, () => randomUUID());
/** round 는 몇 번째로 넣은 작업인지다. */
const progressOf = (sceneNo: 2 | 3, image: Step['status'], video: Step['status'], { code = null, regenerated = false, round = 0 }: { code?: string | null; regenerated?: boolean; round?: 0 | 1 } = {}): MadeScene => ({
  sceneId: `scene-${sceneNo}`, sceneNo, regenerated, steps: [
    { step: 'IMAGE', jobId: stepIds[sceneNo - 2]!, status: image, lastErrorCode: null },
    { step: 'VIDEO', jobId: stepIds[sceneNo + 2 * round]!, status: video, lastErrorCode: code },
  ],
});

/** made 면 승인한 대본의 장면 2와 3을 앱이 만든다. 앱 음성을 쓸 때만 만들 수 있다. */
async function open(page: Page, made = false) {
  const scenes = made ? [scene, ...madeScenes] : [scene];
  const server = {
    /** 지금 제작의 장면 작업과, 접수하면 기다릴 장면 작업. */
    progress: [] as MadeScene[], next: [] as MadeScene[],
    state: (made ? 'ASSETS_PENDING' : 'AWAITING_SCRIPT_REVIEW') as ContentState, approved: false, jobs: [] as Job[], down: false,
  };
  const reviews: string[] = [];
  const target = (subjectId: string, subjectVersion: number, letter: string, approved = server.approved) => (
    { subjectId, subjectVersion, subjectHash: hash(letter), approvalId: approved ? evidenceId : null });
  const forward = await fakeClock(page);
  /** 5초마다 읽는 조회를 앞당긴다. */
  const tick = () => forward(5000);
  await page.route('**/api/v1/**', (route) => {
    const request = route.request();
    const path = new URL(request.url()).pathname.slice('/api/v1'.length);
    const fail = (status: number, code: string) => route.fulfill({ status, json: { code, message: '처리할 수 없습니다', details: [], traceId: 'test' } });
    if (voiceIds.some((id) => path === `/assets/${id}/content`)) return fulfillWav(route, 0.4);
    if (path.startsWith('/assets/')) return route.fulfill({ contentType: 'video/mp4', body: mp4 });
    if (path === '/auth/session') return route.fulfill({ json: {
      user: { userId, loginId: 'tester', admin: false }, mfa: { enrolled: false, pending: false, verifiedAt: null },
      csrfToken: 'b'.repeat(64), expiresAt: '2099-01-01T00:00:00Z',
    } });
    if (path === '/channels') return route.fulfill({ json: { nextCursor: null, items: [
      { channelId, slug: 'history', name: '역사 채널', language: 'ko', timezone: 'Asia/Seoul', platform: 'YOUTUBE', mode: 'SEMI_AUTO', archivedAt: null, version: 1 }] } });
    if (path === `/channels/${channelId}/jobs`) return route.fulfill({ json: { items: server.jobs, nextCursor: null } });
    const job = server.jobs.find(({ jobId }) => path === `/jobs/${jobId}`);
    if (job) return server.down ? fail(400, 'VALIDATION_FAILED') : route.fulfill({ json: job });
    // 끊긴 것으로 보고 다시 붙는다. 이 시험은 조회로 바뀌는 것을 본다
    if (path === `/contents/${contentId}/events`) return route.fulfill({ contentType: 'text/event-stream', body: 'retry: 60000\n\n' });
    if (path === `/contents/${contentId}`) return route.fulfill({ json: {
      contentId, channelId, state: server.state, version: 3, createdAt: at, updatedAt: at, archivedAt: null,
      topic: { topicId, title: '한글은 누가 만들었나', status: 'TRIAGED' },
      currentRevision: { revisionId, revisionNo: 3, title: '한글을 만든 까닭', authorType: 'HUMAN', scriptSubjectHash: hash('c'), createdAt: at },
    } });
    if (path === `/contents/${contentId}/revisions/3`) return route.fulfill({ json: {
      revisionId, contentId, revisionNo: 3, title: '한글을 만든 까닭', sceneCount: scenes.length, authorType: 'HUMAN', scriptSubjectHash: hash('c'), createdAt: at, scenes } });
    if (path === `/revisions/${revisionId}/narration-plan`) return route.fulfill({ json: {
      revisionId, approved: true, voiceSource: 'APP_SPEECH', voiceId: 'fake-ko', dictionaryVersion: 1, trackId, problems: [], lines } });
    if (path === `/revisions/${revisionId}/script-approvals`) return route.fulfill({ json: { items: [], effectiveApprovalId: evidenceId, reapproval: null } });
    if (path === `/contents/${contentId}/first-review`) {
      reviews.push(path);
      const [last] = server.jobs;
      return route.fulfill({ json: {
        topic: { ...target(topicId, 1, 'a'), title: '한글은 누가 만들었나', brief: null }, evidence: target(topicId, 4, 'b', true), script: target(revisionId, 3, 'c', made || server.approved), production: target(revisionId, 3, 'd'),
        productionSettingsVersion: 7, voiceSource: made ? 'APP_SPEECH' : 'SCENE_VIDEO', captionPresetId: 'caption-bold-01', problems: [], narrationTrackId: made ? trackId : null, lastScriptDecisionId: made ? evidenceId : null, acceptanceEnabled: true,
        currentProduction: last ? { productionId, productionNo: 1, valid: true, finished: server.state === 'REVIEW_REQUIRED', jobId: last.jobId, jobStatus: last.status, scenes: server.progress } : null,
        scenes: scenes.map(({ sceneId, seq }) => (seq === 1 ? { sceneId, sceneNo: seq, assetId: clip, voiceChecked: true, tool: 'MUSE', visibleWatermark: false, willGenerate: false }
          : { sceneId, sceneNo: seq, assetId: null, voiceChecked: false, tool: null, visibleWatermark: null, willGenerate: true })),
      } });
    }
    if (path === `/contents/${contentId}/first-approvals` && request.method() === 'POST') {
      const jobId = server.jobs.length === 0 ? first : second;
      const jobStatus = made ? 'WAITING_DEPENDENCY' : 'READY';
      const ended = server.jobs.map((each) => (made ? { ...each, status: 'CANCELLED' as const } : each));
      Object.assign(server, { approved: true, state: 'RENDER_READY', progress: server.next, jobs: [jobOf(jobId, jobStatus, { createdAt: new Date().toISOString() }), ...ended] });
      return route.fulfill({ status: 202, json: { productionId, productionNo: 1, finished: false, jobId, jobStatus } });
    }
    return fail(404, 'RESOURCE_NOT_FOUND');
  });
  return { server, reviews, tick };
}

const area = (page: Page) => page.locator('#approval');
const state = (page: Page) => page.getByRole('status').filter({ hasText: /^(합성 작업 · |완성본이 있습니다|앞의 제작을)/ });
const approve = async (page: Page) => {
  await area(page).getByRole('button', { name: LABEL }).click();
  await area(page).getByRole('button', { name: LABEL }).click();
};
const fits = async (page: Page) => {
  for (const control of await page.locator('main').locator('button, a, summary').all()) {
    if (await control.isVisible()) expect((await control.boundingBox())!.height, await control.innerText()).toBeGreaterThanOrEqual(44);
  }
  await expectNoOverflow(page);
};
/** 그림은 PROGRESS_SHOTS 를 적었을 때만 남긴다. */
const shoot = async (page: Page, name: string, fullPage = true) => {
  if (process.env.PROGRESS_SHOTS) await page.screenshot({ path: `${process.env.PROGRESS_SHOTS}/${name}-${page.viewportSize()!.width}.png`, fullPage });
};

for (const width of [360, 1280]) {
  test(`접수한 뒤 진행, 멈춘 이유와 할 일, 완성까지 새로 고치지 않고 보인다 (${width}px)`, async ({ page }) => {
    await page.setViewportSize({ width, height: 740 });
    const { server, reviews, tick } = await open(page);
    await page.goto(`/contents/first-review?id=${contentId}`);
    await approve(page);
    await expect(state(page)).toHaveText('합성 작업 · 실행 대기');
    await expect(area(page)).toBeFocused();
    await expect(area(page)).toContainText('합성을 맡은 worker가 아직 이 작업을 받지 않았습니다');
    await fits(page);
    await shoot(page, '1-ready');
    const read = reviews.length;

    Object.assign(server, { state: 'RENDERING', jobs: [jobOf(first, 'RUNNING', { attempts: [attempt(1)], updatedAt: '2026-11-01T01:00:00Z' })] });
    await tick();
    await expect(state(page)).toHaveText('합성 작업 · 실행 중');
    await expect(area(page)).toContainText('1번째 시도');
    await expect(area(page)).toBeFocused();
    await shoot(page, '2-running');

    server.jobs = [jobOf(first, 'RETRY_WAIT', { attempts: [attempt(1, 'RENDER_TIMEOUT')], lastErrorCode: 'RENDER_TIMEOUT', nextRunAt: '2026-11-01T01:06:00Z', updatedAt: '2026-11-01T01:05:00Z' })];
    await tick();
    await expect(state(page)).toHaveText('합성 작업 · 자동 재시도 대기');
    await expect(area(page)).toContainText('자동으로 다시 실행합니다. 지금 할 일은 없습니다');
    await fits(page);
    await shoot(page, '3-retry-wait');

    server.down = true;
    await tick();
    await expect(area(page)).toContainText('작업의 지금 상태를 읽지 못했습니다. 아래는 앞에서 읽은 상태입니다.');
    await shoot(page, '4-unread');
    server.down = false;
    expect(reviews).toHaveLength(read);

    server.jobs = [jobOf(first, 'FAILED', { attempts: [attempt(1, 'RENDER_TIMEOUT')], lastErrorCode: 'RENDER_INPUT_REJECTED', updatedAt: '2026-11-01T01:10:00Z' })];
    await tick();
    await expect(state(page)).toHaveText('합성 작업 · 실패');
    await expect(area(page)).toContainText('그 장면의 영상을 바꾼 뒤 이 화면에서 다시 접수하세요');
    await expect(area(page).getByRole('link', { name: '장면 영상 만들기' })).toHaveAttribute('href', `/scene-videos?id=${contentId}`);
    await expect(area(page)).not.toContainText('바뀐 것');
    expect(reviews).toHaveLength(read + 1);
    await fits(page);
    await shoot(page, '5-failed');

    await approve(page);
    await expect(state(page)).toHaveText('합성 작업 · 실행 대기');
    // 완성본을 적은 뒤 작업을 끝내지 못하면 작업은 실패로 남는다
    Object.assign(server, { state: 'REVIEW_REQUIRED', jobs: [jobOf(second, 'FAILED', { lastErrorCode: 'LEASE_EXPIRED', createdAt: server.jobs[0]!.createdAt }), server.jobs[1]!] });
    await tick();
    await expect(state(page)).toHaveText('완성본이 있습니다');
    await expect(area(page).getByRole('link', { name: '2차 확인 열기' })).toHaveAttribute('href', `/contents/final-review?id=${contentId}`);
    await expect(area(page)).not.toContainText('재시도하세요');
    await expect(area(page).getByRole('button', { name: LABEL })).toHaveCount(0);
    await fits(page);
    await shoot(page, '6-finished');

    // 앞 작업의 화면은 새 작업으로 잇는다
    await page.goto(`/jobs/view?id=${first}`);
    await expect(page.getByText('이 작업은 재시도해도 완성본을 새로 만들지 않고 물러납니다')).toBeVisible();
    await expect(page.getByRole('button', { name: '작업 재시도' })).toBeVisible();
    await fits(page);
    await shoot(page, '7-old-job');
    await page.getByRole('link', { name: '새 합성 작업 보기' }).click();
    await expect(state(page)).toHaveText('완성본이 있습니다');
    await expect(page.getByRole('heading', { name: '완성본 합성' })).toBeVisible();
    await fits(page);
    await shoot(page, '8-new-job');
  });

  test(`앱이 만들 장면을 접수하기 전에 알리고, 장면마다 진행과 실패를 보이며 다시 접수한다 (${width}px)`, async ({ page }) => {
    await page.setViewportSize({ width, height: 740 });
    const { server, reviews, tick } = await open(page, true);
    await page.goto(`/contents/first-review?id=${contentId}`);
    const notice = area(page).getByRole('heading', { name: '접수하면 앱이 장면 2개의 그림과 영상을 만듭니다' });
    await expect(notice).toBeVisible();
    await expect(page.locator('#scene-2')).toContainText('접수하면 앱이 그림을 만들고, 그 그림으로 이 장면의 영상을 만듭니다.');
    await expect(page.getByText('장면 2의 궁궐과 학자들')).toBeVisible();
    await expect(page.getByText('공급사 계정과 한도는 관리자만 볼 수 있습니다.')).toBeVisible();
    await fits(page);
    await shoot(page, '11-made-before');
    // 음성을 모두 듣기 전에는 접수할 수 없다. 붙어 있는 듣기 막대가 만들 장면의 안내를 가리지 않는다
    await expect(area(page).getByRole('button', { name: LABEL })).toHaveCount(0);
    await area(page).getByRole('link', { name: '장면 2', exact: true }).click();
    await expect(page.locator('#scene-2')).toBeInViewport();
    const bar = page.getByRole('group', { name: '앱 음성 듣기' });
    const attach = page.locator('#scene-2').getByRole('link', { name: '영상을 직접 연결하기' });
    await attach.focus();
    expect((await attach.boundingBox())!.y + (await attach.boundingBox())!.height).toBeLessThanOrEqual((await bar.boundingBox())!.y);
    await shoot(page, '11-made-voices', false);
    await bar.getByRole('button', { name: '처음부터 듣기' }).click();
    await expect(bar).toContainText('3줄 가운데 3줄을 들었습니다');
    server.next = [progressOf(2, 'READY', 'WAITING_DEPENDENCY'), progressOf(3, 'READY', 'WAITING_DEPENDENCY')];
    await area(page).getByRole('button', { name: LABEL }).click();
    await expect(area(page)).toContainText('장면 3개 가운데 2개(장면 2, 3)는 앱이 시험용 공급사로 그림과 영상을 만듭니다.');
    await fits(page);
    await shoot(page, '12-made-confirm');
    await area(page).getByRole('button', { name: LABEL }).click();

    const summary = page.getByRole('status').filter({ hasText: '앱이 만드는 장면' });
    const rowOf = (sceneNo: number) => area(page).getByRole('list', { name: '앱이 만드는 장면' }).getByRole('listitem').filter({ hasText: `장면 ${sceneNo}` });
    await expect(state(page)).toHaveText('합성 작업 · 선행 작업 대기');
    await expect(area(page)).toContainText('장면 2, 3의 영상 작업이 끝나면 합성을 시작합니다.');
    await expect(summary).toHaveText('앱이 만드는 장면 2개 가운데 0개의 작업이 끝났습니다.');
    await expect(area(page)).toBeFocused();
    const read = reviews.length;

    server.progress = [progressOf(2, 'SUCCEEDED', 'SUCCEEDED'), progressOf(3, 'SUCCEEDED', 'RETRY_WAIT', { code: 'SCENE_GENERATION_FAILED', regenerated: true })];
    await tick();
    await expect(summary).toHaveText('앱이 만드는 장면 2개 가운데 1개의 작업이 끝났습니다.');
    await expect(rowOf(3)).toContainText('스스로 다시 만드는 한 번을 이미 썼습니다');
    await expect(area(page).getByRole('button', { name: LABEL })).toHaveCount(0);
    expect(reviews).toHaveLength(read + 1);
    await fits(page);
    await shoot(page, '13-made-progress');

    server.progress = [progressOf(2, 'SUCCEEDED', 'SUCCEEDED'), progressOf(3, 'SUCCEEDED', 'FAILED', { code: 'SCENE_GENERATION_FAILED', regenerated: true })];
    await tick();
    await expect(summary).toContainText('장면 3의 작업은 멈췄습니다.');
    await expect(rowOf(3)).toContainText('공급사가 만들기를 실패로 끝냈습니다.');
    await expect(rowOf(3).getByRole('link', { name: '장면 3 영상 · 실패' })).toHaveAttribute('href', `/jobs/view?id=${stepIds[3]}`);
    await expect(area(page)).toContainText('다시 접수하면 결과가 없는 장면만 새로 만들고, 이미 만든 그림과 영상은 다시 만들지 않습니다.');
    await expect(notice).toHaveCount(0);
    await expect(area(page)).not.toContainText('바뀐 것');
    await expect(area(page)).toBeFocused();
    expect(reviews).toHaveLength(read + 3);
    await fits(page);
    await shoot(page, '14-made-failed');

    server.next = [progressOf(2, 'SUCCEEDED', 'SUCCEEDED'), progressOf(3, 'SUCCEEDED', 'NEEDS_RECONCILIATION', { code: 'LEASE_EXPIRED', regenerated: true, round: 1 })];
    await approve(page);
    await expect(rowOf(3)).toContainText('영상 · 결과 대조 필요');
    await expect(rowOf(3)).toContainText('다시 접수해도 이 작업은 풀리지 않습니다.');
    await expect(area(page).getByRole('button', { name: LABEL })).toHaveCount(0);
    await fits(page);
    await shoot(page, '15-made-reconcile');

    Object.assign(server, { state: 'RENDERING', progress: [progressOf(2, 'SUCCEEDED', 'SUCCEEDED'), progressOf(3, 'SUCCEEDED', 'SUCCEEDED', { regenerated: true, round: 1 })],
      jobs: [{ ...server.jobs[0]!, status: 'RUNNING', attempts: [attempt(1)] }, server.jobs[1]!] });
    await tick();
    await expect(state(page)).toHaveText('합성 작업 · 실행 중');
    await expect(summary).toHaveText('앱이 만드는 장면 2개 가운데 2개의 작업이 끝났습니다.');
    await shoot(page, '16-made-rendering');
  });

  test(`콘텐츠 화면의 안내는 진행 자리로 바로 간다 (${width}px)`, async ({ page }) => {
    await page.setViewportSize({ width, height: 740 });
    const { server } = await open(page);
    Object.assign(server, { approved: true, state: 'RENDERING',
      jobs: [jobOf(first, 'FAILED', { attempts: [attempt(1), attempt(2), attempt(3, 'RENDER_STORAGE_UNAVAILABLE')], lastErrorCode: 'RENDER_STORAGE_UNAVAILABLE' })] });
    await page.goto(`/contents/view?id=${contentId}`);
    const guide = page.getByRole('link', { name: '진행 상황 확인' });
    await expect(guide).toBeVisible();
    await shoot(page, '9-guide');
    await guide.click();
    await expect(area(page)).toBeFocused();
    await expect(state(page)).toHaveText('합성 작업 · 실패');
    await expect(state(page)).toBeInViewport();
    await area(page).getByRole('link', { name: '합성 작업 보기' }).click();
    await expect(page.getByText(/파일 저장소를 확인해 달라고 한 뒤 아래에서 재시도하세요/)).toBeVisible();
    await expect(page.getByText('오류 코드 RENDER_STORAGE_UNAVAILABLE')).toBeVisible();
    await expect(page.getByRole('button', { name: '작업 재시도' })).toBeVisible();
    await fits(page);
    await shoot(page, '10-job');
  });
}
