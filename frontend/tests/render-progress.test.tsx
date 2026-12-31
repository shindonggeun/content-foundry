import { cleanup, render as draw, screen, waitFor } from '@testing-library/react';
import { afterEach, expect, test, vi } from 'vitest';
import type { ContentState } from '@/api/contents';
import type { FirstReview } from '@/api/first-review';
import type { Job } from '@/api/jobs';
import { JobDetail } from '@/components/job-detail';
import { VideoGuide } from '@/components/video-guide';
import type { Read } from '@/jobs/first-review-data';
import { jobName } from '@/jobs/progress';
import { RENDER_REASONS, RenderProgress } from '@/jobs/render-progress';
import { CONTENT_ID, revision, TOPIC_ID, withScript } from './content-helpers';
import { CHANNEL_ID, failure, renderApp, reply, session, stubApi } from './helpers';

const uuid = (n: number) => `00000000-0000-4000-8000-${String(n).padStart(12, '0')}`;
vi.mock('next/navigation', () => ({ usePathname: () => '/jobs/view', useSearchParams: () => new URLSearchParams({ id: uuid(701) }) }));
afterEach(() => vi.useRealTimers());

const { revisionId } = revision();
const hash = (letter: string) => letter.repeat(64);
const blocked = { allowed: false, reasonCode: 'JOB_STATE_CONFLICT' as const };
const jobOf = (status: Job['status'], lastErrorCode: string | null = null, values: Partial<Job> = {}): Job => ({
  jobId: uuid(701), channelId: CHANNEL_ID, subjectType: 'REVISION', contentId: CONTENT_ID, revisionId, type: 'RENDER_FINAL', status,
  actions: { retry: status === 'FAILED' ? { allowed: true, reasonCode: null } : blocked, cancel: blocked }, attempts: [], dispatchGeneration: 1,
  lastErrorCode, nextRunAt: null, createdAt: '2026-12-01T00:00:00Z', updatedAt: '2026-12-01T00:10:00Z', ...values,
});
const reviewOf = (values: Partial<FirstReview> = {}): FirstReview => {
  const target = (subjectId: string, subjectVersion: number, letter: string, n: number) => ({ subjectId, subjectVersion, subjectHash: hash(letter), approvalId: uuid(n) });
  return {
    topic: target(TOPIC_ID, 1, 'a', 301), evidence: target(TOPIC_ID, 4, 'b', 302), script: target(revisionId, 3, 'c', 303), production: target(revisionId, 3, 'd', 304),
    productionSettingsVersion: 7, voiceSource: 'SCENE_VIDEO', captionPresetId: 'caption-bold-01', problems: [],
    scenes: revision().scenes.map(({ sceneId, seq }) => ({ sceneId, sceneNo: seq, assetId: uuid(seq), voiceChecked: true, tool: null, visibleWatermark: null })), ...values,
  };
};
const readOf = (job: Job, state: ContentState = 'RENDERING', values: Partial<Read> = {}): Read => ({
  content: withScript('주제', { state }), refusal: null, target: { review: reviewOf(), revision: revision() }, render: job,
  decision: { approvalId: uuid(302), researchRevision: 4, decision: 'APPROVE', decidedAt: '2026-11-30T00:00:00Z' }, ...values,
});
function show(job: Job, read: Read | null | undefined = readOf(job), values: Partial<Parameters<typeof RenderProgress>[0]> = {}) {
  cleanup();
  const { container } = draw(<RenderProgress job={job} read={read} stale={false} {...values} />);
  return { text: container.textContent!, spoken: screen.getByRole('status').textContent };
}

test('서버의 합성 작업이 남기는 오류 코드를 모두 안다', () => {
  // FinalRenderHandler, VideoRenders, ProductionStop, JobFailure, JdbcJobStore 가 적는 코드다. 서버에 더하면 여기와 표를 함께 고친다
  expect(Object.keys(RENDER_REASONS).sort()).toEqual([
    'APPROVAL_STALE', 'LEASE_EXPIRED', 'PRODUCTION_SUPERSEDED', 'RENDER_CHECK_FAILED', 'RENDER_DATABASE_UNAVAILABLE', 'RENDER_DISK_FULL',
    'RENDER_FAILED', 'RENDER_INPUT_CORRUPTED', 'RENDER_INPUT_REJECTED', 'RENDER_MEMORY_EXCEEDED', 'RENDER_NOT_SAVED', 'RENDER_PRODUCTION_INVALID',
    'RENDER_STORAGE_UNAVAILABLE', 'RENDER_STORED_BY_ANOTHER_RUN', 'RENDER_TIMEOUT', 'TIMELINE_REJECTED', 'UNCLASSIFIED_ERROR',
  ]);
});

test.each<[string, RegExp, RegExp | null]>([
  ['APPROVAL_STALE', /이 화면에서 지금 내용을 확인하고 다시 접수하세요/, /재시도/],
  ['PRODUCTION_SUPERSEDED', /이 화면에서 지금 내용을 확인하고 다시 접수하세요/, /재시도/],
  ['RENDER_PRODUCTION_INVALID', /관리자에게 작업 ID를 알리고/, /재시도/],
  ['TIMELINE_REJECTED', /승인할 수 없는 이유와 장면을 확인해 고친 뒤/, /재시도/],
  ['RENDER_INPUT_REJECTED', /worker의 로그에만 있습니다.*영상이나 자막을 고친 뒤/, /재시도/],
  ['RENDER_CHECK_FAILED', /worker의 로그에만 있습니다.*영상이나 자막을 고친 뒤/, /재시도/],
  ['RENDER_INPUT_CORRUPTED', /저장소의 파일을 확인.*영상을 다시 올려/, /재시도/],
  ['RENDER_TIMEOUT', /서버의 부하를 확인해 달라고 한 뒤 합성 작업 화면에서 재시도하세요/, null],
  ['RENDER_MEMORY_EXCEEDED', /서버의 메모리를 확인해/, null],
  ['RENDER_DISK_FULL', /서버의 디스크를 확인해/, null],
  ['RENDER_STORAGE_UNAVAILABLE', /파일 저장소를 확인해/, null],
  ['RENDER_DATABASE_UNAVAILABLE', /잠시 뒤 합성 작업 화면에서 재시도하세요/, /관리자/],
  ['RENDER_NOT_SAVED', /잠시 뒤 합성 작업 화면에서 재시도하세요/, /관리자/],
  ['RENDER_STORED_BY_ANOTHER_RUN', /잠시 뒤 합성 작업 화면에서 재시도하세요/, /관리자/],
  ['RENDER_FAILED', /worker의 로그를 확인해/, null],
  ['UNCLASSIFIED_ERROR', /worker의 로그를 확인해/, null],
  ['LEASE_EXPIRED', /worker가 떠 있는지와 로그를 확인해/, null],
  ['BRAND_NEW', /이 화면이 모르는 이유입니다: BRAND_NEW.*무엇을 해야 하는지는 알 수 없습니다/, /재시도/],
  ['constructor', /이 화면이 모르는 이유입니다: constructor/, /재시도/],
])('실패한 이유마다 할 일이 있다: %s', (code, todo, absent) => {
  const { text, spoken } = show(jobOf('FAILED', code));
  expect(spoken).toBe('합성 작업 · 실패');
  expect(text).toContain(`오류 코드 ${code}`);
  expect(text).toMatch(todo);
  if (absent) expect(text).not.toMatch(absent);
  expect(screen.queryByRole('link', { name: '장면 영상 만들기' }) !== null).toBe(['SCENE', 'FILE'].includes(RENDER_REASONS[code]?.todo ?? ''));
});

const attempts: Job['attempts'] = [{ attemptNo: 1, startedAt: '2026-12-01T01:00:00Z', endedAt: '2026-12-01T01:05:00Z', outcome: 'RETRYABLE_ERROR', errorCode: 'RENDER_TIMEOUT' }];
const second = [...attempts, { attemptNo: 2, startedAt: '2026-12-01T02:00:00Z', endedAt: null, outcome: null, errorCode: null }];
test.each<[string, Job, RegExp[], RegExp | null]>([
  ['처음 기다린다', jobOf('READY'), [/^합성 작업 · 실행 대기/, /접수 2026/, /아직 이 작업을 받지 않았습니다/, /worker가 떠 있는지, 제작을 멈춰 두었는지/], /직전 시도|다시 기다리기/],
  ['회수돼 다시 기다린다', jobOf('READY', 'LEASE_EXPIRED', { attempts }), [/다시 기다리기 시작/, /직전 시도가 멈췄습니다. worker가 도중에/], null],
  ['두 번째로 실행한다', jobOf('RUNNING', 'RENDER_TIMEOUT', { attempts: second }), [/2번째 시도/, /시작 2026/, /서버가 알려 주지 않습니다/], /RENDER_TIMEOUT|제한 시간/],
  ['자동 재시도를 기다린다', jobOf('RETRY_WAIT', 'RENDER_TIMEOUT', { attempts, nextRunAt: '2026-12-01T03:00:00Z' }),
    [/오류 코드 RENDER_TIMEOUT/, /직전 시도가 멈췄습니다. 합성이 제한 시간/, /2026.*에 자동으로 다시 실행합니다. 지금 할 일은 없습니다/], /재시도하세요/],
  ['취소됐다', jobOf('CANCELLED', 'RENDER_TIMEOUT', { attempts }), [/취소했거나 다시 접수하면서 취소됐습니다/, /다시 접수하세요/], /RENDER_TIMEOUT/],
  ['차단됐다', jobOf('BLOCKED', 'APPROVAL_STALE'), [/대본 승인이 유효하지 않습니다/, /다시 접수하세요/], /재시도/],
  ['선행 작업을 기다린다', jobOf('WAITING_DEPENDENCY'), [/먼저 끝나야 하는 작업/], null],
  ['쓰지 않는 상태다', jobOf('NEEDS_RECONCILIATION'), [/합성 작업에서는 쓰지 않는 상태입니다/], null],
  ['이유 없이 실패했다', jobOf('FAILED'), [/멈춘 이유가 적혀 있지 않습니다/], /재시도/],
])('상태마다 있는 값만 보인다: %s', (_, job, shown, hidden) => {
  const { text } = show(job);
  shown.forEach((pattern) => expect(text).toMatch(pattern));
  if (hidden) expect(text).not.toMatch(hidden);
});

test('작업이 실패로 남아도 2차 확인을 기다리면 완성본이 있다고 하고 할 일을 재촉하지 않는다', () => {
  for (const status of ['FAILED', 'BLOCKED', 'CANCELLED'] as const) {
    const job = jobOf(status, 'LEASE_EXPIRED');
    const { text, spoken } = show(job, readOf(job, 'REVIEW_REQUIRED'));
    expect(spoken).toBe('완성본이 있습니다');
    expect(text).toMatch(/완성본을 보는 화면은 아직 없습니다.*재시도할 필요가 없습니다/);
    expect(text).not.toMatch(/재시도하세요|접수하세요|LEASE_EXPIRED|관리자/);
  }
  const job = jobOf('FAILED', 'LEASE_EXPIRED');
  expect(show(job, readOf(job, 'REVIEW_REQUIRED', { decision: undefined })).text).toMatch(/지금 내용으로 만든 것인지는 확인하지 못했습니다/);
  const later = { approvalId: uuid(302), researchRevision: 4, decision: 'APPROVE' as const, decidedAt: '2026-12-02T00:00:00Z' };
  expect(show(job, readOf(job, 'REVIEW_REQUIRED', { decision: later })).spoken).toBe('앞의 제작을 쓸 수 없습니다');
});

test.each<[string, (job: Job) => Partial<Read>, ContentState?]>([
  ['영상이 바뀌어 파일 준비로 돌아갔다', () => ({}), 'ASSETS_PENDING'],
  ['승인할 수 없는 이유가 생겼다', () => ({ target: { review: reviewOf({ problems: [{ sceneNo: 1, reason: '짧습니다' }] }), revision: revision() } })],
  ['주제의 승인이 없어졌다', () => ({ target: { review: reviewOf({ topic: { ...reviewOf().topic, approvalId: null } }), revision: revision() } })],
  ['대본이 새 버전이다', () => ({ content: withScript('주제', { state: 'RENDERING', currentRevision: { ...withScript('').currentRevision!, revisionId: uuid(9) } }) })],
])('지금 내용의 작업이 아니면 재시도 대신 다시 접수하게 한다: %s', (_, values, state) => {
  const failed = jobOf('FAILED', 'RENDER_TIMEOUT');
  expect(show(failed, readOf(failed, state, values(failed))).text).toMatch(/재시도하지 말고 이 화면에서 지금 내용을 확인하고 다시 접수하세요/);
  const running = jobOf('RUNNING');
  expect(show(running, readOf(running, state, values(running))).text).toMatch(/완성본을 저장하지 않고 멈출 수 있습니다/);
});

test('합성 작업에만 이름을 주고 다른 종류는 그대로 둔다', () => {
  expect(['RENDER_FINAL', 'DISCOVERY_RUN', 'NARRATION_LINE'].map((type) => jobName(jobOf('READY', null, { type })))).toEqual(['완성본 합성', '소재 발굴', 'NARRATION_LINE']);
});

const JOB = `GET /api/v1/jobs/${uuid(701)}`;
const REVIEW = `GET /api/v1/contents/${CONTENT_ID}/first-review`;
function openJob(job: Job, { state = 'RENDERING' as ContentState, latest = job } = {}) {
  const server = { job, state, latest };
  const api = stubApi({
    'GET /api/v1/auth/session': () => reply(200, session()),
    [JOB]: () => reply(200, server.job),
    [`GET /api/v1/contents/${CONTENT_ID}`]: () => reply(200, withScript('주제', { state: server.state })),
    [REVIEW]: () => reply(200, reviewOf()),
    [`GET /api/v1/contents/${CONTENT_ID}/revisions/3`]: () => reply(200, revision()),
    [`GET /api/v1/channels/${CHANNEL_ID}/jobs?contentId=${CONTENT_ID}`]: () => reply(200, { items: [server.latest], nextCursor: null }),
    [`GET /api/v1/topics/${TOPIC_ID}/research`]: () => reply(200, { topicId: TOPIC_ID, latestRevision: 4, research: null, lastDecision: readOf(job).decision }),
  });
  return { server, api, ...renderApp(<JobDetail />) };
}

test('작업 화면에서도 합성의 이유와 할 일을 보이고 재시도 버튼은 그대로 둔다', async () => {
  const { api } = openJob(jobOf('FAILED', 'RENDER_STORAGE_UNAVAILABLE'));
  await screen.findByRole('heading', { name: '완성본 합성' });
  await screen.findByText(/파일 저장소를 확인해 달라고 한 뒤 아래에서 재시도하세요/);
  screen.getByText('오류 코드 RENDER_STORAGE_UNAVAILABLE');
  screen.getByRole('button', { name: '작업 재시도' });
  expect(screen.getByRole('link', { name: '1차 확인 열기' }).getAttribute('href')).toBe(`/contents/first-review?id=${CONTENT_ID}#approval`);
  expect(api.callsTo(REVIEW)).toHaveLength(1);
});

test('할 일을 알기 전에는 재촉하지 않고, 읽지 못하면 작업에 적힌 이유로 말한다', async () => {
  const { api } = openJob(jobOf('FAILED', 'RENDER_TIMEOUT'));
  let refuse = () => {};
  api.routes[REVIEW] = () => new Promise((done) => (refuse = () => done(failure(400, 'VALIDATION_FAILED'))));
  await screen.findByText('지금 할 일을 확인하고 있습니다.');
  expect(screen.queryByText(/재시도하세요/)).toBeNull();
  refuse();
  await screen.findByText(/아래에서 재시도하세요/);
});

test('작업 화면에서도 실패로 남은 작업의 완성본이 있으면 그렇게 말한다', async () => {
  openJob(jobOf('FAILED', 'LEASE_EXPIRED'), { state: 'REVIEW_REQUIRED' });
  await screen.findByText('완성본이 있습니다');
  screen.getByText(/재시도할 필요가 없습니다/);
  expect(screen.queryByText(/재시도하세요/)).toBeNull();
});

test('다시 접수한 작업이 있으면 앞 작업은 재시도해도 물러난다고 알리고 새 작업으로 잇는다', async () => {
  openJob(jobOf('FAILED', 'RENDER_TIMEOUT'), { latest: jobOf('RUNNING', null, { jobId: uuid(702) }) });
  await screen.findByText(/이 작업은 재시도해도 완성본을 새로 만들지 않고 물러납니다/);
  expect(screen.getByRole('link', { name: '새 합성 작업 보기' }).getAttribute('href')).toBe(`/jobs/view?id=${uuid(702)}`);
  expect(screen.queryByText(/재시도하세요/)).toBeNull();
  screen.getByRole('button', { name: '작업 재시도' });
});

test('작업 화면은 상태가 바뀔 때만 1차 확인을 다시 읽는다', async () => {
  vi.useFakeTimers({ toFake: ['setInterval', 'clearInterval'] });
  const { api, server } = openJob(jobOf('RUNNING'));
  await screen.findByText('합성 작업 · 실행 중');
  await vi.advanceTimersByTimeAsync(9000);
  await waitFor(() => expect(api.callsTo(JOB).length).toBeGreaterThan(2));
  expect(api.callsTo(REVIEW)).toHaveLength(1);
  Object.assign(server, { state: 'REVIEW_REQUIRED', job: jobOf('SUCCEEDED'), latest: jobOf('SUCCEEDED') });
  await vi.advanceTimersByTimeAsync(3000);
  await screen.findByText('완성본이 있습니다');
  expect(api.callsTo(REVIEW)).toHaveLength(2);
});

test('다른 종류의 작업은 앞과 같이 코드와 문구를 보인다', async () => {
  const { api } = openJob(jobOf('BLOCKED', 'APPROVAL_STALE', { type: 'NARRATION_LINE' }));
  await screen.findByText('오류 · APPROVAL_STALE');
  screen.getByText('승인이 유효하지 않습니다. 현재 대본을 다시 검수하세요.');
  expect(api.callsTo(REVIEW)).toHaveLength(0);
});

test('콘텐츠의 제작 안내는 합성하는 동안 1차 확인의 진행 자리로 잇는다', () => {
  for (const state of ['RENDER_READY', 'RENDERING'] as const) {
    cleanup();
    draw(<VideoGuide content={withScript('주제', { state })} />);
    expect(screen.getByRole('link').getAttribute('href')).toBe(`/contents/first-review?id=${CONTENT_ID}#approval`);
  }
});
