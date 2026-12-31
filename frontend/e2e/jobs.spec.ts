import { createServer } from 'node:http';
import { randomUUID } from 'node:crypto';
import { expect, test, type Page } from '@playwright/test';
import type { Job } from '@/api/jobs';
import { createChannel, expectNoOverflow, fakeClock, newSlug, openLoggedIn } from './support';

const channelId = randomUUID();
const jobId = randomUUID();
const contentId = randomUUID();
const createdAt = new Date().toISOString();
const csrfToken = 'b'.repeat(64);
const session = {
  user: { userId: randomUUID(), loginId: 'tester', admin: false },
  mfa: { enrolled: false, pending: false }, csrfToken, expiresAt: new Date(Date.now() + 3600000).toISOString(),
};

test('로컬 API에 새 채널의 발굴을 접수하고 취소한 뒤 목록에서 확인한다', async ({ page }) => {
  const slug = newSlug();
  await openLoggedIn(page);
  const channelName = await createChannel(page, slug);
  await page.goto('/jobs');
  await page.getByRole('link', { name: channelName, exact: true }).click();
  await confirm(page, '소재 발굴 시작');
  await confirm(page, '작업 취소');
  await expect(page.getByText('취소됨', { exact: true })).toBeVisible();
  await page.getByRole('link', { name: '이 채널의 작업' }).click();
  await expect(page.getByRole('link', { name: '소재 발굴 · 취소됨' })).toBeVisible();
  await expectNoOverflow(page);
});

async function fakeSession(page: Page) {
  await page.route('**/api/v1/auth/session', (route) => route.fulfill({ json: session }));
  await page.route('**/api/v1/channels', (route) =>
    route.fulfill({ json: { items: [{ channelId, slug: 'history' }], nextCursor: null } }));
}

async function confirm(page: Page, name: string) {
  const button = page.getByRole('button', { name, exact: true });
  await button.click();
  await expectNoOverflow(page);
  await button.click();
}

const allowed = { allowed: true, reasonCode: null };
const blocked = (reasonCode: NonNullable<Job['actions']['retry']['reasonCode']>) => ({ allowed: false, reasonCode });
const wrongState = blocked('JOB_STATE_CONFLICT');
const reconcile = blocked('NEEDS_RECONCILIATION');
const retryOnly: Job['actions'] = { retry: allowed, cancel: wrongState };
const cancelOnly: Job['actions'] = { retry: wrongState, cancel: allowed };

const conflict = (code: string) => ({ status: 409, json: { code, message: '상태 변경', details: [], traceId: 'test' } });

for (const width of [360, 1280]) {
  test.describe(`${width}px`, () => {
    test.beforeEach(({ page }) => fakeSession(page));
    test.use({ viewport: { width, height: 800 } });

    for (const scenario of [
      { status: 'FAILED', label: '재시도', initial: retryOnly,
        changed: { retry: blocked('TARGET_ARCHIVED'), cancel: wrongState }, reason: '채널 또는 콘텐츠가 보관되었습니다.' },
      { status: 'RUNNING', label: '취소', initial: cancelOnly,
        changed: { retry: blocked('CHANNEL_ACCESS_DENIED'), cancel: blocked('CHANNEL_ACCESS_DENIED') },
        reason: '작업을 제어할 권한이 없습니다.' },
    ]) {
      test(`같은 ${scenario.status} 상태에서 서버가 ${scenario.label}를 차단하면 확인을 닫고 요청을 보내지 않는다`, async ({ page }) => {
        const job = {
          channelId, jobId, type: 'DISCOVERY_RUN', subjectType: 'CHANNEL', contentId: null, revisionId: null,
          status: scenario.status, dispatchGeneration: 1, createdAt, updatedAt: createdAt,
          lastErrorCode: null, nextRunAt: null, attempts: [], actions: scenario.initial,
        };
        const writes: string[] = [];
        await page.route('**/api/v1/jobs/**', route => {
          const request = route.request();
          if (request.method() === 'GET') return route.fulfill({ json: job });
          writes.push(request.url());
          return route.fulfill(conflict('JOB_STATE_CONFLICT'));
        });
        await page.route(`**/channels/${channelId}/jobs`, route => route.fulfill({ json: { items: [job], nextCursor: null } }));
        const forward = await fakeClock(page);
        await page.goto(`/channels/jobs?id=${channelId}`);
        await expect(page.getByText(scenario.label + ' 가능', { exact: true })).toBeVisible();
        await page.getByRole('link', { name: /소재 발굴 ·/ }).click();
        const button = page.getByRole('button', { name: '작업 ' + scenario.label, exact: true });
        await button.click();
        await expect(page.getByRole('group', { name: '작업 ' + scenario.label + ' 확인' })).toBeVisible();
        // 폰에서는 정기 조회, 데스크톱에서는 확인 직전 조회로 차단 판정을 받는다.
        job.actions = scenario.changed;
        if (width === 1280) {
          await button.click();
          await expect(page.getByText(/요청을 보내지 않았습니다/)).toBeVisible();
        } else await forward(3000);
        const message = scenario.label + ' 불가 · ' + scenario.reason;
        await expect(page.getByText(message)).toBeVisible();
        await expect(page.getByRole('button', { name: /^작업 (취소|재시도)$/ })).toHaveCount(0);
        await page.keyboard.press('Enter');
        await expectNoOverflow(page);
        await page.getByRole('link', { name: '이 채널의 작업' }).click();
        await expect(page.getByText(message)).toBeVisible();
        await expectNoOverflow(page);
        expect(writes).toEqual([]);
      });
    }

    test('확인 직전 실행 명령이 바뀌면 보내지 않고 권한 오류 뒤 조회가 회복되면 다시 연다', async ({ page }) => {
      const job = {
        channelId, jobId, type: 'DISCOVERY_RUN', status: 'FAILED', dispatchGeneration: 1, createdAt, updatedAt: createdAt,
        contentId: null, attempts: [], actions: retryOnly,
      };
      let writes = 0;
      let unavailable = false;
      await page.route('**/api/v1/jobs/**', route => {
        if (route.request().method() === 'GET') {
          if (!unavailable) return route.fulfill({ json: job });
          return route.fulfill({ status: 503, json: { code: 'INTERNAL_ERROR', message: '조회 중단', details: [], traceId: 'test' } });
        }
        writes++;
        unavailable = true;
        return route.fulfill({ status: 403, json: { code: 'CHANNEL_ACCESS_DENIED', message: '권한 변경', details: [], traceId: 'test' } });
      });
      const forward = await fakeClock(page);
      await page.goto(`/jobs/view?id=${jobId}`);
      const retry = page.getByRole('button', { name: '작업 재시도', exact: true });
      await retry.click();
      job.dispatchGeneration++;
      await page.getByRole('group', { name: '작업 재시도 확인' }).getByRole('button', { name: '작업 재시도' }).click();
      await expect(page.getByText(/요청을 보내지 않았습니다/)).toBeVisible();
      expect(writes).toBe(0);
      await confirm(page, '작업 재시도');
      await expect(page.getByText('조회 중단')).toBeVisible();
      await expect(retry).toHaveCount(0);
      unavailable = false;
      await forward(3000);
      await expect(retry).toBeVisible();
      expect(writes).toBe(1);
    });

    test('실패한 작업의 외부 결과 대조와 판정 누락 시에는 동작을 열지 않는다', async ({ page }) => {
      const job = {
        channelId, jobId, type: 'DISCOVERY_RUN', status: 'FAILED', dispatchGeneration: 1, createdAt, updatedAt: createdAt,
        contentId: null, attempts: [], actions: { retry: reconcile, cancel: wrongState },
      };
      let missing = false;
      await page.route(`**/api/v1/jobs/${jobId}`, route => route.fulfill({
        json: missing ? { ...job, actions: undefined } : job,
      }));
      await page.goto(`/jobs/view?id=${jobId}`);
      await expect(page.getByText('재시도 불가 · 먼저 외부 요청의 결과를 대조해야 합니다.')).toBeVisible();
      await expect(page.getByText('취소 불가 · 현재 작업 상태에서는 실행할 수 없습니다.')).toBeVisible();
      const controls = page.getByRole('button', { name: /^작업 (취소|재시도)$/ });
      await expect(controls).toHaveCount(0);
      missing = true;
      await page.reload();
      await expect(page.getByText(/실행 가능 여부를 확인할 수 없습니다/)).toHaveCount(2);
      await expect(controls).toHaveCount(0);
      await expectNoOverflow(page);
    });

    test('발굴 접수, 실패, 재시도 후 완료와 취소 경합', async ({ page }) => {
      const job = {
        channelId, jobId, type: 'DISCOVERY_RUN', subjectType: 'CHANNEL', contentId: null, revisionId: null,
        status: 'FAILED', dispatchGeneration: 1, createdAt, updatedAt: createdAt, nextRunAt: null,
        lastErrorCode: 'FEED_TIMEOUT', actions: retryOnly,
        attempts: [{ attemptNo: 1, startedAt: createdAt, endedAt: createdAt, outcome: 'PERMANENT_ERROR', errorCode: 'FEED_TIMEOUT', problems: [] }],
      };
      const keys: string[] = [];
      await page.route(`**/channels/${channelId}/jobs`, (route) => route.fulfill({ json: { items: [], nextCursor: null } }));
      await page.route(`**/jobs/${jobId}`, (route) => route.fulfill({ json: job }));
      for (const path of [`channels/${channelId}/discovery-runs`, `jobs/${jobId}/retry`, `jobs/${jobId}/cancel`]) {
        await page.route(`**/api/v1/${path}`, (route) => {
          const request = route.request();
          expect(request.method()).toBe('POST');
          expect(request.headers()['x-csrf-token']).toBe(csrfToken);
          const key = request.headers()['idempotency-key'];
          expect(key).toBeTruthy();
          keys.push(key);
          if (path.endsWith('/cancel')) {
            job.status = 'NEEDS_RECONCILIATION';
            job.actions = { retry: reconcile, cancel: reconcile };
            return route.fulfill(conflict('JOB_STATE_CONFLICT'));
          }
          if (path.endsWith('/retry')) {
            job.status = 'RUNNING';
            job.actions = cancelOnly;
            job.dispatchGeneration++;
          }
          return route.fulfill({ status: 202, json: { jobId, status: 'READY', statusUrl: `/api/v1/jobs/${jobId}` } });
        });
      }
      const forward = await fakeClock(page);
      await page.goto('/jobs');
      await page.getByRole('link', { name: 'history' }).click();
      await confirm(page, '소재 발굴 시작');
      await expect(page.getByText('1차 · PERMANENT_ERROR')).toBeVisible();
      await confirm(page, '작업 재시도');
      await expect(page.getByText('실행 중', { exact: true })).toBeVisible();
      job.status = 'SUCCEEDED';
      job.actions = { retry: wrongState, cancel: wrongState };
      await forward(3000);
      await expect(page.getByText('완료', { exact: true })).toBeVisible();
      await expectNoOverflow(page);
      job.status = 'RUNNING';
      job.actions = cancelOnly;
      await page.reload();
      await confirm(page, '작업 취소');
      await expect(page.getByText(/요청 당시 실행 중.*현재 결과 대조 필요/)).toBeVisible();
      await expect(page.getByRole('button', { name: '작업 재시도' })).toHaveCount(0);
      expect(keys).toHaveLength(3);
      expect(new Set(keys).size).toBe(3);
    });

    test('SSE 재접속, 오래된 응답 무시, 잠금 복귀와 권한 회수', async ({ page }) => {
      let version = 3;
      let connections = 0;
      let revoked = false;
      const path = `**/api/v1/contents/${contentId}`;
      await page.route(path, (route) => route.fulfill({ json: {
        contentId, channelId, version, topic: { title: '비공개 주제' }, state: 'DRAFT', currentRevision: null, createdAt, updatedAt: createdAt,
      } }));
      // 브라우저가 자동으로 붙인 Last-Event-ID까지 화면 프록시를 지난 뒤 확인한다.
      const ids: (string | string[] | undefined)[] = [];
      const server = createServer((request, response) => {
        if (!request.url?.endsWith('/events')) return response.writeHead(404).end();
        connections++;
        if (revoked) return response.writeHead(404).end();
        ids.push(request.headers['last-event-id']);
        if (connections === 2) version = 7;
        const snapshot = { contentId, version, state: 'DRAFT', revisionNo: null, jobs: { RUNNING: 2 } };
        response.writeHead(200, { 'Content-Type': 'text/event-stream', 'Cache-Control': 'no-cache' });
        response.end(`retry: 400\nid: ${connections === 1 ? 'old' : 'new'}\nevent: snapshot\ndata: ${JSON.stringify(snapshot)}\n\n`);
      });
      await new Promise<void>((resolve) => server.listen(18081, '127.0.0.1', resolve));
      try {
        await page.goto(`http://127.0.0.1:3001/contents/view?id=${contentId}`);
        await expect(page.getByText(/진행 버전 7.*실행 중 2건/)).toBeVisible();
        version = 2;
        await expect.poll(() => connections).toBeGreaterThanOrEqual(4);
        await expect(page.getByText(/진행 버전 7/)).toBeVisible();
        version = 9;
        await page.evaluate(() => document.dispatchEvent(new Event('visibilitychange')));
        await expect(page.getByText(/진행 버전 9/)).toBeVisible();
        revoked = true;
        await expect(page.getByText('콘텐츠를 볼 수 없습니다')).toBeVisible();
        await expect(page.getByText('비공개 주제')).toHaveCount(0);
        const stopped = connections;
        await page.waitForTimeout(900);
        expect(connections).toBe(stopped);
        expect(ids).toContain('old');
      } finally {
        server.closeAllConnections();
        await new Promise((resolve) => server.close(resolve));
      }
    });

    test('충돌 뒤 바뀐 장면을 다시 검수하고 해당 버전만 승인', async ({ page }) => {
      let revisionNo = 1;
      let approved = false;
      const ids = [randomUUID(), randomUUID()];
      const path = `**/api/v1/contents/${contentId}`;
      await page.route(path, (route) => route.fulfill({ json: {
        channelId, contentId, version: approved ? 3 : revisionNo, currentRevision: { revisionNo, revisionId: ids[revisionNo - 1] },
        topic: { title: '주제' }, state: approved ? 'ASSETS_PENDING' : 'AWAITING_SCRIPT_REVIEW', createdAt, updatedAt: createdAt,
      } }));
      await page.route(path + '/events', (route) => route.fulfill({ contentType: 'text/event-stream', body: 'retry: 10000\n\n' }));
      await page.route(path + '/revisions/*', (route) => {
        const no = Number(route.request().url().split('/').pop());
        return route.fulfill({ json: {
          contentId, revisionId: ids[no - 1], revisionNo: no, scriptSubjectHash: String(no).repeat(64),
          title: '대본 제목', sceneCount: 1, createdAt,
          scenes: [{ sceneId: randomUUID(), seq: 1, durationMs: 2000, narration: '문장 ' + no, caption: '', imagePrompt: null, videoPrompt: null }],
        } });
      });
      // 승인 화면이 고정될 음성을 읽는다. 가짜 세션이라 실제 API 로 가면 401 을 받아 로그인 화면으로 바뀐다
      await page.route(`**/api/v1/channels/${channelId}/production-settings`, (route) => route.fulfill({ json: {
        channelId, version: 1, usingDefaults: true, voiceSourceChosen: false, zoneId: 'Asia/Seoul', updatedAt: createdAt,
        settings: { voiceId: null, voiceSource: 'SCENE_VIDEO', productionModePriority: ['IMAGE_CENTRIC'] },
      } }));
      let sends = 0;
      await page.route('**/api/v1/revisions/*/script-approvals', (route) => {
        const request = route.request();
        // 승인한 뒤의 화면은 다시 승인할 것이 있는지 읽는다. 지난 버전의 이력도 서버는 200 으로 답한다
        if (request.method() === 'GET') return route.fulfill({ json: { items: [], effectiveApprovalId: null, reapproval: null } });
        expect(request.url()).toContain(ids[revisionNo - 1]);
        expect(request.headers()['idempotency-key']).toBeTruthy();
        expect(request.postDataJSON()).toEqual({ decision: 'APPROVE', subjectVersion: revisionNo, subjectHash: String(revisionNo).repeat(64), productionSettingsVersion: 1, lastDecisionId: null });
        if (++sends === 1) {
          revisionNo = 2;
          return route.fulfill(conflict(width === 360 ? 'APPROVAL_STALE' : 'VERSION_CONFLICT'));
        }
        approved = true;
        return route.fulfill({ status: 201, json: request.postDataJSON() });
      });
      await page.goto(`/contents/view?id=${contentId}`);
      await confirm(page, '대본과 장면 승인');
      await expect(page.getByText('이전 · 문장 1')).toBeVisible();
      await expect(page.getByText('현재 · 문장 2')).toBeVisible();
      expect(sends).toBe(1);
      await confirm(page, '대본과 장면 승인');
      await expect(page.getByText('파일 준비 중')).toBeVisible();
      expect(sends).toBe(2);
    });
  });
}
