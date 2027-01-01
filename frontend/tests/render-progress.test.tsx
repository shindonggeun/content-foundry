import { focusManager } from '@tanstack/react-query';
import { act, cleanup, render as draw, screen, waitFor } from '@testing-library/react';
import { useState } from 'react';
import { afterEach, expect, test, vi } from 'vitest';
import { ApiError, type ErrorCode } from '@/api/client';
import type { ContentState } from '@/api/contents';
import type { FirstReview } from '@/api/first-review';
import type { Job } from '@/api/jobs';
import { JobDetail } from '@/components/job-detail';
import { VideoGuide } from '@/components/video-guide';
import { standingOf, type MadeScene, type Read } from '@/jobs/first-review-data';
import { jobName } from '@/jobs/progress';
import { RENDER_REASONS, RenderProgress } from '@/jobs/render-progress';
import { SCENE_REASONS, SceneProgress, useLiveScenes } from '@/jobs/scene-progress';
import { CONTENT_ID, revision, TOPIC_ID, withScript } from './content-helpers';
import { CHANNEL_ID, failure, renderApp, reply, session, stubApi } from './helpers';

const uuid = (n: number) => `00000000-0000-4000-8000-${String(n).padStart(12, '0')}`;
vi.mock('next/navigation', () => ({ usePathname: () => '/jobs/view', useSearchParams: () => new URLSearchParams({ id: uuid(701) }) }));
afterEach(() => {
  focusManager.setFocused(undefined);
  vi.unstubAllGlobals();
  vi.useRealTimers();
});

const { revisionId } = revision();
const hash = (letter: string) => letter.repeat(64);
const blocked = { allowed: false, reasonCode: 'JOB_STATE_CONFLICT' as const };
const jobOf = (status: Job['status'], lastErrorCode: string | null = null, values: Partial<Job> = {}): Job => ({
  jobId: uuid(701), channelId: CHANNEL_ID, subjectType: 'REVISION', topicId: null, contentId: CONTENT_ID, revisionId, type: 'RENDER_FINAL', status,
  actions: { retry: status === 'FAILED' ? { allowed: true, reasonCode: null } : blocked, cancel: blocked }, attempts: [], dispatchGeneration: 1,
  lastErrorCode, nextRunAt: null, createdAt: '2026-12-01T00:00:00Z', updatedAt: '2026-12-01T00:10:00Z', ...values,
});
const currentOf = ({ jobId, status }: Job, state: ContentState = 'RENDERING', values: Partial<FirstReview['currentProduction']> = {}) => (
  { productionId: uuid(600), productionNo: 1, valid: true, finished: state === 'REVIEW_REQUIRED', jobId, jobStatus: status, scenes: [], ...values });
const reviewOf = (values: Partial<FirstReview> = {}): FirstReview => {
  const target = (subjectId: string, subjectVersion: number, letter: string, n: number) => ({ subjectId, subjectVersion, subjectHash: hash(letter), approvalId: uuid(n) });
  return {
    topic: { ...target(TOPIC_ID, 1, 'a', 301), title: '주제', brief: null }, evidence: target(TOPIC_ID, 4, 'b', 302), script: target(revisionId, 3, 'c', 303), production: target(revisionId, 3, 'd', 304),
    productionSettingsVersion: 7, voiceSource: 'SCENE_VIDEO', captionPresetId: 'caption-bold-01', problems: [], narrationTrackId: null, lastScriptDecisionId: null, currentProduction: null, acceptanceEnabled: true,
    scenes: revision().scenes.map(({ sceneId, seq }) => ({ sceneId, sceneNo: seq, assetId: uuid(seq), voiceChecked: true, tool: null, visibleWatermark: null, willGenerate: false })), ...values,
  };
};
const readOf = (job: Job, state: ContentState = 'RENDERING', values: Partial<Read> = {}, review: Partial<FirstReview> = {}): Read => ({
  content: withScript('주제', { state }), refusal: null, render: job,
  target: { review: reviewOf({ currentProduction: currentOf(job, state), ...review }), revision: revision(), decision: null, plan: null }, ...values,
});
/** 1차 확인을 읽을 수 없으면 지금 제작을 모른다. */
const refused = (code: ErrorCode) => ({ target: null, refusal: new ApiError(409, { code, message: '거절', traceId: 'b'.repeat(32), details: [] }) });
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
  ['RENDER_PRODUCTION_INVALID', /관리자에게 작업 ID를 알려 주세요. 이 화면에서 지금 내용을 확인하고 다시 접수하세요/, /재시도/],
  ['TIMELINE_REJECTED', /막힌 이유가 보이면 해결한 뒤 다시 접수하세요.*보이지 않으면.*같은 이유로 멈출 수 있습니다/, /재시도/],
  ['RENDER_INPUT_REJECTED', /로그에만 있습니다.*영상을 바꾼 뒤 이 화면에서 다시 접수하세요.*자막이 이유이면.*검수 전으로 돌아갑니다. 검수를 다시 요청하고 1차 확인을 다시 받아야 하며, 장면 영상도 다시 연결/, /재시도/],
  ['RENDER_CHECK_FAILED', /로그에만 있습니다.*영상을 바꾼 뒤 이 화면에서 다시 접수하세요.*자막이 이유이면.*검수 전으로 돌아갑니다. 검수를 다시 요청하고 1차 확인을 다시 받아야 하며, 장면 영상도 다시 연결/, /재시도/],
  ['RENDER_INPUT_CORRUPTED', /저장소의 파일을 확인.*영상을 다시 올려 연결한 뒤 이 화면에서 다시 접수하세요/, /재시도/],
  ['RENDER_TIMEOUT', /서버의 부하를 확인해 달라고 한 뒤 합성 작업 화면에서 재시도하세요.*재시도해도 멈춥니다. 그때는 이 화면에서 다시 접수하세요/, null],
  ['RENDER_MEMORY_EXCEEDED', /서버의 메모리를 확인해/, null],
  ['RENDER_DISK_FULL', /서버의 디스크를 확인해/, null],
  ['RENDER_STORAGE_UNAVAILABLE', /파일 저장소를 확인해/, null],
  ['RENDER_DATABASE_UNAVAILABLE', /잠시 뒤 합성 작업 화면에서 재시도하세요.*다시 실패하면 서버 관리자에게 worker의 로그를/, null],
  ['RENDER_NOT_SAVED', /잠시 뒤 합성 작업 화면에서 재시도하세요.*다시 실패하면 서버 관리자에게 worker의 로그를/, null],
  ['RENDER_STORED_BY_ANOTHER_RUN', /잠시 뒤 합성 작업 화면에서 재시도하세요.*다시 실패하면 서버 관리자에게 worker의 로그를/, null],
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
  ['제작을 정지해 기다린다', jobOf('RETRY_WAIT', 'PRODUCTION_HELD', { attempts, nextRunAt: '2026-12-01T03:00:00Z' }),
    [/정지해 기다리는 작업입니다. 정지를 풀면 1분쯤 안에 이어서 실행합니다/], /PRODUCTION_HELD|직전 시도|자동으로 다시|모르는/],
  ['정지를 풀어 다시 기다린다', jobOf('READY', 'PRODUCTION_HELD', { attempts }), [/아직 이 작업을 받지 않았습니다/], /PRODUCTION_HELD|직전 시도|모르는/],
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

test('작업이 실패로 남아도 제작에 완성본이 있으면 그렇게 말하고 할 일을 재촉하지 않는다', () => {
  for (const status of ['FAILED', 'BLOCKED', 'CANCELLED'] as const) {
    const job = jobOf(status, 'LEASE_EXPIRED');
    const { text, spoken } = show(job, readOf(job, 'REVIEW_REQUIRED'));
    expect(spoken).toBe('완성본이 있습니다');
    expect(text).toMatch(/2차 확인을 기다립니다.*재시도할 필요가 없습니다/);
    expect(text).not.toMatch(/재시도하세요|접수하세요|LEASE_EXPIRED|관리자/);
  }
  // 콘텐츠의 상태로 짐작하지 않는다
  const job = jobOf('FAILED', 'LEASE_EXPIRED');
  const { spoken } = show(job, readOf(job, 'REVIEW_REQUIRED', {}, { currentProduction: currentOf(job) }));
  expect(spoken).toBe('합성 작업 · 실패');
});

const dropped: [string, ContentState, Partial<FirstReview['currentProduction']>, RegExp][] = [
  ['내용이나 승인이 바뀌었다', 'RENDERING', { valid: false }, /접수한 뒤 내용이나 승인이 바뀌어/],
  ['영상이 바뀌어 파일 준비로 돌아갔다', 'ASSETS_PENDING', { valid: false }, /접수한 뒤 내용이나 승인이 바뀌어/],
  ['유효하지만 파일 준비로 돌아갔다', 'ASSETS_PENDING', {}, /콘텐츠가 ‘파일 준비 중’으로 돌아와 앞의 (제작|합성 작업)을 잇지 않습니다/],
];
test.each(dropped)('지금 제작을 쓸 수 없으면 완성본이 있든 진행 중이든 다시 접수하게 한다: %s', (_, state, current, why) => {
  const read = (job: Job, finished = false) => readOf(job, state, {}, { currentProduction: currentOf(job, state, { ...current, finished }) });
  for (const job of [jobOf('SUCCEEDED'), jobOf('FAILED', 'LEASE_EXPIRED')]) {
    const { text, spoken } = show(job, read(job, true));
    expect(spoken).toBe('앞의 제작을 쓸 수 없습니다');
    expect(text).toMatch(why);
    expect(text).toMatch(/이미 만든 완성본은 지금 승인에 쓰지 않습니다.*이 화면에서 지금 내용을 확인하고 다시 접수하세요/);
    expect(text).not.toMatch(/2차 확인을 기다립니다|재시도/);
  }
  const waiting = jobOf('RETRY_WAIT', 'RENDER_TIMEOUT', { attempts });
  const moving = show(waiting, read(waiting));
  expect(moving.spoken).toBe(`앞의 ${current!.valid === false ? '제작을' : '합성 작업을'} 쓸 수 없습니다`);
  expect(moving.text).toMatch(why);
  expect(moving.text).toMatch(/작업 상태 자동 재시도 대기.*지금 작업은 완성본을 저장하지 않습니다.*이 화면에서 지금 내용을 확인하고 다시 접수하세요/);
  expect(moving.text).not.toMatch(/지금 할 일은 없습니다/);
  // 멈춘 까닭은 그대로 보인다
  const failed = jobOf('FAILED', 'RENDER_TIMEOUT');
  const stopped = show(failed, read(failed));
  expect(stopped.spoken).toBe('합성 작업 · 실패');
  expect(stopped.text).toMatch(/제한 시간 안에 끝나지 않았습니다.*이어서 할 수 없습니다. 재시도하지 마세요.*이 화면에서 지금 내용을 확인하고 다시 접수하세요/);
  expect(stopped.text).not.toMatch(/재시도하세요/);
});

test('대본이 새 버전이면 1차 확인을 읽을 수 없어도 앞의 제작을 쓸 수 없다고 한다', () => {
  const content = withScript('주제', { state: 'SCRIPT_READY', currentRevision: { ...withScript('').currentRevision!, revisionId: uuid(9) } });
  const job = jobOf('SUCCEEDED');
  const { text, spoken } = show(job, readOf(job, 'SCRIPT_READY', { content, ...refused('CONTENT_STATE_CONFLICT') }));
  expect(spoken).toBe('앞의 제작을 쓸 수 없습니다');
  expect(text).toMatch(/지금은 접수할 수 없습니다. 이 화면에서 막힌 이유를 보고 먼저 해결하세요/);
});

test('유효한 제작이라도 승인할 수 없는 이유가 생겼으면 재시도 대신 그 이유부터 보게 한다', () => {
  const problems = { problems: [{ sceneNo: 1, reason: '짧습니다' }] };
  const todo = /지금은 접수할 수 없습니다. 이 화면에서 막힌 이유를 보고 먼저 해결하세요/;
  const texts = [jobOf('FAILED', 'RENDER_TIMEOUT'), jobOf('RETRY_WAIT', 'RENDER_TIMEOUT', { attempts }), jobOf('CANCELLED')]
    .map((job) => show(job, readOf(job, 'RENDERING', {}, { ...problems, currentProduction: currentOf(job) })).text);
  expect(texts[0]).toMatch(/이어서 할 수 없습니다. 재시도하지 마세요/);
  expect(texts[1]).toMatch(/완성본을 저장하지 않고 멈출 수 있습니다/);
  for (const text of texts) {
    expect(text).toMatch(todo);
    expect(text).not.toMatch(/다시 접수하세요|재시도하세요|지금 할 일은 없습니다/);
  }
  // 이미 만든 완성본은 그대로 유효하다
  const done = jobOf('SUCCEEDED');
  expect(show(done, readOf(done, 'REVIEW_REQUIRED', {}, { ...problems, currentProduction: currentOf(done, 'REVIEW_REQUIRED') })).text).toMatch(/2차 확인을 기다립니다/);
});

test.each<[ErrorCode, RegExp]>([
  ['APPROVAL_STALE', /유효한 근거 승인이 없어 지금은 접수할 수 없습니다. 근거부터 다시 승인하세요/],
  ['CONTENT_STATE_CONFLICT', /지금은 접수할 수 없습니다. 이 화면에서 막힌 이유를 보고 먼저 해결하세요/],
])('1차 확인이 %s 로 거절되면 제작이 유효한지 단정하지 않고, 접수할 수 없는 까닭을 말한다', (code, todo) => {
  const jobs = [jobOf('SUCCEEDED'), jobOf('FAILED', 'RENDER_TIMEOUT'), jobOf('CANCELLED'), jobOf('RETRY_WAIT', 'RENDER_TIMEOUT', { attempts })];
  const [done, ...rest] = jobs.map((job) => show(job, readOf(job, 'RENDERING', refused(code))));
  for (const { text } of [done!, ...rest]) {
    expect(text).toMatch(/확인하지 못했습니다/);
    expect(text).not.toMatch(/쓸 수 없습니다|이어서 할 수 없습니다|2차 확인을 기다립니다|만들지 않습니다|재시도하세요|다시 접수하세요|지금 할 일은 없습니다/);
  }
  expect(done!.spoken).toBe('완성본이 있습니다');
  for (const { text } of rest) expect(text).toMatch(todo);
});

const OFF = '이 환경은 지금 접수를 받지 않아 다시 접수할 수 없습니다. 서버 관리자가 켠 뒤에 할 수 있습니다.';
test.each<[string, Job, RegExp, Partial<FirstReview['currentProduction']>?]>([
  ['취소됐다', jobOf('CANCELLED'), /완성본을 만들지 않습니다/],
  ['앞의 제작이 무효다', jobOf('BLOCKED', 'PRODUCTION_SUPERSEDED'), /이어서 할 수 없습니다/, { valid: false }],
  ['무효인 채 진행 중이다', jobOf('RUNNING'), /완성본을 저장하지 않습니다/, { valid: false }],
  ['REACCEPT', jobOf('FAILED', 'APPROVAL_STALE'), /대본 승인이 유효하지 않습니다/],
  ['REVIEW', jobOf('FAILED', 'TIMELINE_REJECTED'), /막힌 이유가 보이면 해결하세요. 보이지 않으면 서버 관리자에게 작업 ID를 알려 주세요/],
  ['SCENE', jobOf('FAILED', 'RENDER_INPUT_REJECTED'), /그 장면의 영상을 바꾸세요. 그대로 다시 하면 같은 이유로 멈춥니다/],
  ['FILE', jobOf('FAILED', 'RENDER_INPUT_CORRUPTED'), /그 장면의 영상을 다시 올려 연결하세요. 그대로 다시 하면 같은 이유로 멈춥니다/],
  ['RETRY', jobOf('FAILED', 'RENDER_TIMEOUT'), /재시도하세요.*그사이 승인한 내용이 바뀌었으면 재시도해도 멈춥니다/],
])('접수가 꺼졌으면 할 일은 남기고 다시 접수하라고 하지 않으며, 작업 화면은 꺼진 것을 한 번 알린다: %s', (_, job, todo, current) => {
  const read = readOf(job, 'RENDERING', {}, { acceptanceEnabled: false, currentProduction: currentOf(job, 'RENDERING', current) });
  for (const onJobPage of [false, true]) {
    const { text } = show(job, read, { onJobPage });
    expect(text).toMatch(todo);
    expect(text).not.toMatch(/접수하세요|접수하면 같은|false/);
    // 1차 확인 화면은 승인 자리에서 알린다
    expect(text.split(OFF)).toHaveLength(onJobPage ? 2 : 1);
  }
});

test('접수가 꺼졌어도 다시 접수할 것이 없으면 작업 화면에서 알리지 않는다', () => {
  // 앞의 작업에서는 새 작업으로 잇는다. 접수는 그 작업의 일이다
  const [moving, done, next] = [jobOf('RUNNING'), jobOf('SUCCEEDED'), jobOf('FAILED', 'RENDER_TIMEOUT', { jobId: uuid(702) })];
  const off = { acceptanceEnabled: false };
  for (const [job, read] of [
    [moving, readOf(moving, 'RENDERING', {}, { ...off, currentProduction: currentOf(moving) })],
    [done, readOf(done, 'REVIEW_REQUIRED', {}, { ...off, currentProduction: currentOf(done, 'REVIEW_REQUIRED') })],
    [done, readOf(next, 'RENDERING', {}, { ...off, currentProduction: currentOf(next) })],
  ] as const) expect(show(job, read, { onJobPage: true }).text).not.toMatch(/접수를 받지 않아/);
});

test('앞의 제작이 유효해도 확인한 앱 음성이 바뀌었으면 앞의 음성으로 만든 것이라 하고 다시 접수하게 한다', () => {
  const read = (job: Job, finished = false, values: Partial<FirstReview> = {}, state: ContentState = 'RENDERING') => readOf(job, state, {}, {
    voiceSource: 'APP_SPEECH', production: { ...reviewOf().production, approvalId: null }, currentProduction: currentOf(job, state, { finished }), ...values,
  });
  const why = /접수한 뒤 앱 음성이나 발음 사전이 바뀌어, 지금 확인할 음성은 앞의 제작과 다릅니다/;
  const again = /지금 음성으로 만들려면 이 화면에서 지금 내용을 확인하고 다시 접수하세요/;
  const running = jobOf('RUNNING');
  const moving = show(running, read(running));
  // 앞의 음성으로는 끝까지 만든다. 저장하지 않는다고 하지 않는다
  expect(moving.spoken).toBe('합성 작업 · 실행 중');
  for (const pattern of [why, /이 작업은 앞에서 확인한 음성으로 완성본을 만듭니다/, again]) expect(moving.text).toMatch(pattern);
  expect(moving.text).not.toMatch(/저장하지 않|쓸 수 없습니다/);
  const done = jobOf('SUCCEEDED');
  const made = show(done, read(done, true));
  expect(made.spoken).toBe('완성본이 있습니다');
  for (const pattern of [why, /이 완성본은 앞에서 확인한 음성으로 만들었습니다/, again]) expect(made.text).toMatch(pattern);
  expect(made.text).not.toMatch(/2차 확인을 기다립니다/);
  const failed = jobOf('FAILED', 'RENDER_TIMEOUT');
  expect(show(failed, read(failed)).text).toMatch(/제한 시간.*재시도하면 앞에서 확인한 음성으로 만듭니다.*다시 접수하세요/);
  // 새 음성이 아직 없으면 접수보다 그것이 먼저다
  expect(show(running, read(running, false, { problems: [{ sceneNo: null, reason: '음성이 없습니다' }] })).text).toMatch(/막힌 이유를 보고 먼저 해결하세요/);
  // 앱이 만들 장면이 있어도 접수할 수 있다
  const scenes = reviewOf().scenes.map((scene) => ({ ...scene, willGenerate: true }));
  expect(show(running, read(running, false, { scenes })).text).toMatch(again);
  // 파일 준비로 돌아갔으면 지금 작업은 저장하지 않는다
  expect(show(running, read(running, false, {}, 'ASSETS_PENDING')).text).toMatch(/지금 작업은 완성본을 저장하지 않습니다/);
});

test('접수할 때의 승인이 무효가 된 까닭에 근거의 기한과 새 회차, 원문을 넣는다', () => {
  expect(show(jobOf('BLOCKED', 'APPROVAL_STALE')).text).toMatch(/새 조사 회차나 원문 변경, 지난 검토 기한으로 근거의 승인이 무효가/);
});

test('지금 제작의 완성본만 2차 확인으로 잇는다', () => {
  const done = jobOf('SUCCEEDED');
  const linked = (job: Job, read: Read | null) => {
    show(job, read);
    return screen.queryByRole('link', { name: '2차 확인 열기' })?.getAttribute('href') ?? null;
  };
  const href = `/contents/final-review?id=${CONTENT_ID}`;
  const returned = { currentProduction: currentOf(done, 'REVIEW_REQUIRED') };
  expect(linked(done, readOf(done, 'REVIEW_REQUIRED'))).toBe(href);
  // 최종 승인을 지나면 1차 확인은 읽을 수 없다. 반려해 돌아온 완성본도 까닭과 함께 볼 수 있다
  expect(linked(done, readOf(done, 'APPROVED', refused('CONTENT_STATE_CONFLICT')))).toBe(href);
  // 승인한 것은 콘텐츠의 상태로 안다. 아직 유효한지는 모른다
  const { text } = show(done, readOf(done, 'APPROVED', refused('CONTENT_STATE_CONFLICT')));
  expect(text).toMatch(/완성본을 승인한 콘텐츠입니다. 승인이 아직 유효한지는 2차 확인에서 보세요/);
  expect(text).not.toMatch(/확인하지 못했습니다|2차 확인을 기다립니다/);
  expect(linked(done, readOf(done, 'ASSETS_PENDING', {}, returned))).toBe(href);
  // 새 제작이 있거나, 대본을 고쳤거나, 지금 제작을 모르거나, 아직 완성하지 않았다
  const next = jobOf('RUNNING', null, { jobId: uuid(702) });
  const revised = withScript('주제', { state: 'SCRIPT_READY' });
  expect(linked(done, readOf(next))).toBeNull();
  expect(linked(done, readOf(done, 'SCRIPT_READY', { ...refused('CONTENT_STATE_CONFLICT'), content: { ...revised, currentRevision: { ...revised.currentRevision!, revisionId: uuid(9) } } }))).toBeNull();
  expect(linked(done, readOf(done, 'APPROVED', { ...refused('CONTENT_STATE_CONFLICT'), render: undefined }))).toBeNull();
  expect(linked(done, null)).toBeNull();
  expect(linked(jobOf('RUNNING'), readOf(jobOf('RUNNING')))).toBeNull();
});

test('지난 제작의 완성본은 지금 제작의 것이 아니라고 한다', () => {
  const done = jobOf('SUCCEEDED');
  const next = jobOf('RUNNING', null, { jobId: uuid(702) });
  const old = show(done, readOf(next));
  expect(old.spoken).toBe('앞 제작의 완성본이 있습니다');
  expect(old.text).toMatch(/앞 제작의 것이고, 지금 제작의 것이 아닙니다.*새로 접수한 합성 작업이 있습니다/);
  // 새 작업이 완성했다고 앞의 실패한 작업이 완성한 것은 아니다
  const failed = jobOf('FAILED', 'RENDER_TIMEOUT');
  const { text, spoken } = show(failed, readOf({ ...next, status: 'SUCCEEDED' }, 'REVIEW_REQUIRED'));
  expect(spoken).toBe('합성 작업 · 실패');
  expect(text).not.toMatch(/완성본은 앞 제작의 것/);
  // 지금 제작이 무효여도 그것은 앞 작업의 일이 아니다
  const invalid = readOf(next, 'RENDERING', {}, { currentProduction: currentOf(next, 'RENDERING', { valid: false }) });
  expect(show(failed, invalid).text).not.toMatch(/내용이나 승인이 바뀌/);
  // 1차 확인을 읽을 수 없어도 작업 목록에서 본 새 작업은 안다
  expect(show(done, readOf(next, 'RENDERING', refused('APPROVAL_STALE'))).spoken).toBe('앞 제작의 완성본이 있습니다');
});

test('1차 확인을 읽지 못했으면 완성됐는지 단정하지 않고 재촉하지 않는다', () => {
  for (const status of ['FAILED', 'BLOCKED', 'CANCELLED'] as const) {
    const job = jobOf(status, 'RENDER_TIMEOUT');
    const { text, spoken } = show(job, null);
    expect(spoken).toMatch(/^합성 작업 · (실패|차단됨|취소됨)$/);
    expect(text).toMatch(/완성본이 이미 있는지 확인하지 못했습니다. 1차 확인에서 지금 상태를 먼저 확인하세요/);
    expect(text).not.toMatch(/재시도하세요|접수하세요|만들지 않습니다/);
  }
  // 끝난 작업을 읽는 동안에도 지난 제작인지, 완성본이 있는지 모른다
  for (const status of ['SUCCEEDED', 'FAILED', 'CANCELLED'] as const) {
    const { container } = draw(<RenderProgress job={jobOf(status)} read={undefined} stale={false} onJobPage />);
    expect(container.querySelector('[role=status]')!.textContent).toBe('합성 작업 · 결과 확인 중');
    expect(container.textContent).not.toMatch(/완성본이 있습니다|만들지 않습니다|하세요/);
    cleanup();
  }
});

test.each<[string, (job: Job) => Read | null]>([
  ['아무것도 읽지 못했다', () => null],
  ['승인할 대상을 읽지 못했다', (job) => readOf(job, 'RENDERING', { target: null })],
])('진행 중인데 지금 내용의 것인지 모르면 그렇게 말한다: %s', (_, read) => {
  const job = jobOf('RUNNING');
  const { text, spoken } = show(job, read(job));
  expect(spoken).toBe('합성 작업 · 실행 중');
  expect(text).toMatch(/지금 내용으로 접수한 것인지 확인하지 못했습니다/);
});

const retryOf = (reasonCode: 'CHANNEL_ACCESS_DENIED' | 'TARGET_ARCHIVED') => ({ actions: { retry: { allowed: false, reasonCode }, cancel: blocked } });
test.each([false, true])('재시도할 수 없는 사람에게는 재시도하라고 하지 않는다 (작업 화면 %s)', (onJobPage) => {
  const denied = jobOf('FAILED', 'RENDER_TIMEOUT', retryOf('CHANNEL_ACCESS_DENIED'));
  const { text } = show(denied, readOf(denied), { onJobPage });
  expect(text).toMatch(/EDITOR 이상인 사람에게 재시도를 요청하세요/);
  expect(text).not.toMatch(/재시도하세요/);
  const stored = jobOf('FAILED', 'RENDER_TIMEOUT', retryOf('TARGET_ARCHIVED'));
  expect(show(stored, readOf(stored), { onJobPage }).text).toMatch(/먼저 복원하세요/);
  expect(screen.queryByText(/재시도하세요|접수하세요/)).toBeNull();
});

test('보관했으면 어떤 이유로 멈췄어도 복원이 먼저다', () => {
  const values = { content: withScript('주제', { state: 'RENDERING', archivedAt: '2026-12-02T00:00:00Z' }) };
  for (const job of [jobOf('FAILED', 'APPROVAL_STALE'), jobOf('FAILED', 'RENDER_INPUT_REJECTED'), jobOf('CANCELLED')]) {
    for (const { text } of [show(job, readOf(job, 'RENDERING', values)), show(job, readOf(job), { archived: true })]) {
      expect(text).toMatch(/먼저 복원하세요/);
      expect(text).not.toMatch(/접수하세요/);
    }
  }
});

type Status = Job['status'];
const madeScene = (sceneNo: number, image: Status, video: Status, code: string | null = null, regenerated = false): MadeScene => ({
  sceneId: `scene-${sceneNo}`, sceneNo, regenerated,
  // 걸린 단계에만 이유가 있다
  steps: [{ step: 'IMAGE', jobId: uuid(7000 + sceneNo), status: image, lastErrorCode: video === 'WAITING_DEPENDENCY' ? code : null },
    { step: 'VIDEO', jobId: uuid(8000 + sceneNo), status: video, lastErrorCode: video === 'WAITING_DEPENDENCY' ? null : code }],
});
const waiting = jobOf('WAITING_DEPENDENCY');
/** 합성이 앱이 만드는 장면을 기다린다. */
const madeOf = (scenes: unknown, job = waiting, values: Partial<FirstReview['currentProduction']> = {}, state: ContentState = 'RENDER_READY', review: Partial<FirstReview> = {}) =>
  readOf(job, state, {}, { currentProduction: currentOf(job, state, { scenes: scenes as MadeScene[], ...values }), ...review });
function showScenes(read: Read) {
  cleanup();
  const { container } = draw(<SceneProgress read={read} />);
  return { text: container.textContent!, rows: [...container.querySelectorAll('li')].map((item) => item.textContent!), spoken: screen.queryByRole('status')?.textContent };
}

test('서버의 장면 작업이 남기는 오류 코드를 모두 안다', () => {
  // SceneAssetHandler, SceneAssetJob, ProviderCalls, BudgetLedger, ProductionStop, JobFailure, JobChanges, JdbcJobStore 가 적는 코드다. 서버에 더하면 여기와 표를 함께 고친다
  expect(Object.keys(SCENE_REASONS).sort()).toEqual([
    'APPROVAL_STALE', 'BUDGET_ACCOUNT_DISABLED', 'BUDGET_ACCOUNT_MISMATCH', 'BUDGET_CASH_NOT_ALLOWED', 'BUDGET_EXHAUSTED', 'BUDGET_NO_POOL', 'BUDGET_OBSERVATION_MISSING',
    'BUDGET_OBSERVATION_STALE', 'BUDGET_POOL_BLOCKED', 'BUDGET_PRICE_UNKNOWN', 'CANCEL_REQUESTED', 'LEASE_EXPIRED', 'PRODUCTION_PAUSED', 'PRODUCTION_SUPERSEDED',
    'PROVIDER_REJECTED', 'SCENE_FILE_UNREADABLE', 'SCENE_GENERATION_FAILED', 'SCENE_IMAGE_MISSING', 'SCENE_INPUT_INVALID', 'SCENE_NOT_SAVED', 'SCENE_PROMPT_MISSING',
    'SCENE_PROVIDER_MISMATCH', 'SCENE_RESULT_UNUSABLE', 'SCENE_UNAVAILABLE', 'UNCLASSIFIED_ERROR',
  ]);
});

const STATUSES: Status[] = ['WAITING_DEPENDENCY', 'READY', 'RUNNING', 'RETRY_WAIT', 'SUCCEEDED', 'NEEDS_RECONCILIATION', 'FAILED', 'BLOCKED', 'CANCELLED'];
/** 합성이 기다릴 때 서버의 SceneJobs.isStuck. 세로는 영상, 가로는 STATUSES 순서의 그림이고 X 면 다시 접수해야 한다. 그림은 영상이 기다릴 때만 본다. */
const STUCK: [video: Status, images: string][] = [
  ['WAITING_DEPENDENCY', '......XXX'],
  ...(['READY', 'RUNNING', 'RETRY_WAIT', 'SUCCEEDED', 'NEEDS_RECONCILIATION'] as const).map((video): [Status, string] => [video, '.........']),
  ...(['FAILED', 'BLOCKED', 'CANCELLED'] as const).map((video): [Status, string] => [video, 'XXXXXXXXX']),
];
test.each(STUCK)('합성이 기다리는 장면이 스스로 이어지지 않을 때만 멈춘 것이다: 영상이 %s', (video, images) => {
  const standings = (status: Status) => STATUSES.map((image) => standingOf(madeOf([madeScene(2, 'SUCCEEDED', 'SUCCEEDED'), madeScene(1, image, video)], jobOf(status))));
  expect(standings('WAITING_DEPENDENCY')).toEqual([...images].map((stuck) => (stuck === 'X' ? 'STOPPED' : 'MOVING')));
  // 합성이 이미 시작했거나 끝났으면 장면을 보지 않는다
  for (const status of STATUSES.slice(1)) expect(new Set(standings(status))).toEqual(new Set([['READY', 'RUNNING', 'RETRY_WAIT'].includes(status) ? 'MOVING' : 'STOPPED']));
});

// 서버는 MOVING 으로 본다. 응답에 까닭이 없어 다시 접수할 길을 열어 두는 쪽으로 어긋난다
test.each<[string, MadeScene]>([
  ['결과를 적은 뒤 취소된 영상은 다시 접수한 합성이 기다리지 않는다', madeScene(1, 'SUCCEEDED', 'CANCELLED')],
  ['결과를 적은 뒤 실패한 영상도 다시 접수한 합성이 기다리지 않는다', madeScene(1, 'SUCCEEDED', 'FAILED', 'LEASE_EXPIRED')],
  ['받을 결과가 남은 실패는 OWNER가 다시 낼 때까지 기다린다', madeScene(1, 'SUCCEEDED', 'FAILED', 'SCENE_UNAVAILABLE')],
])('알고 어긋난다: %s', (_, scene) => {
  expect(standingOf(madeOf([scene, madeScene(2, 'RUNNING', 'WAITING_DEPENDENCY')]))).toBe('STOPPED');
  // 그래서 합성이 시작할 수 없다거나 새로 만들어야 한다고 단정하지 않는다
  const text = show(waiting, madeOf([scene])).text + showScenes(madeOf([scene])).text;
  expect(text).toMatch(/장면 1의 작업이 멈춰 합성을 시작하지 못할 수 있습니다/);
  expect(text).not.toMatch(/시작할 수 없습니다|새로 만들어야|만들지 못했습니다/);
});

test('서버가 장면 만들기를 꺼 새로 접수하는 것만 막혔으면 접수한 제작은 이어진다', () => {
  const problem = (sceneNo: number | null) => ({ sceneNo, reason: '장면에 연결한 영상이 없습니다' });
  const standing = (scenes: MadeScene[], problems: FirstReview['problems'], values: Partial<FirstReview['currentProduction']> = {}, job = waiting) =>
    standingOf(madeOf(scenes, job, values, 'RENDER_READY', { problems }));
  const going = [madeScene(1, 'SUCCEEDED', 'RUNNING'), madeScene(2, 'SUCCEEDED', 'SUCCEEDED')];
  expect(standing(going, [problem(1), problem(2)])).toBe('MOVING');
  expect(standing(going, [problem(1)], { finished: true })).toBe('FINISHED');
  // 앱이 만들지 않는 장면이나 제작 전체의 이유가 하나라도 있으면 합성이 완성본을 저장하지 않을 수 있다
  for (const other of [problem(3), problem(null)]) expect(standing(going, [problem(1), other])).toBe('BLOCKED');
  expect(standing(going, [problem(1)], { valid: false })).toBe('STALE');
  // 멈춘 뒤에는 다시 접수할 수 없다
  expect(standing([madeScene(1, 'SUCCEEDED', 'FAILED')], [problem(1)])).toBe('BLOCKED');
  expect(standing(going, [problem(1)], {}, jobOf('FAILED'))).toBe('BLOCKED');
  expect(standingOf(madeOf(undefined, waiting, {}, 'RENDER_READY', { problems: [problem(1)] }))).toBe('BLOCKED');
  expect(show(waiting, madeOf(going, waiting, {}, 'RENDER_READY', { problems: [problem(1)] })).text).not.toMatch(/저장하지 않고 멈출|해결하세요/);
});

test('장면의 진행이 없거나 모양이 다르면 합성 작업의 상태만 본다', () => {
  for (const scenes of [undefined, null, 'x', [null], [{ sceneNo: 1 }], [{ sceneNo: 1, steps: [null] }]]) {
    const read = madeOf(scenes);
    expect(standingOf(read)).toBe('MOVING');
    expect(show(waiting, read).text).toMatch(/먼저 끝나야 하는 작업을 기다립니다/);
    expect(showScenes(read).text).toBe(scenes === undefined ? '' : '앱이 만드는 장면의 진행을 보일 수 없습니다. 서버의 응답이 이 화면이 아는 모양과 다릅니다.');
  }
});

test('합성이 어느 장면을 기다리는지, 멈췄으면 무엇을 할지 말한다', () => {
  const done = madeScene(1, 'SUCCEEDED', 'SUCCEEDED');
  expect(show(waiting, madeOf([done, madeScene(2, 'SUCCEEDED', 'RUNNING'), madeScene(3, 'RUNNING', 'WAITING_DEPENDENCY')])).text)
    .toMatch(/장면 2, 3의 영상 작업이 끝나면 합성을 시작합니다/);
  // 그림만 끝난 장면은 끝난 것이 아니다
  expect(show(waiting, madeOf([done, madeScene(2, 'SUCCEEDED', 'WAITING_DEPENDENCY')])).text).toMatch(/장면 2의 영상 작업이 끝나면 합성을 시작합니다/);
  expect(show(waiting, madeOf([done])).text).toMatch(/장면의 작업이 모두 끝나 합성이 시작되기를 기다립니다/);
  const failed = madeOf([done, madeScene(2, 'FAILED', 'WAITING_DEPENDENCY', 'SCENE_GENERATION_FAILED'), madeScene(3, 'SUCCEEDED', 'RUNNING')]);
  const { text, spoken } = show(waiting, failed);
  expect(screen.queryByRole('link', { name: '장면 영상 만들기' })).toBeNull();
  expect([spoken, text]).toEqual(['합성 작업 · 선행 작업 대기', expect.stringMatching(/장면 2의 작업이 멈춰 합성을 시작하지 못할 수 있습니다.*이 화면에서 지금 내용을 확인하고 다시 접수하세요/)]);
  expect(text).not.toMatch(/거절됩니다/);
  // 다시 내어 실행 중인 작업에 남은 코드는 앞 시도의 것이다
  expect(show(waiting, madeOf([madeScene(1, 'SUCCEEDED', 'FAILED', 'SCENE_GENERATION_FAILED'), madeScene(2, 'SUCCEEDED', 'RUNNING', 'SCENE_FILE_UNREADABLE')])).text).not.toMatch(/거절됩니다/);
  expect(show(waiting, failed, { onJobPage: true }).text).toMatch(/1차 확인에서 지금 내용을 확인하고/);
  expect(show(waiting, failed, { archived: true }).text).toMatch(/먼저 복원하세요/);
  // 승인할 수 없는 이유가 있으면 그것이 먼저다
  const problems = [{ sceneNo: null, reason: '반려한 주제입니다' }];
  expect(show(waiting, madeOf([madeScene(2, 'SUCCEEDED', 'FAILED')], waiting, {}, 'RENDER_READY', { problems })).text.match(/먼저 해결하세요|다시 접수하세요/g)).toEqual(['먼저 해결하세요']);
});

test.each([['FAILED', 'SCENE_FILE_UNREADABLE'], ['FAILED', 'SCENE_IMAGE_MISSING'], ['CANCELLED', 'SCENE_FILE_UNREADABLE']] as const)('다시 접수해도 만들 수 없는 장면은 영상을 연결하게 한다: %s, %s', (status, code) => {
  const read = madeOf([madeScene(1, 'SUCCEEDED', status, code)]);
  expect(show(waiting, read).text).toMatch(/그대로 다시 접수하면 장면 1의 만든 파일을 쓸 수 없어 거절됩니다. 먼저 그 장면에 영상을 직접 연결하세요/);
  screen.getByRole('link', { name: '장면 영상 만들기' });
  expect(showScenes(read).rows[0]).toMatch(/영상을 직접 연결한 뒤 다시 접수하세요/);
  // 승인할 수 없는 이유가 있으면 그것이 먼저다
  const problems = [{ sceneNo: null, reason: '반려한 주제입니다' }];
  expect(show(waiting, madeOf([madeScene(1, 'SUCCEEDED', 'FAILED', code)], waiting, {}, 'RENDER_READY', { problems })).text).not.toMatch(/거절됩니다/);
});

test('장면마다 그림과 영상의 상태를 순서대로 보이고 작업으로 잇는다', () => {
  const { spoken, rows } = showScenes(madeOf([madeScene(1, 'SUCCEEDED', 'SUCCEEDED'), madeScene(2, 'RUNNING', 'WAITING_DEPENDENCY'), madeScene(4, 'SUCCEEDED', 'RETRY_WAIT', 'PRODUCTION_HELD')]));
  expect(spoken).toBe('앱이 만드는 장면 3개 가운데 1개의 작업이 끝났습니다.');
  expect(rows).toEqual(['장면 1그림 · 완료영상 · 완료', '장면 2그림 · 실행 중영상 · 그림을 기다림',
    '장면 4그림 · 완료영상 · 자동 재시도 대기자동 제작을 정지해 기다립니다. 정지를 풀면 1분쯤 안에 이어서 실행합니다.']);
  expect(screen.getAllByRole('link').map((link) => link.getAttribute('href')))
    .toEqual([7001, 8001, 7002, 8002, 7004, 8004].map((n) => `/jobs/view?id=${uuid(n)}`));
});

test.each<[string, MadeScene, RegExp, RegExp | null]>([
  ['아는 이유로 실패했다', madeScene(1, 'SUCCEEDED', 'FAILED', 'SCENE_RESULT_UNUSABLE'), /영상이 장면보다 짧아.*다시 접수한 뒤 같은 이유로 또 멈추면 영상을 직접 연결하세요.*오류 코드 SCENE_RESULT_UNUSABLE.*작업 ID/, /이미 썼습니다/],
  ['그림이 한도 때문에 멈췄다', madeScene(1, 'FAILED', 'WAITING_DEPENDENCY', 'BUDGET_EXHAUSTED'), /남은 한도가 모자랍니다.*관리자에게 공급사의 계정, 가격과 한도를/, null],
  ['모르는 이유로 실패했다', madeScene(1, 'SUCCEEDED', 'FAILED', 'BRAND_NEW'), /이 화면이 모르는 이유입니다: BRAND_NEW.*무엇을 해야 하는지는 알 수 없습니다/, null],
  ['이름이 겹치는 이유다', madeScene(1, 'SUCCEEDED', 'FAILED', 'constructor'), /이 화면이 모르는 이유입니다: constructor/, null],
  ['이유가 없다', madeScene(1, 'SUCCEEDED', 'FAILED'), /멈춘 이유가 적혀 있지 않습니다/, null],
  ['취소했다', madeScene(1, 'SUCCEEDED', 'CANCELLED', 'SCENE_UNAVAILABLE'), /취소했거나 다시 접수하면서 취소됐습니다. 그 전에 만든 결과가 있을 수 있습니다/, /SCENE_UNAVAILABLE|저장소|다시 접수하세요/],
  ['쓸 수 없는 파일을 만든 뒤 취소됐다', madeScene(1, 'SUCCEEDED', 'CANCELLED', 'SCENE_FILE_UNREADABLE'), /취소됐습니다.*저장된 파일을 쓸 수 없고.*그대로 다시 접수하면 거절됩니다/, null],
  ['대조해야 한다', madeScene(1, 'SUCCEEDED', 'NEEDS_RECONCILIATION', 'UNCLASSIFIED_ERROR'), /결과를 확인하지 못했거나.*다시 접수해도 이 작업은 풀리지 않습니다.*OWNER.*버튼이 아직 없어/, null],
  ['한 번 다시 만든다', madeScene(1, 'SUCCEEDED', 'RETRY_WAIT', 'SCENE_GENERATION_FAILED', true), /직전 시도가 멈췄습니다. 공급사가.*자동으로 다시 실행합니다.*이미 썼습니다. 또 실패로 끝내면 바로 멈춥니다/, /다시 접수/],
  ['다시 실행하고 있다', madeScene(1, 'SUCCEEDED', 'RUNNING', 'SCENE_GENERATION_FAILED', true), /이미 썼습니다/, /SCENE_GENERATION_FAILED|실패로 끝냈습니다/],
  ['다시 만들어 끝났다', madeScene(1, 'SUCCEEDED', 'SUCCEEDED', null, true), /영상 · 완료$/, null],
  ['쓰지 않는 상태다', madeScene(1, 'SUCCEEDED', 'AWAITING_INPUT'), /장면 작업에서 쓰지 않는 상태라/, null],
  ['모르는 상태다', madeScene(1, 'SUCCEEDED', 'PAUSED' as Status), /영상 · 모르는 상태\(PAUSED\).*이어지는지 알 수 없습니다/, null],
  ['모르는 단계다', { ...madeScene(1, 'SUCCEEDED', 'RUNNING'), steps: [{ step: 'AUDIO' as 'IMAGE', jobId: uuid(1), status: 'RUNNING', lastErrorCode: null }] }, /모르는 단계\(AUDIO\) · 실행 중.*어디까지 됐는지 알 수 없습니다/, null],
])('장면이 걸린 단계의 이유와 할 일을 말한다: %s', (_, scene, text, absent) => {
  const [item] = showScenes(madeOf([scene])).rows;
  expect(item).toMatch(text);
  expect(item).not.toMatch(/만들지 못했습니다/);
  if (absent) expect(item).not.toMatch(absent);
});

test('영상을 바꿨다가 되돌려도 완성본이 없으면 다시 접수해 같은 제작을 잇는다', () => {
  const scenes = [madeScene(1, 'SUCCEEDED', 'FAILED', 'SCENE_FILE_UNREADABLE'), madeScene(2, 'SUCCEEDED', 'SUCCEEDED')];
  const read = madeOf(scenes, waiting, {}, 'ASSETS_PENDING');
  const { text, spoken } = show(waiting, read);
  expect(spoken).toBe('앞의 합성 작업을 쓸 수 없습니다');
  expect(text).toMatch(/앞의 합성 작업을 잇지 않습니다. 장면 영상을 바꿨다가 되돌렸을 때.*그대로 다시 접수하면 장면 1의 만든 파일을 쓸 수 없어 거절됩니다/);
  expect(text).not.toMatch(/앞의 제작|반려/);
  const shown = showScenes(read);
  expect(shown.spoken).toMatch(/^앱이 만드는 장면/);
  expect(shown.rows[0]).toMatch(/영상을 직접 연결한 뒤 다시 접수하세요/);
  // 확인할 음성까지 바뀌었으면 새 제작이다
  const { production } = reviewOf();
  const next = madeOf(scenes, waiting, {}, 'ASSETS_PENDING', { production: { ...production, approvalId: null } });
  expect(show(waiting, next).text).not.toMatch(/거절됩니다/);
  const revoiced = showScenes(next);
  expect(revoiced.spoken).toMatch(/^앞의 제작에서/);
  expect(revoiced.text).not.toMatch(/다시 접수/);
});

test('잇지 않을 제작의 장면은 이유만 말하고, 완성본이 있으면 장면을 보이지 않는다', () => {
  const scenes = [madeScene(1, 'SUCCEEDED', 'FAILED', 'SCENE_GENERATION_FAILED'), madeScene(2, 'SUCCEEDED', 'NEEDS_RECONCILIATION', 'LEASE_EXPIRED')];
  const { text, spoken } = showScenes(madeOf(scenes, waiting, { valid: false }));
  expect(spoken).toMatch(/^앞의 제작에서 앱이 만드는 장면/);
  expect(text).toMatch(/실패로 끝냈습니다/);
  expect(text).not.toMatch(/다시 접수|OWNER/);
  // 지금 제작인데 승인할 수 없는 이유가 생겼으면 그것을 푸는 것이 먼저다
  const blockedScenes = showScenes(madeOf(scenes, waiting, {}, 'RENDER_READY', { problems: [{ sceneNo: null, reason: '반려한 주제입니다' }] }));
  expect(blockedScenes.spoken).toMatch(/^앱이 만드는 장면/);
  expect(blockedScenes.text).not.toMatch(/다시 접수|OWNER/);
  expect(showScenes(madeOf(scenes, waiting, { finished: true })).text).toBe('');
});

test('이름을 아는 종류에만 이름을 주고 나머지는 그대로 둔다', () => {
  expect(['RENDER_FINAL', 'DISCOVERY_RUN', 'SCENE_ASSET', 'NARRATION_LINE'].map((type) => jobName(jobOf('READY', null, { type }))))
    .toEqual(['완성본 합성', '소재 발굴', '장면 만들기', 'NARRATION_LINE']);
});

const JOB = `GET /api/v1/jobs/${uuid(701)}`;
const REVIEW = `GET /api/v1/contents/${CONTENT_ID}/first-review`;
function openJob(job: Job, { state = 'RENDERING' as ContentState, latest = job, valid = true, scenes = [] as MadeScene[] } = {}) {
  const server = { job, state, latest, valid, scenes };
  const api = stubApi({
    'GET /api/v1/auth/session': () => reply(200, session()),
    [JOB]: () => reply(200, server.job),
    [`GET /api/v1/contents/${CONTENT_ID}`]: () => reply(200, withScript('주제', { state: server.state })),
    [REVIEW]: () => reply(200, reviewOf({ currentProduction: currentOf(server.latest, server.state, { valid: server.valid, scenes: server.scenes }) })),
    [`GET /api/v1/jobs/${uuid(702)}`]: () => reply(200, server.latest),
    [`GET /api/v1/contents/${CONTENT_ID}/revisions/3`]: () => reply(200, revision()),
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

test('할 일을 알기 전에는 재촉하지 않고, 읽지 못하면 1차 확인에서 확인하게 한다', async () => {
  const { api } = openJob(jobOf('FAILED', 'RENDER_TIMEOUT'));
  let refuse = () => {};
  api.routes[REVIEW] = () => new Promise((done) => (refuse = () => done(failure(400, 'VALIDATION_FAILED'))));
  await screen.findByText('완성본이 있는지와 지금 할 일을 확인하고 있습니다.');
  screen.getByText('합성이 제한 시간 안에 끝나지 않았습니다.');
  expect(screen.queryByText(/재시도하세요/)).toBeNull();
  refuse();
  await screen.findByText(/완성본이 이미 있는지 확인하지 못했습니다. 1차 확인에서/);
  screen.getByText('합성 작업 · 실패');
  expect(screen.queryByText(/재시도하세요/)).toBeNull();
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

test('작업이 멈추면 콘텐츠를 읽을 때까지 실패라고 하지 않고, 진행 중에는 앞에서 읽은 것을 둔다', async () => {
  vi.useFakeTimers({ toFake: ['setInterval', 'clearInterval'] });
  const { api, server, client } = openJob(jobOf('READY'), { state: 'ASSETS_PENDING', valid: false });
  const why = /지금 작업은 완성본을 저장하지 않습니다/;
  await screen.findByText(why);
  let answer = () => {};
  const review = api.routes[REVIEW]!;
  const wait = () => (api.routes[REVIEW] = (init) => new Promise((done) => (answer = () => done(review(init) as Response))));
  wait();
  server.job = server.latest = jobOf('RUNNING');
  await vi.advanceTimersByTimeAsync(3000);
  await screen.findByText('실행 중');
  screen.getByText(why);
  answer();
  // 두 번째 읽기가 끝난 뒤에 작업이 멈춘다
  await act(() => vi.waitFor(() => expect(client.isFetching()).toBe(0)));
  const spoken = screen.getByText('앞의 제작을 쓸 수 없습니다');
  const heard: string[] = [];
  const watch = new MutationObserver(() => heard.push(spoken.textContent!));
  watch.observe(spoken, { childList: true, characterData: true, subtree: true });
  wait();
  Object.assign(server, { state: 'REVIEW_REQUIRED', valid: true, job: jobOf('FAILED', 'LEASE_EXPIRED'), latest: jobOf('FAILED', 'LEASE_EXPIRED') });
  await vi.advanceTimersByTimeAsync(3000);
  await waitFor(() => expect(spoken.textContent).toBe('합성 작업 · 결과 확인 중'));
  await waitFor(() => expect(api.callsTo(REVIEW)).toHaveLength(3));
  answer();
  await waitFor(() => expect(spoken.textContent).toBe('완성본이 있습니다'));
  expect(heard).toEqual(['합성 작업 · 결과 확인 중', '완성본이 있습니다']);
  watch.disconnect();
});

test('작업은 그대로인데 콘텐츠의 버전이 오르면 다시 읽고, 같은 버전의 신호에는 읽지 않는다', async () => {
  const sources: EventTarget[] = [];
  vi.stubGlobal('EventSource', class extends EventTarget {
    static CLOSED = 2;
    readyState = 1;
    constructor() { super(); sources.push(this); }
    close() {}
  });
  const { api, server, client } = openJob(jobOf('SUCCEEDED'), { state: 'REVIEW_REQUIRED' });
  await screen.findByText(/완성본이 있고 2차 확인을 기다립니다/);
  const signal = async (version: number) => {
    await act(async () => void sources.at(-1)!.dispatchEvent(new MessageEvent('snapshot', { data: JSON.stringify({ contentId: CONTENT_ID, version, jobs: {} }) })));
    await act(() => vi.waitFor(() => expect(client.isFetching()).toBe(0)));
  };
  await signal(1);
  await signal(1);
  expect(api.callsTo(REVIEW)).toHaveLength(1);
  // 가짜 콘텐츠의 버전은 1 그대로라 계속 뒤처져 있어도 버전마다 한 번만 읽는다
  Object.assign(server, { state: 'ASSETS_PENDING', valid: false });
  await signal(2);
  await screen.findByText(/접수한 뒤 내용이나 승인이 바뀌어 앞의 제작은 쓸 수 없습니다/);
  await signal(2);
  expect(api.callsTo(REVIEW)).toHaveLength(2);
});

test('재시도한 작업이 같은 상태로 다시 멈춰도 새로 읽는다', async () => {
  vi.useFakeTimers({ toFake: ['setInterval', 'clearInterval'] });
  const { api, server } = openJob(jobOf('FAILED', 'RENDER_TIMEOUT'));
  await screen.findByText(/아래에서 재시도하세요/);
  server.latest = jobOf('READY', null, { jobId: uuid(702) });
  server.job = jobOf('FAILED', 'PRODUCTION_SUPERSEDED', { dispatchGeneration: 2 });
  await vi.advanceTimersByTimeAsync(3000);
  await screen.findByRole('link', { name: '새 합성 작업 보기' });
  expect(api.callsTo(REVIEW)).toHaveLength(2);
});

test('작업 화면도 작업을 다시 읽지 못하면 앞에서 읽은 상태라고 한다', async () => {
  vi.useFakeTimers({ toFake: ['setInterval', 'clearInterval'] });
  const { api } = openJob(jobOf('RUNNING'));
  await screen.findByText('합성 작업 · 실행 중');
  expect(screen.queryByText(/앞에서 읽은 상태입니다/)).toBeNull();
  api.routes[JOB] = () => failure(400, 'VALIDATION_FAILED');
  await vi.advanceTimersByTimeAsync(3000);
  await screen.findByText('작업의 지금 상태를 읽지 못했습니다. 아래는 앞에서 읽은 상태입니다.');
});

test('콘텐츠를 볼 수 없으면 창에 돌아올 때마다 다시 묻지 않는다', async () => {
  const { api } = openJob(jobOf('FAILED', 'RENDER_TIMEOUT'));
  const CONTENT = `GET /api/v1/contents/${CONTENT_ID}`;
  api.routes[CONTENT] = () => failure(404, 'RESOURCE_NOT_FOUND');
  await screen.findByText(/완성본이 이미 있는지 확인하지 못했습니다/);
  const [asked, jobs] = [api.callsTo(CONTENT).length, api.callsTo(JOB).length];
  act(() => {
    focusManager.setFocused(false);
    focusManager.setFocused(true);
  });
  // 작업은 다시 묻는다
  await waitFor(() => expect(api.callsTo(JOB).length).toBeGreaterThan(jobs));
  expect(api.callsTo(CONTENT)).toHaveLength(asked);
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

test('콘텐츠의 제작 안내는 완성본을 2차 확인으로 잇고, 승인한 뒤에도 끝났다고 단정하지 않는다', () => {
  for (const [state, label, note] of [['REVIEW_REQUIRED', '완성본 확인하기', /끝까지 보고 승인하거나 반려/], ['APPROVED', '승인 상태 확인하기', /아직 유효한지 확인하세요. 업로드와 공개는 아직/]] as const) {
    cleanup();
    const { container } = draw(<VideoGuide content={withScript('주제', { state })} />);
    expect(screen.getByRole('link', { name: label }).getAttribute('href')).toBe(`/contents/final-review?id=${CONTENT_ID}`);
    expect(container.textContent).toMatch(note);
    expect(container.textContent).toContain('영상 검수현재');
  }
  cleanup();
  draw(<VideoGuide content={withScript('주제', { state: 'ASSETS_PENDING' })} />);
  screen.getByText(/완성본을 반려했으면 아래의 ‘앞의 완성본과 결정 보기’에서 이유를 볼 수 있습니다/);
});

test('합성 작업 화면도 기다리는 장면의 진행을 다시 읽어 보인다', async () => {
  vi.useFakeTimers({ toFake: ['setInterval', 'clearInterval'] });
  const { api, server } = openJob(waiting, { scenes: [madeScene(1, 'RUNNING', 'WAITING_DEPENDENCY')] });
  await screen.findByText('장면 1의 영상 작업이 끝나면 합성을 시작합니다.');
  screen.getByRole('link', { name: '장면 1 그림 · 실행 중' });
  server.scenes = [madeScene(1, 'SUCCEEDED', 'FAILED', 'SCENE_GENERATION_FAILED')];
  await act(() => vi.advanceTimersByTimeAsync(5000));
  await screen.findByText('장면 1의 작업이 멈춰 합성을 시작하지 못할 수 있습니다.');
  screen.getByText(/1차 확인에서 지금 내용을 확인하고 다시 접수하세요/);
  // 다른 곳에서 다시 낸 것도 저절로 보인다
  server.scenes = [madeScene(1, 'SUCCEEDED', 'RUNNING', 'SCENE_GENERATION_FAILED')];
  await act(() => vi.advanceTimersByTimeAsync(5000));
  await screen.findByText('장면 1의 영상 작업이 끝나면 합성을 시작합니다.');
  expect(api.callsTo(REVIEW)).toHaveLength(5);
});

test('합성 작업 화면에서 바뀐 진행을 다시 읽지 못하면 그렇게 말하고 다시 읽게 한다', async () => {
  vi.useFakeTimers({ toFake: ['setInterval', 'clearInterval'] });
  const { api, server, user } = openJob(waiting, { scenes: [madeScene(1, 'RUNNING', 'WAITING_DEPENDENCY')] });
  await screen.findByText('장면 1의 영상 작업이 끝나면 합성을 시작합니다.');
  const CONTENT = `GET /api/v1/contents/${CONTENT_ID}`;
  const answer = api.routes[CONTENT]!;
  api.routes[CONTENT] = () => failure(400, 'VALIDATION_FAILED');
  server.scenes = [madeScene(1, 'FAILED', 'WAITING_DEPENDENCY', 'BUDGET_EXHAUSTED')];
  await act(() => vi.advanceTimersByTimeAsync(5000));
  const notice = await screen.findByRole('alert');
  expect(notice.textContent).toMatch(/1차 확인의 내용을 다시 읽지 못했습니다. 아래는 앞에서 읽은 상태입니다/);
  api.routes[CONTENT] = answer;
  await user.click(screen.getByRole('button', { name: '다시 읽기' }));
  await waitFor(() => expect(screen.queryByRole('alert')).toBeNull());
  // 누른 버튼이 사라져도 초점은 진행에 남는다
  expect(document.activeElement?.contains(screen.getByRole('list', { name: '앱이 만드는 장면' }))).toBe(true);
  expect(document.activeElement).not.toBe(document.body);
  const asked = api.callsTo(REVIEW).length;
  await act(() => vi.advanceTimersByTimeAsync(5000));
  expect(api.callsTo(REVIEW).length).toBeGreaterThan(asked);
});

test('묻는 사이 승인을 보내기 시작하면 진행이 바뀌었어도 전체를 읽지 않는다', async () => {
  vi.useFakeTimers({ toFake: ['setInterval', 'clearInterval'] });
  const refresh = vi.fn();
  const scenes = (status: Status) => [madeScene(1, 'SUCCEEDED', status)];
  function Probe() {
    const [paused, setPaused] = useState(false);
    const { moved } = useLiveScenes(madeOf(scenes('RUNNING')), 1, paused, refresh);
    return <button onClick={() => setPaused(true)}>보내기{moved && ' 바뀜'}</button>;
  }
  let answer = () => {};
  const api = stubApi({
    'GET /api/v1/auth/session': () => reply(200, session()),
    [REVIEW]: () => new Promise((done) => (answer = () => done(reply(200, reviewOf({ currentProduction: currentOf(waiting, 'RENDER_READY', { scenes: scenes('FAILED') }) }))))),
  });
  const ask = async (press: boolean) => {
    const { user } = renderApp(<Probe />);
    const button = await screen.findByRole('button', { name: '보내기' });
    await act(() => vi.advanceTimersByTimeAsync(5000));
    if (press) await user.click(button);
    answer();
    await screen.findByRole('button', { name: '보내기 바뀜' });
    cleanup();
  };
  await ask(true);
  expect([api.callsTo(REVIEW).length, refresh.mock.calls.length]).toEqual([1, 0]);
  await ask(false);
  expect([api.callsTo(REVIEW).length, refresh.mock.calls.length]).toEqual([2, 1]);
});

test('앞 작업의 화면은 새 제작의 장면을 보이거나 묻지 않는다', async () => {
  vi.useFakeTimers({ toFake: ['setInterval', 'clearInterval'] });
  const { api } = openJob(jobOf('CANCELLED'), { latest: jobOf('WAITING_DEPENDENCY', null, { jobId: uuid(702) }), scenes: [madeScene(1, 'RUNNING', 'WAITING_DEPENDENCY')] });
  await screen.findByRole('link', { name: '새 합성 작업 보기' });
  await act(() => vi.advanceTimersByTimeAsync(10000));
  expect([screen.queryByText(/앱이 만드는 장면/), api.callsTo(REVIEW).length]).toEqual([null, 1]);
});

test('장면 작업의 화면은 이름을 보이고 1차 확인의 진행으로 잇는다', async () => {
  openJob(jobOf('FAILED', 'SCENE_GENERATION_FAILED', { type: 'SCENE_ASSET' }));
  await screen.findByRole('heading', { name: '장면 만들기' });
  screen.getByText('오류 · SCENE_GENERATION_FAILED');
  expect(screen.getByRole('link', { name: '1차 확인에서 장면의 진행 보기' }).getAttribute('href')).toBe(`/contents/first-review?id=${CONTENT_ID}#approval`);
});

test('합성 작업 화면에서 콘텐츠를 볼 수 없게 되면 진행을 그만 묻는다', async () => {
  vi.useFakeTimers({ toFake: ['setInterval', 'clearInterval'] });
  const { api } = openJob(waiting, { scenes: [madeScene(1, 'RUNNING', 'WAITING_DEPENDENCY')] });
  await screen.findByText('장면 1의 영상 작업이 끝나면 합성을 시작합니다.');
  api.routes[REVIEW] = () => failure(404, 'RESOURCE_NOT_FOUND');
  await act(() => vi.advanceTimersByTimeAsync(5000));
  await screen.findByText('1차 확인의 내용을 다시 읽지 못했습니다. 아래는 앞에서 읽은 상태입니다.');
  // 작업은 읽었다. 같은 안내를 겹쳐 하지 않는다
  expect(screen.queryByText(/작업의 지금 상태를 읽지 못했습니다/)).toBeNull();
  const asked = api.callsTo(REVIEW).length;
  await act(() => vi.advanceTimersByTimeAsync(15000));
  expect(api.callsTo(REVIEW)).toHaveLength(asked);
});
