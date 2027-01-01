import { focusManager } from '@tanstack/react-query';
import { act, cleanup, fireEvent, screen, waitFor, within } from '@testing-library/react';
import type { UserEvent } from '@testing-library/user-event';
import { afterEach, beforeEach, expect, test, vi } from 'vitest';
import type { ErrorCode } from '@/api/client';
import type { ContentState } from '@/api/contents';
import type { FirstApproval, FirstReview, ScriptDecision } from '@/api/first-review';
import type { Job } from '@/api/jobs';
import type { NarrationPlan } from '@/api/revisions';
import { FirstReviewView } from '@/jobs/first-review';
import type { MadeScene } from '@/jobs/first-review-data';
import { CONTENT_ID, revision, TOPIC_ID, withScript } from './content-helpers';
import { CHANNEL_ID, channel, failure, networkError, renderApp, reply, session, stubApi } from './helpers';

vi.mock('next/navigation', () => ({ usePathname: () => '/contents/first-review', useSearchParams: () => new URLSearchParams({ id: CONTENT_ID }) }));
const load = vi.fn();
beforeEach(() => vi.spyOn(HTMLMediaElement.prototype, 'load').mockImplementation(load));
afterEach(() => {
  cleanup();
  load.mockReset();
  vi.restoreAllMocks();
  focusManager.setFocused(undefined);
  vi.useRealTimers();
});

const uuid = (n: number) => `00000000-0000-4000-8000-${String(n).padStart(12, '0')}`;
const hash = (name: string) => name.repeat(64).slice(0, 64);
const { revisionId } = revision();
const CONTENT = `GET /api/v1/contents/${CONTENT_ID}`;
const REVIEW = `${CONTENT}/first-review`;
const REVISION = `${CONTENT}/revisions/3`;
const JOBS = `GET /api/v1/channels/${CHANNEL_ID}/jobs?contentId=${CONTENT_ID}`;
const PLAN = `GET /api/v1/revisions/${revisionId}/narration-plan`;
const DECISIONS = `GET /api/v1/revisions/${revisionId}/script-approvals`;
const APPROVE = `POST /api/v1/contents/${CONTENT_ID}/first-approvals`;
const LABEL = '1차 확인 승인하고 제작 시작';
const OFF = '이 환경은 지금 접수를 받지 않아 승인할 수 없습니다. 서버 관리자가 켠 뒤 다시 읽으세요.';
const ALL = { topic: true, script: true, production: true };
const bytes = (assetId: string) => `GET /api/v1/assets/${assetId}/content`;

const render = (n: number, status: Job['status'], values: Partial<Job> = {}): Job => ({
  jobId: uuid(700 + n), channelId: CHANNEL_ID, subjectType: 'REVISION', topicId: null, contentId: CONTENT_ID, revisionId, type: 'RENDER_FINAL', status,
  actions: { retry: { allowed: status === 'FAILED', reasonCode: null }, cancel: { allowed: false, reasonCode: null } }, attempts: [], dispatchGeneration: 1,
  lastErrorCode: null, nextRunAt: null, createdAt: '2026-12-01T00:00:00Z', updatedAt: '2026-12-01T00:00:00Z', ...values,
});

const decided = (n: number, decision: ScriptDecision['decision'], notes: string | null = null, subjectHash = hash('c')): ScriptDecision => (
  { approvalId: uuid(n), subjectId: revisionId, subjectVersion: 3, subjectHash, decision, decidedAt: '2026-12-01T03:00:00Z', notes });
const MOVING: Job['status'][] = ['WAITING_DEPENDENCY', 'READY', 'RUNNING', 'RETRY_WAIT'];
const keyOf = (init: RequestInit) => new Headers(init.headers).get('Idempotency-Key');

type Line = NarrationPlan['lines'][number];
/** 셋째 줄은 발음 사전이 읽는 문구를 바꿨다. */
const lineOf = (lineNo: number, sceneId: string, audio: number | null = 800 + lineNo): Line => ({
  lineNo, sceneId, displayText: `자막 줄 ${lineNo}`, narrationText: `자막 줄 ${lineNo}`, spokenText: lineNo === 3 ? '자막 줄 삼' : `자막 줄 ${lineNo}`,
  audio: audio === null ? null : { assetId: uuid(audio), durationMs: lineNo * 1100 },
});

/**
 * 접수를 서버처럼 한다. 제작은 그때의 근거 승인에 묶이고, 유효하고 진행 중이거나 완성됐으면 그 제작을 답한다. 접수가 꺼졌으면 새 작업이
 * 필요할 때만 거절한다. 같은 키에는 처음의 답을 다시 준다.
 */
function open(values: Partial<ReturnType<typeof start>> = {}) {
  const server = { ...start(), ...values };
  const current = (): FirstReview['currentProduction'] => {
    const { production, jobs: [job], state, made, approved, evidence } = server;
    if (!job) return null;
    const valid = production!.evidence === evidence.approvalId && Object.values(approved).every(Boolean);
    // 앱 음성만 바뀌면 앞의 제작은 유효한 채로 남는다
    return { productionId: uuid(600), productionNo: production!.no, valid, finished: made || state === 'REVIEW_REQUIRED', jobId: job.jobId, jobStatus: job.status, scenes: server.progress };
  };
  const review = () => {
    const target = (subjectId: string, subjectVersion: number, subjectHash: string, approved: boolean, n: number) => (
      { subjectId, subjectVersion, subjectHash, approvalId: approved ? uuid(300 + n) : null });
    const body: Record<string, unknown> = {
      topic: { ...target(TOPIC_ID, 1, server.topicHash, server.approved.topic, 1), title: server.title, brief: server.brief },
      evidence: { ...target(TOPIC_ID, server.round, hash(`${server.round}`), true, 2), approvalId: server.evidence.approvalId },
      script: target(revisionId, 3, server.scriptHash, server.approved.script, 3),
      production: target(revisionId, 3, hash(`d${server.clips.map((clip) => clip?.slice(-2)).join('')}${server.revoiced ? 'e' : ''}`), server.approved.production && !server.revoiced, 4),
      productionSettingsVersion: server.settings, voiceSource: server.voiceSource, captionPresetId: 'caption-bold-01',
      scenes: revision().scenes.map(({ sceneId, seq }, index) => {
        const assetId = server.clips[index]!;
        return { sceneId, sceneNo: seq, assetId, voiceChecked: assetId !== null, tool: assetId && 'GOOGLE_FLOW', visibleWatermark: assetId && index === server.watermark, ...(server.old ? {} : { willGenerate: assetId === null && server.generates }) };
      }),
      problems: server.problems, narrationTrackId: server.track, lastScriptDecisionId: server.lastDecision(), currentProduction: current(), acceptanceEnabled: server.enabled,
    };
    for (const name of server.strip) delete body[name];
    return reply(200, body);
  };
  const api = stubApi({
    'GET /api/v1/auth/session': () => reply(200, session({ admin: server.admin })),
    'GET /api/v1/channels': () => reply(200, { items: [{ ...channel('history'), channelId: CHANNEL_ID }], nextCursor: null }),
    [CONTENT]: () => reply(200, withScript(server.title, { state: server.state, archivedAt: server.archivedAt, ...(server.noScript && { currentRevision: null }) })),
    [REVIEW]: () => (server.refusal ? failure(409, server.refusal) : review()),
    [REVISION]: () => reply(200, { ...revision(), scriptSubjectHash: server.shownHash ?? server.scriptHash }),
    [DECISIONS]: () => reply(200, { items: server.decisions, effectiveApprovalId: null, reapproval: null }),
    [PLAN]: () => (server.planFail ? failure(500, 'INTERNAL_ERROR') : reply(200, {
      revisionId, approved: true, voiceSource: 'APP_SPEECH', voiceId: 'fake-ko', dictionaryVersion: 1, problems: [], trackId: server.planTrack ?? server.track, lines: server.lines })),
    [JOBS]: () => (server.jobsFail ? failure(500, 'INTERNAL_ERROR') : reply(200, { items: server.jobs, nextCursor: null })),
    [APPROVE]: (init) => server.answers.get(keyOf(init))?.() ?? (server.reject ? failure(...server.reject) : server.accept(init)),
  });
  for (const n of [1, 2, 3]) {
    api.routes[`GET /api/v1/jobs/${uuid(700 + n)}`] = () => {
      const job = server.jobs.find(({ jobId }) => jobId === uuid(700 + n));
      if (server.jobsFail) return failure(500, 'INTERNAL_ERROR');
      return job ? reply(200, job) : failure(404, 'RESOURCE_NOT_FOUND');
    };
  }
  server.production ??= { no: 1, evidence: server.evidence.approvalId };
  server.lastDecision = () => server.decisions[0]?.approvalId ?? (server.approved.script ? uuid(303) : null);
  server.accept = (init) => {
    const last = current();
    const { jobs, state } = server;
    const same = !!last?.valid && !server.revoiced;
    const reused = same && !last.finished;
    if (!same || state === 'ASSETS_PENDING' || server.remake || !(last.finished || MOVING.includes(last.jobStatus))) {
      if (!server.enabled) return failure(409, 'JOB_STATE_CONFLICT');
      // 보내지 않은 것은 비교하지 않는다. null 은 결정이 없는 것을 봤다는 뜻이다
      const { lastScriptDecisionId } = init ? JSON.parse(String(init.body)) as FirstApproval : {};
      if (!server.approved.script && lastScriptDecisionId !== undefined && lastScriptDecisionId !== server.lastDecision()) return failure(409, 'APPROVAL_STALE');
      if (!server.approved.script) server.decisions = [decided(303, 'APPROVE'), ...server.decisions];
      const cancelled = jobs.map((job) => (MOVING.includes(job.status) ? { ...job, status: 'CANCELLED' as const } : job));
      if (last && !reused) server.production = { no: last.productionNo + 1, evidence: server.evidence.approvalId };
      Object.assign(server, { approved: { ...ALL }, state: 'RENDER_READY', made: false, revoiced: false, remake: false,
        progress: server.next ?? server.progress, jobs: [render(jobs.length + 1, server.next ? 'WAITING_DEPENDENCY' : 'READY'), ...cancelled] });
    }
    const { finished } = current()!;
    const { jobId, status: jobStatus } = server.jobs[0]!;
    const answer = { productionId: uuid(600), productionNo: server.production!.no, finished, jobId, jobStatus };
    if (init) server.answers.set(keyOf(init), () => reply(202, answer));
    return reply(202, answer);
  };
  const app = renderApp(<FirstReviewView />);
  return {
    ...app, api, server,
    sent: () => api.callsTo(APPROVE).map(({ init }) => ({
      key: keyOf(init), csrf: new Headers(init.headers).get('X-CSRF-Token'), body: JSON.parse(String(init.body)) as FirstApproval,
    })),
  };
}
const start = () => ({
  title: '한글은 누가 만들었나', watermark: 0, state: 'AWAITING_SCRIPT_REVIEW' as ContentState, topicHash: hash('a'), round: 4, scriptHash: hash('c'), settings: 7,
  shownHash: null as string | null, voiceSource: 'SCENE_VIDEO' as FirstReview['voiceSource'],
  clips: [uuid(11), uuid(12)] as (string | null)[], approved: { topic: false, script: false, production: false }, problems: [] as FirstReview['problems'],
  strip: [] as string[], refusal: null as ErrorCode | null, noScript: false, jobs: [] as Job[], jobsFail: false,
  archivedAt: null as string | null, brief: '글자를 만든 사람과 까닭을 다룹니다.' as string | null, enabled: true,
  /** 완성본이 있는데 콘텐츠가 2차 확인 대기가 아니다. */
  made: false,
  /** 접수한 뒤 앱 음성이 바뀌었다. */
  revoiced: false, admin: true,
  /** 연결한 영상이 없는 장면을 앱이 만든다. old 면 그것을 알리지 않는 앞의 서버다. */
  generates: false, old: false,
  /** 지금 제작의 장면 작업. next 는 접수하면 기다릴 장면 작업이고, remake 면 멈춘 장면을 새로 만들 수 있다. */
  progress: [] as MadeScene[], next: null as MadeScene[] | null, remake: false,
  evidence: { approvalId: uuid(302) },
  /** 지금 승인으로 저장한 줄 계획과 그 줄. planTrack 은 줄 계획의 조회만 다르게 답할 때 쓴다. */
  track: null as string | null, planTrack: null as string | null, planFail: false, lines: [lineOf(1, 'scene-1'), lineOf(2, 'scene-1'), lineOf(3, 'scene-2')],
  /** 이 대본에 내린 결정. 최근 것부터다. */
  decisions: [] as ScriptDecision[], lastDecision: null as unknown as () => string | null,
  production: null as { no: number; evidence: string } | null, answers: new Map<string | null, () => Response>(),
  reject: null as [number, ErrorCode, { path: string; reason: string }[]?] | null, accept: null as unknown as (init?: RequestInit) => Response,
});
const reapprove = (server: View['server']) => Object.assign(server, { evidence: { approvalId: uuid(303) } });
type View = ReturnType<typeof open>;

const area = async () => within(await screen.findByRole('region', { name: /^(승인|접수된 제작)$/ }));
const status = async () => (await area()).getAllByRole('status')[0]!.textContent;
const opener = () => screen.findByRole('button', { name: LABEL });
const canApprove = () => screen.queryByRole('button', { name: LABEL }) !== null;
const group = () => screen.queryByRole('group', { name: `${LABEL} 확인` });
const submit = () => within(group()!).getByRole('button', { name: new RegExp(`^(${LABEL}|보내는 중)$`) });
async function approve(user: UserEvent) {
  if (!group()) await user.click(await opener());
  await user.click(submit());
}
const comeBack = () => act(async () => {
  focusManager.setFocused(false);
  focusManager.setFocused(true);
});
const ack = () => screen.getByRole<HTMLInputElement>('checkbox', { name: /^바뀐 내용을 모두 확인했습니다/ });
const video = (n: number) => screen.getByLabelText(`장면 ${n} 영상`);
const BODY = { topicHash: hash('a'), researchRevision: 4, evidenceHash: hash('4'), revisionNo: 3, scriptHash: hash('c'), productionHash: hash('d1112'), productionSettingsVersion: 7, lastScriptDecisionId: null };
/** 다음 응답을 붙잡아 둔다. 답은 놓아줄 때의 서버로 한다. */
function hold(api: View['api'], route: string) {
  const answer = api.routes[route]!;
  const waiting: (() => void)[] = [];
  api.routes[route] = (init) => new Promise((done) => waiting.push(() => void Promise.resolve(answer(init)).then(done, done)));
  return () => act(async () => {
    api.routes[route] = answer;
    waiting.forEach((finish) => finish());
  });
}

test('승인 전에 네 대상과 모든 장면을 보이고, 본 값을 그대로 보내 접수한다', async () => {
  const { user, sent, api } = open();
  await opener();
  const part = (name: string) => within(screen.getByRole('region', { name }));
  part('주제').getByText('한글은 누가 만들었나');
  part('주제').getByText('글자를 만든 사람과 까닭을 다룹니다.');
  part('근거').getByText('승인된 조사 회차 4번');
  part('근거').getByText('이미 승인됨');
  expect(part('근거').getByRole('link').getAttribute('href')).toBe(`/topics/research?id=${TOPIC_ID}&content=${CONTENT_ID}`);
  part('대본').getByText('버전 3');
  part('대본').getByText('이번에 함께 승인');
  part('대본').getByText('이 버전에는 아직 승인이나 반려가 없습니다.');
  for (const text of ['장면 영상에 든 목소리', 'caption-bold-01', '백성을 위해', '세종']) part('제작').getByText(text);
  part('제작').getByText(/지금의 제작 설정입니다. 승인하면 대본과 함께 고정됩니다/);
  expect([video(1), video(2)].map((media) => [media.getAttribute('src'), media.getAttribute('preload')]))
    .toEqual([11, 12].map((n) => [`/api/v1/assets/${uuid(n)}/content`, 'metadata']));
  expect(screen.getAllByRole('listitem').map((item) => item.querySelector('figcaption')?.textContent.trim()).filter(Boolean)).toEqual([
    '도구 Google Flow 보이는 워터마크 있음 목소리 확인함', '도구 Google Flow 보이는 워터마크 없음 목소리 확인함',
  ]);
  screen.getByText(/외부 공급사를 부르지 않습니다/);
  screen.getByText(BODY.productionHash);
  expect(screen.queryByRole('link', { name: /제작 계획 미리보기/ })).toBeNull();
  const button = await opener();
  expect(video(2).compareDocumentPosition(button) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy();

  await user.click(button);
  const confirm = within(group()!);
  confirm.getByText('주제, 대본, 제작');
  confirm.getByText(/대본에 제작 설정 버전 7번\(음성 방식 장면 영상에 든 목소리, 자막 모양 caption-bold-01\)이 고정됩니다/);
  expect(sent()).toHaveLength(0);
  await user.click(submit());
  await waitFor(async () => expect(await status()).toBe('제작 1번이 접수돼 있습니다.'));
  expect(sent()).toStrictEqual([{ key: expect.stringMatching(/^[0-9a-f]{32}$/), csrf: 'csrf-1', body: BODY }]);
  expect(canApprove()).toBe(false);
  const done = await screen.findByRole('region', { name: '접수된 제작' });
  within(done).getByText('합성 작업 · 실행 대기');
  expect(within(done).getByRole('link', { name: '합성 작업 보기' }).getAttribute('href')).toBe(`/jobs/view?id=${uuid(701)}`);
  // 내 승인으로 바뀐 것을 남의 변경으로 보이지 않는다
  expect(screen.queryByText(/바뀐 것/)).toBeNull();
  expect(document.activeElement).toBe(done);
  // 처음, 보내기 직전, 보낸 뒤
  expect(api.callsTo(REVIEW)).toHaveLength(3);
  screen.getByRole('region', { name: '접수된 제작' });
  // 결정이 없으면 이력도 읽지 않는다
  expect(api.callsTo(DECISIONS)).toHaveLength(0);
  // 지금 제작의 작업만 읽는다
  expect(api.callsTo(JOBS)).toHaveLength(0);
});

test('이미 승인한 대본이면 고정된 설정과 이미 승인된 것을 알리고, 제작 계획은 콘텐츠 화면으로 잇는다', async () => {
  const { user } = open({ state: 'ASSETS_PENDING', approved: { topic: true, script: true, production: false } });
  await user.click(await opener());
  const confirm = within(group()!);
  confirm.getByText('주제, 근거, 대본');
  confirm.getByText('제작');
  expect(confirm.queryByText(/고정됩니다/)).toBeNull();
  screen.getByText('대본을 승인할 때 고정한 제작 설정입니다.');
  expect(screen.getByRole('link', { name: /제작 계획 미리보기/ }).getAttribute('href')).toBe(`/contents/view?id=${CONTENT_ID}`);
});

test('두 번 눌러도 요청은 하나다', async () => {
  const { user, api, sent } = open();
  const release = hold(api, APPROVE);
  await user.click(await opener());
  const button = submit();
  act(() => {
    button.click();
    button.click();
  });
  await waitFor(() => expect(sent()).toHaveLength(1));
  await user.click(submit());
  await release();
  await waitFor(async () => expect(await status()).toMatch(/제작 1번이 접수돼 있습니다/));
  expect(sent()).toHaveLength(1);
});

test('응답을 기다리는 동안 창으로 돌아와도 다시 읽지 않아, 내 승인을 바뀐 내용으로 보이지 않는다', async () => {
  const { user, api, server } = open();
  await user.click(await opener());
  const release = hold(api, APPROVE);
  await user.click(submit());
  await waitFor(() => expect(api.callsTo(APPROVE)).toHaveLength(1));
  // 서버에는 저장됐지만 응답이 아직이다
  server.accept();
  const reads = api.callsTo(REVIEW).length;
  await comeBack();
  expect(api.callsTo(REVIEW)).toHaveLength(reads);
  expect(submit().textContent).toBe('보내는 중');
  expect(await status()).toBe('');
  await release();
  await waitFor(async () => expect(await status()).toBe('제작 1번이 접수돼 있습니다.'));
  expect(screen.queryByText(/바뀐 것/)).toBeNull();
});

test.each<[string, (server: View['server']) => void, string, Partial<FirstApproval>]>([
  ['제목', (server) => Object.assign(server, { title: '새 제목', topicHash: hash('b') }), '주제의 제목', { topicHash: hash('b') }],
  ['설명', (server) => Object.assign(server, { brief: '새 설명', topicHash: hash('b') }), '주제의 설명', { topicHash: hash('b') }],
  ['주제의 해시만', (server) => Object.assign(server, { topicHash: hash('b') }), '주제', { topicHash: hash('b') }],
  ['근거', (server) => Object.assign(server, { round: 5 }), '근거 회차', { researchRevision: 5, evidenceHash: hash('5') }],
  ['대본', (server) => Object.assign(server, { scriptHash: hash('e') }), '대본', { scriptHash: hash('e') }],
  ['설정', (server) => Object.assign(server, { settings: 8 }), '제작 설정', { productionSettingsVersion: 8 }],
  ['승인', (server) => Object.assign(server.approved, { topic: true }), '이미 승인된 대상', {}],
  ['워터마크', (server) => Object.assign(server, { watermark: 1 }), '장면 1의 도구, 워터마크나 목소리 확인, 장면 2의 도구, 워터마크나 목소리 확인', {}],
  ['상태', (server) => Object.assign(server, { state: 'ASSETS_PENDING' }), '콘텐츠의 상태', {}],
])('보내기 직전에 %s이 달라졌으면 보내지 않고, 확인했다고 표시한 뒤 새 값을 보낸다', async (_, change, name, values) => {
  const { user, server, sent } = open();
  await user.click(await opener());
  change(server);
  await user.click(submit());
  await waitFor(async () => expect(await status()).toBe(
    `확인하는 사이 내용이 바뀌어 승인을 보내지 않았습니다. 앞에서 본 것과 다릅니다. 바뀐 것: ${name}. 위의 새 내용을 확인하세요.`));
  expect(script().queryByText('바뀜') !== null).toBe(name === '대본');
  expect(sent()).toHaveLength(0);
  expect(canApprove()).toBe(false);
  expect(document.activeElement?.id).toBe('approval');
  await user.click(ack());
  // 저절로 열리지 않는다
  await opener();
  expect(group()).toBeNull();
  expect(await status()).toBe('');
  await approve(user);
  await waitFor(() => expect(sent().map(({ body }) => body)).toEqual([{ ...BODY, ...values }]));
});

test('주제의 설명은 줄바꿈을 살려 보이고, 바뀌면 그 자리에 표시하며, 없으면 적지 않았다고 한다', async () => {
  const { server, api } = open({ brief: '첫 줄\n<b>둘째 줄</b>' });
  // 제목은 콘텐츠의 것이 아니라 승인할 해시가 묶은 것을 보인다
  api.routes[CONTENT] = () => reply(200, withScript('앞에서 읽은 제목', { state: 'AWAITING_SCRIPT_REVIEW' }));
  await opener();
  const part = within(screen.getByRole('region', { name: '주제' }));
  part.getByText('한글은 누가 만들었나');
  // 글 그대로다. HTML 로 읽지 않는다
  const text = part.getByText((_, element) => element?.tagName === 'P' && element.textContent === '첫 줄\n<b>둘째 줄</b>');
  expect(text.className).toContain('whitespace-pre-wrap');
  Object.assign(server, { brief: null, topicHash: hash('b') });
  await comeBack();
  await part.findByText('적지 않았습니다.');
  expect(part.getByRole('heading', { name: '설명 바뀜' })).toBeTruthy();
  expect(part.getAllByText('바뀜')).toHaveLength(1);
});

test('창으로 돌아와 장면 영상이 바뀐 것을 알면 바뀐 영상을 재생해야 확인했다고 표시할 수 있다', async () => {
  const { user, server, sent } = open();
  await user.click(await opener());
  server.clips = [uuid(11), uuid(22)];
  await comeBack();
  await waitFor(async () => expect(await status()).toBe('앞에서 본 것과 다릅니다. 바뀐 것: 장면 2의 영상. 위의 새 내용을 확인하세요.'));
  expect(group()).toBeNull();
  expect(video(2).getAttribute('src')).toBe(`/api/v1/assets/${uuid(22)}/content`);
  within(video(2).closest('li')!).getByText('바뀜');
  expect(within(video(1).closest('li')!).queryByText('바뀜')).toBeNull();
  expect(ack().disabled).toBe(true);
  const why = document.getElementById(ack().getAttribute('aria-describedby')!)!;
  expect(within(why).getAllByRole('link').map((link) => link.getAttribute('href'))).toEqual(['#scene-2']);
  fireEvent.playing(video(1));
  expect(ack().disabled).toBe(true);
  fireEvent.playing(video(2));
  await user.click(ack());
  await approve(user);
  await waitFor(() => expect(sent().map(({ body }) => body)).toEqual([{ ...BODY, productionHash: hash('d1122') }]));
});

test('두 장면의 영상을 서로 바꾸면 앞에서 재생한 영상이라도 그 장면에서 다시 재생하게 한다', async () => {
  const { user, server } = open();
  await opener();
  fireEvent.playing(video(1));
  fireEvent.playing(video(2));
  server.clips.reverse();
  await comeBack();
  await waitFor(async () => expect(await status()).toMatch(/바뀐 것: 장면 1의 영상, 장면 2의 영상\./));
  expect(ack().disabled).toBe(true);
  fireEvent.playing(video(1));
  expect(ack().disabled).toBe(true);
  fireEvent.playing(video(2));
  await user.click(ack());
  await opener();
});

test('바꿨다가 되돌리면 다시 확인받지 않고, 크기만 달라도 알린다', async () => {
  const { server, api } = open();
  await opener();
  server.settings = 8;
  await comeBack();
  await screen.findByText(/바뀐 것: 제작 설정/);
  server.settings = 7;
  await comeBack();
  await opener();
  expect(await status()).toBe('');
  const answer = api.routes[REVIEW]!;
  api.routes[REVIEW] = async (init) => {
    const body = await (await answer(init)).json();
    return reply(200, { ...body, production: { ...body.production, subjectHash: hash('f') } });
  };
  await comeBack();
  await screen.findByText(/바뀐 것: 연결한 영상의 크기나 길이\./);
});

test('보내기 직전에 읽지 못하면 보내지 않고, 앞에서 읽은 내용이라고 알린다', async () => {
  const { user, api, sent } = open();
  await user.click(await opener());
  const answer = api.routes[REVIEW]!;
  api.routes[REVIEW] = networkError;
  await user.click(submit());
  await screen.findByText(/지금 상태를 읽지 못해 실행하지 않았습니다/);
  screen.getByText(/지금 상태를 다시 읽지 못했습니다. 이 화면은 앞에서 읽은 내용입니다/);
  expect(sent()).toHaveLength(0);
  api.routes[REVIEW] = answer;
  await user.click(screen.getByRole('button', { name: '다시 읽기' }));
  await waitFor(() => expect(screen.queryByText(/앞에서 읽은 내용입니다/)).toBeNull());
});

test('접수가 켜진 환경이 거절하면 제작을 멈춘 것이라 하고, 같은 내용은 같은 키로 다시 보낸다', async () => {
  const { user, server, sent } = open({ reject: [409, 'JOB_STATE_CONFLICT'] });
  await approve(user);
  const notice = await screen.findByText('관리자가 제작을 멈춰 두어 지금은 접수할 수 없습니다. 관리자가 제작을 다시 시작한 뒤 승인하세요.');
  screen.getByText('이번 승인으로 저장된 것은 없습니다.');
  expect(screen.queryByText(/바뀐 것/)).toBeNull();
  expect(group()).toBeNull();
  await waitFor(() => expect(document.activeElement?.id).toBe('approval'));
  server.reject = null;
  await approve(user);
  await waitFor(async () => expect(await status()).toBe('제작 1번이 접수돼 있습니다.'));
  expect(notice.isConnected).toBe(false);
  const keys = sent().map(({ key }) => key);
  expect(keys).toHaveLength(2);
  expect(keys[0]).toBe(keys[1]);
});

test('접수를 켜지 않은 환경이면 누르기 전에 알리고 승인을 열지 않으며, 켜진 뒤 다시 읽으면 풀린다', async () => {
  const { user, server, sent } = open({ enabled: false });
  // 바뀌면 낭독되는 자리에 둔다
  expect(await status()).toBe(OFF);
  screen.getByText(/^지금은 승인할 수 없습니다/);
  expect([canApprove(), group(), sent().length]).toEqual([false, null, 0]);
  expect(document.body.textContent).not.toMatch(/FIRST_REVIEW_ACCEPT/);
  server.enabled = true;
  await user.click(screen.getByRole('button', { name: '다시 읽기' }));
  await opener();
  // 접수를 받는지는 사람이 확인할 내용이 아니다
  expect(await status()).toBe('');
  await approve(user);
  await waitFor(() => expect(sent().map(({ body }) => body)).toEqual([BODY]));
});

test('보내기 직전에 접수가 꺼졌으면 보내지 않는다', async () => {
  const { user, server, sent } = open();
  await user.click(await opener());
  server.enabled = false;
  await user.click(submit());
  await waitFor(async () => expect(await status()).toBe(`확인하는 사이 승인할 수 없게 되어 보내지 않았습니다.${OFF}`));
  expect([canApprove(), sent().length]).toEqual([false, 0]);
  server.enabled = true;
  await user.click(screen.getByRole('button', { name: '다시 읽기' }));
  await opener();
  // 막혔다가 풀려도 확인 단계가 저절로 열리지 않는다
  expect([group(), await status()]).toEqual([null, '']);
});

test('보낸 사이 접수가 꺼져 거절되면 다시 읽기 전에는 까닭을 정하지 않고, 읽은 뒤에는 꺼진 것만 알린다', async () => {
  const { user, server, api } = open();
  await user.click(await opener());
  const answer = api.routes[APPROVE]!;
  let read = async () => {};
  api.routes[APPROVE] = (init) => {
    server.enabled = false;
    read = hold(api, REVIEW);
    return answer(init);
  };
  await user.click(submit());
  await screen.findByText('제작을 멈췄거나 접수가 꺼져 지금은 접수할 수 없습니다. 지금 상태를 다시 읽고 있습니다.');
  expect(screen.queryByText(/관리자가 제작을 멈춰/)).toBeNull();
  await read();
  await waitFor(async () => expect(await status()).toBe(OFF));
  screen.getByText('이번 승인으로 저장된 것은 없습니다.');
  expect([screen.queryByText(/제작을 멈/), screen.getAllByText(/접수를 받지 않아|접수가 꺼/).length]).toEqual([null, 1]);
  server.enabled = true;
  await user.click(screen.getByRole('button', { name: '다시 읽기' }));
  await opener();
  expect(screen.queryByText(/제작을 멈|저장된 것은 없습니다/)).toBeNull();
});

test('제작을 멈춰 거절된 뒤 접수가 꺼지면 꺼진 것만 알리고, 다시 켜져도 지난 거절을 되살리지 않는다', async () => {
  const { user, server } = open({ reject: [409, 'JOB_STATE_CONFLICT'] });
  await approve(user);
  await screen.findByText(/^관리자가 제작을 멈춰 두어/);
  server.enabled = false;
  await comeBack();
  await waitFor(async () => expect(await status()).toBe(OFF));
  expect(screen.queryByText(/제작을 멈|저장된 것은 없습니다/)).toBeNull();
  server.enabled = true;
  await comeBack();
  await opener();
  expect(screen.queryByText(/제작을 멈|저장된 것은 없습니다/)).toBeNull();
});

test.each<[string, () => Response, string]>([
  ['읽지 못했다', () => failure(400, 'VALIDATION_FAILED'), '지금 상태는 읽지 못했습니다. 다시 읽은 뒤 확인하세요.'],
  ['확인할 대상을 받지 못했다', () => failure(409, 'APPROVAL_STALE'), '다시 읽은 내용을 확인하세요.'],
])('접수할 수 없다고 거절된 뒤 접수를 받는지 모르면 제작을 멈췄다고 정하지 않는다: %s', async (_, answer, next) => {
  const { user, api } = open();
  await user.click(await opener());
  api.routes[APPROVE] = () => {
    api.routes[REVIEW] = answer;
    return failure(409, 'JOB_STATE_CONFLICT');
  };
  await user.click(submit());
  await screen.findByText(`제작을 멈췄거나 접수가 꺼져 지금은 접수할 수 없습니다. ${next}`);
  expect(screen.queryByText(/관리자가 제작을 멈춰/)).toBeNull();
});

test('접수가 꺼진 채 다시 읽으면 읽는 중인 것을 같은 자리에 알리고 한 번만 읽는다', async () => {
  const { user, api } = open({ enabled: false });
  await waitFor(async () => expect(await status()).toBe(OFF));
  const release = hold(api, REVIEW);
  const button = screen.getByRole('button', { name: '다시 읽기' });
  await user.click(button);
  expect(await status()).toBe('지금 상태를 다시 읽고 있습니다.');
  await user.click(button);
  expect([api.callsTo(REVIEW).length, document.activeElement]).toEqual([2, button]);
  await release();
  await waitFor(async () => expect(await status()).toBe(OFF));
  expect(document.activeElement).toBe(button);
});

test.each(['TIMELINE_REJECTED', 'RENDER_INPUT_REJECTED', 'RENDER_INPUT_CORRUPTED', 'RENDER_TIMEOUT', 'APPROVAL_STALE'])(
  '작업이 멈춘 채 접수가 꺼졌으면 한 번만 알리고 다시 접수하라고 하지 않는다: %s', async (lastErrorCode) => {
    open({ ...FAILED, jobs: [render(1, 'FAILED', { lastErrorCode })], enabled: false });
    await screen.findByText('합성 작업 · 실패');
    const { textContent } = await screen.findByRole('region', { name: '승인' });
    expect(textContent!.match(/접수를 받지 않아/g)).toHaveLength(1);
    expect(textContent).not.toMatch(/다시 접수|false/);
  });

test('거절된 뒤 내용이 또 바뀌면 앞의 거절 이유를 남기지 않는다', async () => {
  const { user, server } = open({ reject: [409, 'JOB_STATE_CONFLICT'] });
  await approve(user);
  await screen.findByText('이번 승인으로 저장된 것은 없습니다.');
  await waitFor(() => opener());
  server.settings = 8;
  await comeBack();
  await screen.findByText(/바뀐 것: 제작 설정/);
  expect(screen.queryByText('이번 승인으로 저장된 것은 없습니다.')).toBeNull();
});

test('보낸 사이 바뀌어 거절되면 저장된 것이 없다고 하고 달라진 것을 확인받는다', async () => {
  const { user, server, api, sent } = open();
  await user.click(await opener());
  const stale = () => {
    server.round = 5;
    return failure(409, 'APPROVAL_STALE');
  };
  api.routes[APPROVE] = stale;
  await user.click(submit());
  await screen.findByText(/확인한 뒤 내용이 바뀌었거나, 보지 못한 대본 결정이 생겼거나, 유효한 근거 승인이 없습니다. 다시 읽은 내용을 확인하세요/);
  screen.getByText('이번 승인으로 저장된 것은 없습니다.');
  expect(await status()).toMatch(/^앞에서 본 것과 다릅니다. 바뀐 것: 근거 회차/);
  await user.click(ack());
  expect(screen.queryByText('이번 승인으로 저장된 것은 없습니다.')).toBeNull();
  api.routes[APPROVE] = () => server.accept();
  await approve(user);
  await waitFor(async () => expect(await status()).toBe('제작 1번이 접수돼 있습니다.'));
  const [first, second] = sent();
  expect(second!.body.researchRevision).toBe(5);
  expect(second!.key).not.toBe(first!.key);
});

test('거절된 뒤 다시 읽지 못했으면 다시 읽은 내용이라 하지 않는다', async () => {
  const { user, api } = open();
  await user.click(await opener());
  api.routes[APPROVE] = () => {
    api.routes[REVIEW] = () => failure(400, 'VALIDATION_FAILED');
    return failure(409, 'APPROVAL_STALE');
  };
  await user.click(submit());
  await screen.findByText(/지금 상태는 읽지 못했습니다. 다시 읽은 뒤 확인하세요/);
  expect(screen.queryByText(/다시 읽은 내용을 확인하세요/)).toBeNull();
});

test('422 는 장면별로 이유를 보인다', async () => {
  const problem = { sceneNo: 2, reason: '영상이 1000ms로 장면 6000ms보다 짧습니다' };
  const { user, server, api } = open();
  await user.click(await opener());
  api.routes[APPROVE] = () => failure(422, 'UNPROCESSABLE_REQUEST', [{ path: '/scenes/2', reason: problem.reason }, { path: 'contentId', reason: '전체 이유' }]);
  await user.click(submit());
  const items = within(await screen.findByText(/이대로는 완성본을 만들 수 없습니다/).then((text) => text.parentElement!)).getAllByRole('listitem');
  expect(items.map(({ textContent }) => textContent)).toEqual([`장면 2 · ${problem.reason}`, '제작 전체 · 전체 이유']);
  server.problems = [problem];
  await approve(user);
  // 보내기 직전에 알면 보내지 않는다
  await screen.findByText(/바뀐 것: 승인할 수 없는 이유/);
  expect(api.callsTo(APPROVE)).toHaveLength(1);
});

test('403 이면 필요한 역할과 저장된 것이 없음을 알리고 승인을 감춘다', async () => {
  const { user } = open({ reject: [403, 'CHANNEL_ACCESS_DENIED'] });
  await approve(user);
  await screen.findByText(/근거와 대본을 모두 승인할 수 있는 REVIEWER 이상만 접수할 수 있습니다/);
  screen.getByText('이번 승인으로 저장된 것은 없습니다.');
  expect(canApprove()).toBe(false);
});

const REPLAYED = ' 앞에서 보낸 승인의 결과일 수 있으니 지금 상태는 합성 작업에서 확인하세요.';
const FAILED = { jobs: [render(1, 'FAILED')], state: 'RENDERING' as const, approved: ALL };
const LOST = '응답을 받지 못했습니다. 다시 읽어 보니 새로 접수된 제작은 아직 보이지 않습니다.';
test.each<[string, Partial<View['server']>, string]>([
  // 작업이 하나도 없으면 앞의 요청은 접수되지 않았다
  ['작업이 없으면', {}, ''],
  ['앞의 작업만 있으면', FAILED, REPLAYED],
])('응답을 잃으면 저절로 다시 보내지 않고 같은 키로 사람이 다시 보낸다: %s', async (_, values, replayed) => {
  const { user, api, sent } = open(values);
  await user.click(await opener());
  const answer = api.routes[APPROVE]!;
  api.routes[APPROVE] = networkError;
  await user.click(submit());
  await waitFor(async () => expect(await status()).toBe(LOST));
  screen.getByText(/자동으로 다시 보내지 않습니다. 같은 내용으로 다시 누르면 같은 요청으로 보내/);
  await comeBack();
  expect(sent()).toHaveLength(1);
  api.routes[APPROVE] = answer;
  await approve(user);
  await waitFor(async () => expect(await status()).toBe(`제작 1번이 접수돼 있습니다.${replayed}`));
  const [first, second] = sent();
  expect(second).toEqual(first);
});

test('접수된 것을 모르고 같은 키로 다시 보내 앞의 답을 받으면, 그럴 수 있다고 하고 작업에서 확인하게 한다', async () => {
  const { user, api, server } = open(FAILED);
  await user.click(await opener());
  const answer = api.routes[APPROVE]!;
  api.routes[APPROVE] = networkError;
  await user.click(submit());
  await waitFor(async () => expect(await status()).toBe(LOST));
  // 앞의 요청이 늦게 접수됐고, 그 작업은 이미 실패했다. 다시 보내기 직전에도 보이지 않았다
  api.routes[APPROVE] = (init) => {
    server.accept(init);
    Object.assign(server, { state: 'RENDERING', jobs: [render(2, 'FAILED')] });
    api.routes[APPROVE] = answer;
    return answer(init);
  };
  await approve(user);
  await waitFor(async () => expect(await status()).toBe(`제작 1번이 접수돼 있습니다.${REPLAYED}`));
  expect((await area()).getByRole('link', { name: '합성 작업 보기' }).getAttribute('href')).toBe(`/jobs/view?id=${uuid(702)}`);
  // 그 뒤에 만든 다른 작업이 보여도 방금 누른 결과라 지우지 않는다
  server.jobs = [render(3, 'FAILED'), ...server.jobs];
  await comeBack();
  await waitFor(async () => expect((await area()).getByRole('link', { name: '합성 작업 보기' }).getAttribute('href')).toBe(`/jobs/view?id=${uuid(703)}`));
  expect(await status()).toBe(`제작 1번이 접수돼 있습니다.${REPLAYED}`);
  // 답은 받았으니 다음은 새 요청이고, 실패한 작업 대신 새 작업이 생긴다
  await approve(user);
  await waitFor(async () => expect(await status()).toBe('제작 1번이 접수돼 있습니다.'));
  expect(server.jobs).toHaveLength(3);
});

test('응답을 잃은 뒤 앞의 작업이 다시 진행되면 접수된 제작이 보이지 않는다고 하지 않는다', async () => {
  const { user, api, server } = open(FAILED);
  await user.click(await opener());
  api.routes[APPROVE] = () => {
    server.jobs = [render(1, 'RUNNING')];
    return networkError();
  };
  await user.click(submit());
  await screen.findByRole('region', { name: '접수된 제작' });
  expect(await status()).toMatch(/앞에서 접수한 제작이 진행 중이거나 완성돼 있습니다. 보낸 승인이 접수됐는지는 알 수 없습니다/);
});

test('응답을 잃은 뒤 새 작업이 보이면 같은 요청으로 보낸다는 안내를 닫고, 다음에는 새 키로 보낸다', async () => {
  const { user, api, server, sent } = open(FAILED);
  await user.click(await opener());
  const answer = api.routes[APPROVE]!;
  api.routes[APPROVE] = networkError;
  await user.click(submit());
  await screen.findByText(/같은 요청으로 보내/);
  expect(group()).not.toBeNull();
  server.jobs = [render(2, 'FAILED'), ...server.jobs];
  await comeBack();
  await waitFor(async () => expect(await status()).toMatch(/새로 접수된 제작이 있습니다/));
  expect([group(), screen.queryByText(/같은 요청으로 보내/)]).toEqual([null, null]);
  api.routes[APPROVE] = answer;
  await approve(user);
  await waitFor(async () => expect(await status()).toBe('제작 1번이 접수돼 있습니다.'));
  expect(new Set(sent().map(({ key }) => key)).size).toBe(2);
});

test('다시 보내기 직전에 새 작업을 알게 되면 보내지 않는다', async () => {
  const { user, api, server, sent } = open(FAILED);
  await user.click(await opener());
  api.routes[APPROVE] = networkError;
  await user.click(submit());
  await waitFor(async () => expect(await status()).toBe(LOST));
  server.jobs = [render(2, 'FAILED'), ...server.jobs];
  await user.click(submit());
  await waitFor(async () => expect(await status()).toMatch(/확인하는 사이 접수된 제작이 생겨 승인을 보내지 않았습니다/));
  expect(sent()).toHaveLength(1);
});

test('작업을 읽지 못해도 새로 접수된 제작이 있는지는 안다', async () => {
  const { user, api, server } = open({ ...FAILED, jobsFail: true });
  await user.click(await opener());
  screen.getByText('합성 작업을 읽지 못해 합성의 상태나 멈춘 이유를 보일 수 없습니다.');
  api.routes[APPROVE] = networkError;
  await user.click(submit());
  await waitFor(async () => expect(await status()).toBe(LOST));
  server.accept();
  await comeBack();
  await waitFor(async () => expect(await status()).toMatch(/새로 접수된 제작이 있습니다/));
  await screen.findByRole('region', { name: '접수된 제작' });
  expect(screen.queryByText(/저절로 보입니다/)).toBeNull();
});

test.each<[number, ErrorCode]>([[409, 'JOB_STATE_CONFLICT'], [422, 'UNPROCESSABLE_REQUEST'], [403, 'CHANNEL_ACCESS_DENIED']])(
  '응답을 잃고 바뀐 내용으로 보낸 것이 %d 로 거절되면 앞의 요청은 여전히 모른다고 한다', async (code, reason) => {
    const { user, api, server, sent } = open();
    await user.click(await opener());
    api.routes[APPROVE] = networkError;
    await user.click(submit());
    await waitFor(async () => expect(await status()).toBe(LOST));
    server.settings = 8;
    await comeBack();
    await user.click(await screen.findByRole('checkbox', { name: /^바뀐 내용을/ }));
    api.routes[APPROVE] = () => failure(code, reason);
    await approve(user);
    await screen.findByText('이번 승인으로 저장된 것은 없습니다.');
    await waitFor(async () => expect(await status()).toBe(LOST));
    expect(new Set(sent().map(({ key }) => key)).size).toBe(2);
  });

test('응답을 잃었지만 새 작업이 보이면 누구의 것인지 모른다고 하고, 그 작업이 실패한 뒤에는 새 키를 쓴다', async () => {
  const { user, api, server, sent } = open({ approved: ALL, state: 'ASSETS_PENDING' });
  await user.click(await opener());
  const answer = api.routes[APPROVE]!;
  api.routes[APPROVE] = (init) => {
    server.accept(init);
    return networkError();
  };
  await user.click(submit());
  await waitFor(async () => expect(await status()).toMatch(/새로 접수된 제작이 있습니다. 보낸 승인으로 접수됐는지, 다른 사람이 접수했는지는 알 수 없습니다/));
  await screen.findByRole('region', { name: '접수된 제작' });
  expect(canApprove()).toBe(false);
  expect(screen.queryByText(/바뀐 것/)).toBeNull();
  server.jobs = [render(1, 'FAILED')];
  api.routes[APPROVE] = answer;
  await comeBack();
  await approve(user);
  await waitFor(() => expect(sent()).toHaveLength(2));
  const [first, second] = sent();
  expect(second!.body).toEqual(first!.body);
  expect(second!.key).not.toBe(first!.key);
});

test('응답을 잃은 뒤 같은 요청이 거절되면 앞의 것도 접수되지 않았으니 잃은 응답을 더 말하지 않는다', async () => {
  const { user, api, sent } = open(FAILED);
  await user.click(await opener());
  const answer = api.routes[APPROVE]!;
  api.routes[APPROVE] = networkError;
  await user.click(submit());
  await waitFor(async () => expect(await status()).toMatch(/새로 접수된 제작은 아직 보이지 않습니다/));
  api.routes[APPROVE] = () => failure(409, 'JOB_STATE_CONFLICT');
  await approve(user);
  await screen.findByText('이번 승인으로 저장된 것은 없습니다.');
  expect(await status()).toBe('');
  api.routes[APPROVE] = answer;
  await approve(user);
  await waitFor(async () => expect(await status()).toBe('제작 1번이 접수돼 있습니다.'));
  expect(new Set(sent().map(({ key }) => key)).size).toBe(1);
});

test('같은 번호로 다른 내용을 보낸 기록이 있으면 다음에는 새 키로 보낸다', async () => {
  const { user, server, sent } = open({ reject: [409, 'IDEMPOTENCY_CONFLICT'] });
  await approve(user);
  await screen.findByText(/다시 확인하고 누르면 새 요청으로 보냅니다/);
  server.reject = null;
  await approve(user);
  await waitFor(() => expect(new Set(sent().map(({ key }) => key)).size).toBe(2));
});

test('화면은 보이는데 접수 경로만 없으면 저장된 것이 없다고 알린다', async () => {
  const { user } = open({ reject: [404, 'RESOURCE_NOT_FOUND'] });
  await approve(user);
  await screen.findByText(/^이번 요청으로 저장된 것은 없습니다. 이 화면이 그대로 보이면 서버를 새 버전으로 바꾸는 중일 수 있습니다/);
});

test('응답을 잃고 1차 확인과 작업을 모두 읽지 못하면 모른다고 적는다', async () => {
  const { user, api, server } = open();
  await user.click(await opener());
  api.routes[APPROVE] = () => {
    Object.assign(server, { refusal: 'APPROVAL_STALE', jobsFail: true });
    return networkError();
  };
  await user.click(submit());
  await waitFor(async () => expect(await status()).toBe('응답을 받지 못했고 합성 작업도 읽지 못해, 접수됐는지 알 수 없습니다.'));
});

test.each<[string, Partial<View['server']>, string | null]>([
  // 접수하면서 생긴 대본 승인이 마지막 결정이 된다
  ['대본도 함께 승인했다', {}, null], ['대본은 이미 승인돼 있었다', { approved: ALL, state: 'ASSETS_PENDING' }, uuid(303)],
])('접수한 작업이 실패하면 남의 변경이라 하지 않고 새 작업이 생긴다고 알리며, 새 키로 보낸다: %s', async (_, values, lastScriptDecisionId) => {
  const { user, server, sent } = open(values);
  await approve(user);
  await screen.findByRole('region', { name: '접수된 제작' });
  Object.assign(server, { state: 'RENDERING', jobs: [render(1, 'FAILED')] });
  await comeBack();
  await screen.findByText('합성 작업 · 실패');
  screen.getByText('다시 접수하면 새 작업이 생깁니다.');
  expect(screen.queryByText(/바뀐 것/)).toBeNull();
  await user.click(await opener());
  within(group()!).getByText('없음');
  await user.click(submit());
  await waitFor(() => expect(server.jobs.map(({ jobId }) => jobId)).toEqual([uuid(702), uuid(701)]));
  const [first, second] = sent();
  expect([first!.body, second!.body]).toEqual([{ ...BODY, lastScriptDecisionId }, { ...BODY, lastScriptDecisionId: uuid(303) }]);
  expect(second!.key).not.toBe(first!.key);
});

test('접수한 뒤 다른 사람이 새 제작을 만들면 앞의 결과를 지운다', async () => {
  const { user, server } = open();
  await approve(user);
  await waitFor(async () => expect(await status()).toBe('제작 1번이 접수돼 있습니다.'));
  server.jobs = [render(2, 'RUNNING'), ...server.jobs];
  await comeBack();
  await waitFor(async () => expect(await status()).toBe(''));
  await screen.findByRole('region', { name: '접수된 제작' });
});

test('접수한 뒤 작업을 읽지 못해도 내 승인을 남의 변경으로 보이지 않는다', async () => {
  const { user, server, api } = open();
  await user.click(await opener());
  const answer = api.routes[APPROVE]!;
  api.routes[APPROVE] = (init) => {
    server.jobsFail = true;
    return answer(init);
  };
  await user.click(submit());
  await waitFor(async () => expect(await status()).toBe('제작 1번이 접수돼 있습니다.'));
  await comeBack();
  expect(await status()).toBe('제작 1번이 접수돼 있습니다.');
  screen.getByText(/^합성 작업을 읽지 못해/);
});

test.each<[string, boolean, RegExp]>([['끝나기 전에는', false, /지금 상태를 다시 읽고 있습니다/], ['실패하면', true, /지금 상태는 읽지 못했습니다/]])(
  '접수한 뒤 다시 읽기가 %s 승인 버튼을 두지 않는다', async (_, fails, text) => {
    const { user, api } = open();
    await user.click(await opener());
    const answer = api.routes[APPROVE]!;
    api.routes[APPROVE] = (init) => {
      api.routes[REVIEW] = fails ? () => failure(400, 'VALIDATION_FAILED') : () => new Promise(() => undefined);
      return answer(init);
    };
    await user.click(submit());
    await waitFor(async () => expect(await status()).toMatch(text));
    expect([canApprove(), group()]).toEqual([false, null]);
  });

test('접수한 뒤 작업을 읽지 못해도 다음에 보내는 것은 새 키다', async () => {
  const { user, server, sent } = open();
  await approve(user);
  await screen.findByRole('region', { name: '접수된 제작' });
  Object.assign(server, { state: 'RENDERING', jobs: [render(1, 'FAILED')], jobsFail: true });
  await comeBack();
  await user.click(await screen.findByRole('button', { name: LABEL }, { timeout: 3000 }));
  await user.click(submit());
  await waitFor(() => expect(new Set(sent().map(({ key }) => key)).size).toBe(2));
});

test('완성본이 이미 있다는 답이면 작업의 상태로 진행을 말하지 않는다', async () => {
  const { user, server, api } = open();
  await user.click(await opener());
  api.routes[APPROVE] = () => {
    server.accept();
    Object.assign(server, { state: 'REVIEW_REQUIRED', jobs: [render(1, 'FAILED')] });
    return reply(202, { productionId: uuid(600), productionNo: 3, finished: true, jobId: uuid(701), jobStatus: 'FAILED' });
  };
  await user.click(submit());
  await waitFor(async () => expect(await status()).toBe('제작 3번의 완성본이 이미 있어 새로 만들지 않았습니다.'));
  const done = within(await screen.findByRole('region', { name: '접수된 제작' }));
  done.getByText(/완성본이 있고 2차 확인을 기다립니다/);
  expect(done.queryByText(/실패/)).toBeNull();
});

const RUNNING = { ...FAILED, jobs: [render(1, 'RUNNING')] };
const DONE = { state: 'REVIEW_REQUIRED' as const, approved: ALL, jobs: [render(1, 'SUCCEEDED')] };
test.each<[string, Partial<View['server']>, boolean]>([
  ...MOVING.map((state): [string, Partial<View['server']>, boolean] => [state, { ...RUNNING, jobs: [render(1, state)] }, true]),
  ['완성본이 있다', DONE, true],
  ['완성본이 있지만 주제가 바뀌었다', { ...DONE, approved: { ...ALL, topic: false } }, false],
  ['영상이 바뀌어 파일 준비로 돌아갔다', { ...RUNNING, state: 'ASSETS_PENDING' }, false],
  ['작업이 실패로 남았지만 완성본이 있다', { ...DONE, jobs: [render(1, 'FAILED')] }, true],
  ['콘텐츠의 상태는 아직이지만 완성본이 있다', { ...FAILED, made: true }, true],
  ['완성본이 있지만 파일 준비로 돌아갔다', { ...DONE, state: 'ASSETS_PENDING', made: true }, false],
  ['접수가 꺼졌지만 만드는 중이다', { ...RUNNING, enabled: false }, true],
  ['접수가 꺼졌지만 완성본이 있다', { ...DONE, enabled: false }, true],
  ['취소됐다', { ...RUNNING, jobs: [render(2, 'CANCELLED'), render(1, 'RUNNING')] }, false],
  ['차단됐다', { ...RUNNING, jobs: [render(1, 'BLOCKED')] }, false],
])('이미 접수된 것인지 가른다: %s', async (_, values, accepted) => {
  open(values);
  await area();
  await waitFor(() => expect(canApprove()).toBe(!accepted));
  expect(screen.queryByRole('region', { name: '접수된 제작' }) !== null).toBe(accepted);
  // 새 작업이 필요 없으면 접수를 받는지는 상관없다
  expect(screen.queryByText(/접수를 받지 않아/)).toBeNull();
});

test('1차 확인을 읽을 수 없으면 목록에서 합성 작업을 찾아 보이고, 제작이 유효한지는 단정하지 않는다', async () => {
  const { api } = open({ ...RUNNING, refusal: 'APPROVAL_STALE' });
  api.routes[JOBS] = () => reply(200, { items: [render(2, 'RUNNING', { type: 'NARRATION_LINE' })], nextCursor: 'c 2' });
  api.routes[`${JOBS}&cursor=c+2`] = () => reply(200, { items: [render(1, 'RUNNING')], nextCursor: null });
  await screen.findByText('합성 작업 · 실행 중');
  const here = await area();
  expect(here.getByRole('link', { name: '합성 작업 보기' }).getAttribute('href')).toBe(`/jobs/view?id=${uuid(701)}`);
  here.getByText(/지금 내용으로 접수한 것인지 확인하지 못했습니다.*근거부터 다시 승인하세요/);
  expect(screen.queryByText(/이미 접수된|접수된 제작|쓸 수 없습니다|다시 접수하면/)).toBeNull();
  expect(canApprove()).toBe(false);
});

test.each<[string, Partial<View['server']>]>([['만드는 중', RUNNING], ['완성된 뒤', DONE]])(
  '%s 근거를 다시 승인하면 앞의 제작은 쓸 수 없다고 알리고 새로 접수받는다', async (_, values) => {
    const { user, server } = open(values);
    await screen.findByRole('region', { name: '접수된 제작' });
    reapprove(server);
    await comeBack();
    await screen.findByText('접수한 뒤 내용이나 승인이 바뀌어 앞의 제작은 쓸 수 없습니다.');
    expect(await status()).toBe('');
    await user.click(await opener());
    screen.getByText('다시 접수하면 새 작업이 생깁니다.');
    within(group()!).getByText('없음');
    within(group()!).getByText('끝나지 않은 앞의 작업이 있으면 취소되고 새 합성 작업이 생깁니다.');
    await user.click(submit());
    await waitFor(async () => expect(await status()).toBe('제작 2번이 접수돼 있습니다.'));
    await screen.findByRole('region', { name: '접수된 제작' });
  });

test('완성본이 있는 제작이 유효해도 파일 준비로 돌아왔으면 쓰지 않는다고 알리고, 제작을 다시 승인해 새로 만든다', async () => {
  const { user, server } = open({ ...DONE, state: 'ASSETS_PENDING', made: true });
  await screen.findByText(/콘텐츠가 ‘파일 준비 중’으로 돌아와 앞의 제작을 잇지 않습니다/);
  screen.getByText('이미 만든 완성본은 지금 승인에 쓰지 않습니다.');
  expect(screen.queryByText(/2차 확인을 기다립니다/)).toBeNull();
  await user.click(await opener());
  within(group()!).getByText('제작을 다시 승인하고 완성본을 새로 만듭니다');
  within(group()!).getByText('주제, 근거, 대본, 제작');
  await user.click(submit());
  await waitFor(async () => expect(await status()).toBe('제작 2번이 접수돼 있습니다.'));
  expect(server.jobs).toHaveLength(2);
});

test.each<[string, Partial<View['server']>, RegExp[], RegExp[]]>([
  ['처음 접수한다', {}, [/^주제, 대본, 제작$/], [/새 합성 작업이/]],
  ['파일 준비로 돌아갔지만 완성본은 없다', { ...RUNNING, state: 'ASSETS_PENDING' }, [/^끝나지 않은 앞의 작업이 있으면 취소되고/, /^없음$/], []],
  ['실패한 작업이 있다', FAILED, [/^끝나지 않은 앞의 작업이 있으면 취소되고/, /^없음$/], []],
])('접수하면 생기는 일을 확인 상자에 적는다: %s', async (_, values, shown, hidden) => {
  const { user } = open(values);
  await user.click(await opener());
  const confirm = within(group()!);
  shown.forEach((text) => confirm.getByText(text));
  hidden.forEach((text) => expect(confirm.queryByText(text)).toBeNull());
});

test('접수된 뒤 승인할 수 없는 이유가 생기면 접수된 것으로 보지 않고, 이유와 진행 중인 작업을 함께 보인다', async () => {
  const { server } = open(RUNNING);
  await screen.findByRole('region', { name: '접수된 제작' });
  server.problems = [{ sceneNo: null, reason: '보류하거나 반려한 주제입니다' }];
  await comeBack();
  await screen.findByText('보류하거나 반려한 주제입니다');
  const here = await area();
  here.getByText('합성 작업 · 실행 중');
  here.getByRole('link', { name: '합성 작업 보기' });
  expect(canApprove()).toBe(false);
});

test('보내는 중에 영상이 재생되지 않아도 확인 단계를 없애지 않아 한 번만 보낸다', async () => {
  const { user, api, sent } = open();
  await user.click(await opener());
  api.routes[bytes(uuid(12))] = () => new Response('x', { status: 206 });
  const release = hold(api, APPROVE);
  await user.click(submit());
  await waitFor(() => expect(sent()).toHaveLength(1));
  fireEvent.error(video(2));
  await user.click(await screen.findByRole('checkbox', { name: /다른 방법으로 확인했습니다/ }));
  expect(submit().textContent).toBe('보내는 중');
  await user.click(submit());
  await release();
  await waitFor(async () => expect(await status()).toBe('제작 1번이 접수돼 있습니다.'));
  expect(sent()).toHaveLength(1);
});

test('보내지 않은 까닭은 풀리거나 상태가 달라지면 지운다', async () => {
  const { user, api, server } = open();
  await user.click(await opener());
  const release = hold(api, REVIEW);
  await user.click(submit());
  api.routes[bytes(uuid(11))] = () => new Response('x', { status: 206 });
  fireEvent.error(video(1));
  await release();
  await waitFor(async () => expect(await status()).toBe('확인하는 사이 승인할 수 없게 되어 보내지 않았습니다.'));
  fireEvent.loadedMetadata(video(1));
  await opener();
  expect(await status()).toBe('');

  await user.click(await opener());
  server.accept();
  await user.click(submit());
  await waitFor(async () => expect(await status()).toBe('확인하는 사이 접수된 제작이 생겨 승인을 보내지 않았습니다.'));
  Object.assign(server, { state: 'REVIEW_REQUIRED', jobs: [{ ...server.jobs[0]!, status: 'SUCCEEDED' }] });
  await comeBack();
  await screen.findByText(/완성본이 있고 2차 확인을 기다립니다/);
  expect(await status()).toBe('');
});

test('확인하는 사이 다른 사람이 접수했으면 보내지 않고 접수된 제작을 보인다', async () => {
  const { user, server, sent } = open();
  await user.click(await opener());
  server.accept();
  await user.click(submit());
  await waitFor(async () => expect(await status()).toBe('확인하는 사이 접수된 제작이 생겨 승인을 보내지 않았습니다.'));
  await screen.findByRole('region', { name: '접수된 제작' });
  expect(sent()).toHaveLength(0);
});

test.each<[string, boolean]>([['화면이 모르는 채', false], ['창으로 돌아와 화면이 안 뒤에도', true]])(
  '확인하는 사이 다른 사람이 다시 접수한 작업이 또 멈췄으면 보내지 않고 알린다: %s', async (_, noticed) => {
    const { user, server, sent } = open(FAILED);
    await user.click(await opener());
    server.jobs = [render(2, 'FAILED'), render(1, 'FAILED')];
    if (noticed) {
      await comeBack();
      await waitFor(() => expect(screen.getByRole('link', { name: '합성 작업 보기' }).getAttribute('href')).toBe(`/jobs/view?id=${uuid(702)}`));
    }
    await user.click(submit());
    await waitFor(async () => expect(await status()).toBe('확인하는 사이 합성 작업이 새로 생겨 승인을 보내지 않았습니다.'));
    // 사람이 다시 볼 내용은 바뀌지 않았다
    expect([sent().length, screen.queryByText(/바뀐 것/)]).toEqual([0, null]);
    await user.click(submit());
    await waitFor(() => expect(sent()).toHaveLength(1));
  });

test('접수된 상태인데 지금 제작이 없으면 접수되는 사이 읽은 것이라 한 번 더 읽는다', async () => {
  const { api, server } = open({ ...RUNNING, jobs: [] });
  const answer = api.routes[REVIEW]!;
  api.routes[REVIEW] = (init) => {
    const first = answer(init);
    Object.assign(server, RUNNING);
    api.routes[REVIEW] = answer;
    return first;
  };
  await screen.findByRole('region', { name: '접수된 제작' });
  expect(api.callsTo(REVIEW)).toHaveLength(2);
});

test('승인을 보내는 동안에는 다시 읽게 하지 않는다', async () => {
  const { user, api } = open({ ...FAILED, jobsFail: true });
  const release = hold(api, APPROVE);
  await user.click(await opener());
  screen.getByRole('button', { name: '다시 읽기' });
  await user.click(submit());
  await waitFor(() => expect(api.callsTo(APPROVE)).toHaveLength(1));
  expect(screen.queryByRole('button', { name: '다시 읽기' })).toBeNull();
  await release();
  await screen.findByRole('button', { name: '다시 읽기' });
});

test('유효한 근거 승인이 없으면 근거 화면으로 안내한다', async () => {
  open({ refusal: 'APPROVAL_STALE' });
  await screen.findByText(/유효한 근거 승인이 없습니다/);
  expect(screen.getByRole('link', { name: '근거 승인하러 가기' }).getAttribute('href')).toBe(`/topics/research?id=${TOPIC_ID}&content=${CONTENT_ID}`);
  expect(canApprove()).toBe(false);
});

test.each<[ContentState, boolean, RegExp]>([
  ['DRAFT', true, /^아직 대본이 없습니다/],
  ['SCRIPT_READY', false, /‘대본 준비됨’ 상태라 대본이 검수를 기다리지 않습니다\. 대본을 다 썼으면 콘텐츠 화면의 대본 아래에서 검수를 요청하세요/],
  ['APPROVED', false, /최종 승인을 지나 1차 확인을 다시 할 수 없습니다/],
  ['BLOCKED', false, /^콘텐츠가 ‘멈춤’ 상태입니다\.$/],
  ['ASSETS_PENDING', false, /읽는 사이 콘텐츠의 상태가 바뀌었습니다/],
])('상태의 거절은 콘텐츠의 상태로 이유를 말한다: %s', async (state, noScript, reason) => {
  open({ refusal: 'CONTENT_STATE_CONFLICT', state, noScript });
  await screen.findByText(reason);
  expect(canApprove()).toBe(false);
  expect(screen.queryByRole('link', { name: '콘텐츠 화면에서 대본 검수 요청하기' })?.getAttribute('href'))
    .toBe(state === 'SCRIPT_READY' ? `/contents/view?id=${CONTENT_ID}` : undefined);
});

test.each(['problems', 'scenes', 'production', 'captionPresetId', 'currentProduction', 'acceptanceEnabled', 'lastScriptDecisionId'])('응답에 %s 가 없으면 승인할 수 있는지 모른다고 하고 다시 읽게 한다', async (name) => {
  const { user, server } = open({ ...FAILED, strip: [name] });
  await screen.findByText('지금은 승인할 수 있는지 알 수 없습니다.');
  expect(canApprove()).toBe(false);
  // 모르는 것을 정해 말하지 않는다
  expect(screen.queryByText(/접수를 받지 않아|이미 접수된|다시 접수하면/)).toBeNull();
  server.strip = [];
  await user.click(screen.getByRole('button', { name: '다시 읽기' }));
  await opener();
});

test.each<[string, (body: FirstReview) => Partial<FirstReview>]>([
  ['주제의 제목이 없다', ({ topic }) => ({ topic: { ...topic, title: undefined as never } })],
  ['주제의 설명이 없다', ({ topic }) => ({ topic: { ...topic, brief: undefined as never } })],
  ['접수를 받는지가 참과 거짓이 아니다', () => ({ acceptanceEnabled: 'true' as never })],
  ...Object.entries({ valid: undefined, finished: null, jobId: '../auth', jobStatus: 'NEW' }).map(([name, value]): [string, (body: FirstReview) => Partial<FirstReview>] => (
    [`지금 제작의 ${name}`, ({ currentProduction }) => ({ currentProduction: { ...currentProduction!, [name]: value } })])),
  ['마지막 대본 결정이 ID 가 아니다', () => ({ lastScriptDecisionId: '' })],
  ['근거 승인이 없다', ({ evidence }) => ({ evidence: { ...evidence, approvalId: null } })],
  ['해시의 형식이 다르다', ({ topic }) => ({ topic: { ...topic, subjectHash: 'A'.repeat(64) } })],
  ['장면이 하나 모자란다', ({ scenes }) => ({ scenes: scenes.slice(1) })],
  ['장면이 하나 많다', ({ scenes }) => ({ scenes: [...scenes, { ...scenes[1]!, sceneNo: 3 }] })],
  ['장면의 ID 가 대본과 다르다', ({ scenes }) => ({ scenes: scenes.map((scene, index) => (index ? { ...scene, sceneId: 'scene-9' } : scene)) })],
  ['영상의 ID 가 ID 가 아니다', ({ scenes }) => ({ scenes: scenes.map((scene) => ({ ...scene, assetId: '../auth' })) })],
])('응답을 믿을 수 없으면 승인할 수 없다: %s', async (_, broken) => {
  const { api } = open(FAILED);
  const answer = api.routes[REVIEW]!;
  api.routes[REVIEW] = async (init) => {
    const body = await (await answer(init)).json();
    return reply(200, { ...body, ...broken(body) });
  };
  await screen.findByText('지금은 승인할 수 있는지 알 수 없습니다.');
  expect(canApprove()).toBe(false);
});

test('보이는 대본이 승인할 대본과 다르면 한 번 다시 읽고, 그래도 다르면 승인할 수 없다', async () => {
  const { api, server } = open({ shownHash: hash('9') });
  await screen.findByText('지금은 승인할 수 있는지 알 수 없습니다.');
  expect(api.callsTo(REVISION)).toHaveLength(2);
  expect(canApprove()).toBe(false);
  server.shownHash = null;
  await comeBack();
  await opener();
  expect(api.callsTo(REVISION)).toHaveLength(3);
});

test('문제가 하나라도 있으면 승인할 수 없고, 그 장면과 할 일로 잇는다', async () => {
  open({
    clips: [uuid(11), null], voiceSource: 'APP_SPEECH', approved: { ...ALL, topic: false },
    problems: [{ sceneNo: null, reason: '승인한 대본을 지금 발음 사전으로 읽은 음성이 없습니다' }, { sceneNo: 2, reason: '장면에 연결한 영상이 없습니다' }],
  });
  const here = await area();
  here.getByText(/지금은 승인할 수 없습니다. 이유 2개/);
  expect(canApprove()).toBe(false);
  const href = (name: string | RegExp) => here.getByRole('link', { name }).getAttribute('href');
  expect([href('장면 2'), href('장면 영상 만들기'), href(/제작 설정 열기/), href('주제와 근거 확인하기')]).toEqual([
    '#scene-2', `/scene-videos?id=${CONTENT_ID}`, `/channels/settings?id=${CHANNEL_ID}`, `/topics/research?id=${TOPIC_ID}&content=${CONTENT_ID}`,
  ]);
  here.getByText(/바꾼 뒤 콘텐츠 화면에서 대본을 다시 승인해야 합니다/);
  here.getByText(/고치면 새 버전이 되어 검수 전으로 돌아가므로, 콘텐츠 화면에서 검수를 다시 요청해야 합니다/);
  const scene = within(document.getElementById('scene-2')!);
  scene.getByText('연결한 영상이 없습니다.');
  scene.getByText('장면에 연결한 영상이 없습니다');
  expect(within(document.getElementById('scene-1')!).queryByRole('link')).toBeNull();
});

test('재생하지 못한 영상은 이유와 함께 막고, 다른 방법으로 확인했다고 표시하거나 다시 열리면 푼다', async () => {
  const { user, api } = open();
  await user.click(await opener());
  api.routes[bytes(uuid(12))] = () => new Response('x', { status: 206 });
  fireEvent.error(video(2));
  const scene = within(document.getElementById('scene-2')!);
  await scene.findByText(/파일은 받을 수 있습니다. 이 브라우저가 재생하지 못하는 형식일 수 있습니다/);
  expect(canApprove()).toBe(false);
  expect(scene.getByRole('link', { name: '내려받기' }).getAttribute('href')).toBe(`/api/v1/assets/${uuid(12)}/content?download`);
  const why = (await area()).getByText(/재생하지 못한 영상이 있어 승인할 수 없습니다/);
  expect(within(why).getByRole('link').getAttribute('href')).toBe('#scene-2');
  await user.click(scene.getByRole('checkbox', { name: /다른 방법으로 확인했습니다/ }));
  await opener();
  // 막혔다가 풀려도 확인 단계가 저절로 열리지 않는다
  expect(group()).toBeNull();
  await user.click(scene.getByRole('checkbox'));
  expect(canApprove()).toBe(false);

  api.routes[bytes(uuid(12))] = () => failure(503, 'STORAGE_UNAVAILABLE');
  await user.click(scene.getByRole('button', { name: '다시 열기' }));
  expect(load).toHaveBeenCalledTimes(1);
  fireEvent.error(video(2));
  await scene.findByText('파일 저장소를 쓸 수 없습니다', undefined, { timeout: 3000 });
  expect(scene.queryByText(/파일은 받을 수 있습니다/)).toBeNull();
  expect(canApprove()).toBe(false);
  await user.click(scene.getByRole('button', { name: '다시 열기' }));
  fireEvent.loadedMetadata(video(2));
  await opener();
  expect(document.activeElement?.id).toBe('scene-2');
});

test.each([['다른 곳을 고르면', true], ['빈 곳을 누르면', false]])('확인 단계가 없어져도 초점을 빼앗지 않는다: %s', async (_, moves) => {
  const { server } = open();
  const button = await opener();
  button.focus();
  const link = screen.getByRole('link', { name: '근거 확인하기' });
  if (moves) link.focus();
  else button.blur();
  server.settings = 8;
  await comeBack();
  await screen.findByText(/바뀐 것: 제작 설정/);
  expect(button.isConnected).toBe(false);
  expect(document.activeElement).toBe(moves ? link : document.body);
});

test('다른 방법으로 확인했다는 표시는 바뀐 영상에 이어지지 않는다', async () => {
  const { user, api, server } = open();
  await opener();
  api.routes[bytes(uuid(12))] = () => new Response('x', { status: 206 });
  fireEvent.error(video(2));
  await user.click(await screen.findByRole('checkbox', { name: /다른 방법으로 확인했습니다/ }));
  server.clips = [uuid(11), uuid(22)];
  await comeBack();
  await screen.findByText(/바뀐 것: 장면 2의 영상/);
  expect(ack().disabled).toBe(true);
  api.routes[bytes(uuid(22))] = () => new Response('x', { status: 206 });
  fireEvent.error(video(2));
  await user.click(await screen.findByRole('checkbox', { name: /다른 방법으로 확인했습니다/ }));
  expect(ack().disabled).toBe(false);
});

test('보내기 직전에 읽는 사이 영상이 재생되지 않으면 보내지 않고 까닭을 적는다', async () => {
  const { user, api, sent } = open();
  await user.click(await opener());
  const release = hold(api, REVIEW);
  await user.click(submit());
  api.routes[bytes(uuid(11))] = () => new Response('x', { status: 206 });
  fireEvent.error(video(1));
  await release();
  await waitFor(async () => expect(await status()).toBe('확인하는 사이 승인할 수 없게 되어 보내지 않았습니다.'));
  expect(sent()).toHaveLength(0);
});

test('보관한 콘텐츠에서는 읽기만 한다', async () => {
  open({ archivedAt: '2026-12-01T00:00:00Z' });
  await screen.findByText('보관한 콘텐츠입니다. 복원하기 전에는 승인할 수 없습니다.');
  expect(canApprove()).toBe(false);
});

test('보관한 채널에서는 읽기만 한다', async () => {
  const { api } = open();
  api.routes['GET /api/v1/channels'] = () => reply(200, { items: [], nextCursor: null });
  api.routes['GET /api/v1/channels?archived=true'] = () => reply(200, {
    items: [{ ...channel('history'), channelId: CHANNEL_ID, archivedAt: '2026-12-01T00:00:00Z' }], nextCursor: null });
  await screen.findByText('보관한 채널입니다. 복원하기 전에는 승인할 수 없습니다.');
  expect(canApprove()).toBe(false);
  video(1);
});

test('볼 수 없는 콘텐츠면 그렇게 알린다', async () => {
  const { api } = open();
  await opener();
  api.routes[CONTENT] = api.routes[REVIEW] = () => failure(404, 'RESOURCE_NOT_FOUND');
  await comeBack();
  await screen.findByText('콘텐츠를 볼 수 없습니다');
  expect(canApprove()).toBe(false);
});

const REJECTED = decided(901, 'REJECT', '도입이\n깁니다');
const script = () => within(screen.getByRole('region', { name: '대본' }));

test.each<[string, ScriptDecision, RegExp, string | null]>([
  ['반려했다', REJECTED, /에 반려됐습니다. 그 뒤 고치지 않고 다시 검수를 요청했습니다. 메모를 확인하세요\.$/, '반려 메모: 도입이\n깁니다'],
  ['메모 없이 반려했다', decided(901, 'REJECT'), /고치지 않고 다시 검수를 요청했습니다\.$/, '반려 메모: 없음'],
  ['반려한 뒤 근거가 바뀌었다', decided(901, 'REJECT', '메모', hash('9')), /그 뒤 다시 검수를 요청했고, 글은 그대로지만 주장 연결이나 근거 승인이 바뀌었습니다/, '반려 메모: 메모'],
  ['승인이 무효가 됐다', decided(901, 'APPROVE'), /에 승인됐습니다. 그 승인은 지금 쓸 수 없어 이번에 다시 승인합니다/, null],
  ['메모를 남긴 승인이 무효가 됐다', decided(901, 'APPROVE', '메모'), /에 승인됐습니다/, '승인 메모: 메모'],
])('대본도 함께 승인하면 앞의 결정과 메모를 보이고 그 결정을 접수와 함께 보낸다: %s', async (_, last, text, notes) => {
  const { user, sent } = open({ decisions: [last, decided(900, 'REJECT', '앞의 메모')] });
  await opener();
  script().getByText(text);
  const memo = script().queryByText(/ 메모: /);
  expect(memo?.textContent ?? null).toBe(notes);
  if (memo) expect(memo.className).toContain('whitespace-pre-wrap');
  await approve(user);
  await waitFor(async () => expect(await status()).toBe('제작 1번이 접수돼 있습니다.'));
  expect(sent().map(({ body }) => body)).toEqual([{ ...BODY, lastScriptDecisionId: uuid(901) }]);
  expect(screen.queryByText(/바뀐 것/)).toBeNull();
});

test('이미 승인된 대본이면 앞의 결정을 읽지 않는다', async () => {
  const { api, user, sent } = open({ ...FAILED, decisions: [decided(303, 'APPROVE'), REJECTED] });
  await opener();
  expect([api.callsTo(DECISIONS).length, script().queryByText(/반려|아직 승인/)]).toEqual([0, null]);
  await approve(user);
  await waitFor(() => expect(sent()[0]?.body.lastScriptDecisionId).toBe(uuid(303)));
});

test('확인하는 사이 다른 사람이 대본을 승인하면 승인된 대상이 바뀌었다고만 하고, 그 뒤의 반려는 알린다', async () => {
  const { user, server } = open({ decisions: [decided(900, 'REJECT', '앞의 메모')] });
  await opener();
  Object.assign(server, { decisions: [decided(901, 'APPROVE'), ...server.decisions], approved: { ...ALL, topic: false, production: false } });
  await comeBack();
  await waitFor(async () => expect(await status()).toMatch(/바뀐 것: 이미 승인된 대상\./));
  expect(script().queryByText('바뀜')).toBeNull();
  await user.click(ack());
  await opener();
  Object.assign(server, { decisions: [decided(902, 'REJECT', '새 메모'), ...server.decisions], approved: { ...server.approved, script: false } });
  await comeBack();
  await waitFor(async () => expect(await status()).toMatch(/바뀐 것: 마지막 대본 결정, 이미 승인된 대상\./));
  script().getByText('반려 메모: 새 메모');
});

test('거절된 뒤 새 결정을 읽지 못했으면 읽은 내용을 확인하라고 하지 않는다', async () => {
  const { user, api, server } = open();
  await user.click(await opener());
  api.routes[APPROVE] = () => {
    server.decisions = [REJECTED];
    api.routes[DECISIONS] = () => failure(500, 'INTERNAL_ERROR');
    return failure(409, 'APPROVAL_STALE');
  };
  await user.click(submit());
  await screen.findByText(/보지 못한 대본 결정이 생겼거나.*다시 읽은 뒤 확인하세요/);
  expect(screen.queryByText(/다시 읽은 내용을 확인하세요/)).toBeNull();
});

test('확인하는 사이 반려하고 고치지 않은 채 다시 요청했으면 보내지 않고, 그 반려를 보인 뒤 다시 확인받는다', async () => {
  const { user, server, sent } = open({ decisions: [decided(900, 'REJECT', '앞의 메모')] });
  await user.click(await opener());
  server.decisions = [REJECTED, ...server.decisions];
  await user.click(submit());
  await waitFor(async () => expect(await status()).toBe(
    '확인하는 사이 내용이 바뀌어 승인을 보내지 않았습니다. 앞에서 본 것과 다릅니다. 바뀐 것: 마지막 대본 결정. 위의 새 내용을 확인하세요.'));
  script().getByText(/반려 메모: 도입이/);
  script().getByText('바뀜');
  expect([canApprove(), sent().length]).toEqual([false, 0]);
  await user.click(ack());
  await approve(user);
  await waitFor(() => expect(sent().map(({ body }) => body.lastScriptDecisionId)).toEqual([uuid(901)]));
});

test('마지막 결정이 바뀐 것이 영상의 크기나 길이가 바뀐 것을 가리지 않는다', async () => {
  const { server } = open();
  await opener();
  Object.assign(server, { decisions: [REJECTED], revoiced: true });
  await comeBack();
  await waitFor(async () => expect(await status()).toMatch(/바뀐 것: 마지막 대본 결정, 연결한 영상의 크기나 길이\./));
});

test('보낸 사이 반려되고 다시 요청돼 거절되면 자동으로 다시 보내지 않고, 다시 확인받아 새 요청으로 보낸다', async () => {
  const { user, api, server, sent } = open();
  await user.click(await opener());
  const answer = api.routes[APPROVE]!;
  api.routes[APPROVE] = (init) => {
    server.decisions = [REJECTED];
    api.routes[APPROVE] = answer;
    return answer(init);
  };
  await user.click(submit());
  await screen.findByText(/보지 못한 대본 결정이 생겼거나, 유효한 근거 승인이 없습니다. 다시 읽은 내용을 확인하세요/);
  expect(await status()).toMatch(/바뀐 것: 마지막 대본 결정/);
  script().getByText(/반려 메모: 도입이/);
  expect(sent()).toHaveLength(1);
  await user.click(ack());
  await approve(user);
  await waitFor(async () => expect(await status()).toBe('제작 1번이 접수돼 있습니다.'));
  const [first, second] = sent();
  expect([first!.body.lastScriptDecisionId, second!.body.lastScriptDecisionId]).toEqual([null, uuid(901)]);
  expect(second!.key).not.toBe(first!.key);
});

test('이력의 첫 결정이 조회와 다르면 한 번 더 읽고, 맞으면 승인을 연다', async () => {
  const { api } = open({ decisions: [REJECTED] });
  const answer = api.routes[DECISIONS]!;
  api.routes[DECISIONS] = () => {
    api.routes[DECISIONS] = answer;
    return reply(200, { items: [decided(902, 'REJECT', '방금 반려'), REJECTED], effectiveApprovalId: null, reapproval: null });
  };
  await opener();
  script().getByText(/반려 메모: 도입이/);
  expect([api.callsTo(REVIEW).length, api.callsTo(DECISIONS).length]).toEqual([2, 2]);
});

test.each<[string, () => Response, RegExp, number]>([
  ['이력이 계속 다르다', () => reply(200, { items: [decided(902, 'REJECT', '다른 메모')] }), /마지막 결정이 승인 이력과 맞지 않아 승인할 수 없습니다/, 2],
  ['이력이 비었다', () => reply(200, { items: [] }), /마지막 결정이 승인 이력과 맞지 않아 승인할 수 없습니다/, 2],
  ['이력을 읽지 못했다', () => failure(500, 'INTERNAL_ERROR'), /마지막 결정을 읽지 못해 승인할 수 없습니다/, 1],
  ['이력의 모양이 다르다', () => reply(200, {}), /마지막 결정을 읽지 못해 승인할 수 없습니다/, 1],
  ['모르는 결정이다', () => reply(200, { items: [{ ...REJECTED, decision: 'HOLD' }] }), /마지막 결정을 읽지 못해 승인할 수 없습니다/, 1],
])('마지막 결정을 보일 수 없으면 이유를 알리고 승인을 열지 않으며, 저절로 더 읽지 않는다: %s', async (_, broken, reason, reads) => {
  const { user, api } = open({ decisions: [REJECTED] });
  const answer = api.routes[DECISIONS]!;
  api.routes[DECISIONS] = broken;
  await waitFor(async () => expect(await status()).toMatch(reason));
  screen.getByText(/^지금은 승인할 수 없습니다/);
  script().getByText('이 버전에 앞서 내린 결정을 확인하지 못했습니다.');
  expect([canApprove(), screen.queryByText(/다른 메모|아직 승인/), api.callsTo(REVIEW).length]).toEqual([false, null, reads]);
  api.routes[DECISIONS] = answer;
  await user.click(screen.getByRole('button', { name: '다시 읽기' }));
  await opener();
  script().getByText(/반려 메모: 도입이/);
  expect(await status()).toBe('');
});

test('새 결정을 읽지 못한 동안에는 확인했다고 표시하지 못한다', async () => {
  const { user, api, server } = open();
  await opener();
  server.decisions = [REJECTED];
  const answer = api.routes[DECISIONS]!;
  api.routes[DECISIONS] = () => failure(500, 'INTERNAL_ERROR');
  await comeBack();
  await waitFor(async () => expect(await status()).toMatch(/바뀐 것: 마지막 대본 결정.*마지막 결정을 읽지 못해/));
  // 보이지 못한 것을 확인하라고 하지 않는다
  expect(await status()).not.toMatch(/위의 새 내용을/);
  expect([canApprove(), screen.queryByRole('checkbox')]).toEqual([false, null]);
  api.routes[DECISIONS] = answer;
  await user.click(screen.getByRole('button', { name: '다시 읽기' }));
  script().getByText(/반려 메모: 도입이/);
  await user.click(ack());
  await opener();
});

test('보내기 직전에 마지막 결정을 읽지 못하면 보내지 않는다', async () => {
  const { user, api, sent } = open({ decisions: [REJECTED] });
  await user.click(await opener());
  api.routes[DECISIONS] = () => failure(500, 'INTERNAL_ERROR');
  await user.click(submit());
  await waitFor(async () => expect(await status()).toMatch(/^확인하는 사이 승인할 수 없게 되어 보내지 않았습니다.*마지막 결정을 읽지 못해/));
  expect([canApprove(), sent().length]).toEqual([false, 0]);
});

test('접수한 뒤 지금 상태를 읽기 전에 반려됐으면 다시 검수할 때 그 반려를 바뀐 것으로 알린다', async () => {
  const { user, api, server } = open();
  await user.click(await opener());
  const answer = api.routes[APPROVE]!;
  api.routes[APPROVE] = (init) => {
    const accepted = answer(init);
    Object.assign(server, { state: 'SCRIPT_READY', refusal: 'CONTENT_STATE_CONFLICT' });
    return accepted;
  };
  await user.click(submit());
  await screen.findByText('지금은 1차 확인을 할 수 없습니다.');
  Object.assign(server, { state: 'AWAITING_SCRIPT_REVIEW', refusal: null, decisions: [REJECTED, ...server.decisions], approved: { ...ALL, script: false }, jobs: [render(1, 'BLOCKED')] });
  await comeBack();
  await waitFor(async () => expect(await status()).toMatch(/바뀐 것: 마지막 대본 결정\./));
  script().getByText(/반려 메모: 도입이/);
});

const JOB = `GET /api/v1/jobs/${uuid(701)}`;
const line = () => screen.getByText(/^(합성 작업 · |완성본이 있습니다$|앞의 제작을 쓸 수 없습니다$)/).textContent;
let followed: View;
/** 진행 중인 작업을 다시 읽는 주기만큼 보낸다. */
const turn = () => act(() => vi.advanceTimersByTimeAsync(5000));
/** 물은 것의 답을 모두 받을 때까지 기다린다. 답을 붙잡아 둔 시험은 turn 을 쓴다. */
const tick = async () => {
  await turn();
  await act(() => vi.waitFor(() => expect(followed.client.isFetching()).toBe(0)));
};
async function follow(values: Partial<View['server']> = RUNNING) {
  vi.useFakeTimers({ toFake: ['setInterval', 'clearInterval'] });
  const view = open(values);
  await screen.findByText(/^(합성 작업 · |앞의 제작을)/);
  followed = view;
  return view;
}
const attempt = (attemptNo: number, errorCode: string | null = null): Job['attempts'][number] => (
  { attemptNo, startedAt: '2026-12-01T01:00:00Z', endedAt: errorCode && '2026-12-01T01:05:00Z', outcome: errorCode && 'RETRYABLE_ERROR', errorCode });

test('진행 중이면 작업 하나만 다시 읽어 바뀐 상태를 보이고, 끝나면 전체를 한 번만 읽는다', async () => {
  const { api, server } = await follow({ ...RUNNING, state: 'RENDER_READY', jobs: [render(1, 'READY')] });
  expect(line()).toBe('합성 작업 · 실행 대기');
  const spoken = screen.getByText('합성 작업 · 실행 대기');
  expect(spoken.getAttribute('role')).toBe('status');
  const written = vi.fn();
  const watch = new MutationObserver(written);
  watch.observe(spoken, { childList: true, characterData: true, subtree: true });
  await tick();
  await tick();
  expect(written).not.toHaveBeenCalled();

  Object.assign(server, { state: 'RENDERING', jobs: [render(1, 'RUNNING', { attempts: [attempt(1)] })] });
  await tick();
  await waitFor(() => expect(line()).toBe('합성 작업 · 실행 중'));
  screen.getByText('1번째 시도');
  await tick();
  // 같은 자리에서 한 번 바뀐다
  expect([spoken.isConnected, written.mock.calls.length]).toEqual([true, 1]);
  expect(api.callsTo(REVIEW)).toHaveLength(1);

  Object.assign(server, { state: 'REVIEW_REQUIRED', jobs: [render(1, 'SUCCEEDED')] });
  await tick();
  await waitFor(() => expect(line()).toBe('완성본이 있습니다'));
  screen.getByText('완성본이 있고 2차 확인을 기다립니다.');
  expect(screen.getByRole('link', { name: '2차 확인 열기' }).getAttribute('href')).toBe(`/contents/final-review?id=${CONTENT_ID}`);
  expect(screen.queryByText(/바뀐 것/)).toBeNull();
  const asked = api.callsTo(JOB).length;
  await tick();
  await tick();
  expect([api.callsTo(REVIEW).length, api.callsTo(JOB).length, written.mock.calls.length]).toEqual([2, asked, 2]);
  watch.disconnect();
});

test('지켜보던 작업이 실패하면 이유와 할 일을 보이고 다시 접수할 수 있다', async () => {
  const { user, server, sent } = await follow();
  expect(canApprove()).toBe(false);
  server.jobs = [render(1, 'FAILED', { lastErrorCode: 'RENDER_DISK_FULL', attempts: [attempt(3, 'RENDER_DISK_FULL')] })];
  await tick();
  await waitFor(() => expect(line()).toBe('합성 작업 · 실패'));
  screen.getByText(/디스크 공간이 모자라거나/);
  screen.getByText(/서버 관리자에게 합성하는 서버의 디스크를 확인해 달라고 한 뒤 합성 작업 화면에서 재시도하세요/);
  screen.getByText('다시 접수하면 새 작업이 생깁니다.');
  expect(screen.queryByText(/바뀐 것/)).toBeNull();
  await approve(user);
  await waitFor(() => expect(line()).toBe('합성 작업 · 실행 대기'));
  expect(sent()).toHaveLength(1);
});

test('작업을 다시 읽지 못하면 앞에서 읽은 상태라고 하고, 읽히면 지운다', async () => {
  const { api } = await follow();
  const answer = api.routes[JOB]!;
  api.routes[JOB] = () => failure(400, 'VALIDATION_FAILED');
  await tick();
  await screen.findByText('작업의 지금 상태를 읽지 못했습니다. 아래는 앞에서 읽은 상태입니다.');
  expect([line(), api.callsTo(REVIEW).length]).toEqual(['합성 작업 · 실행 중', 1]);
  api.routes[JOB] = answer;
  await tick();
  await waitFor(() => expect(screen.queryByText(/앞에서 읽은 상태입니다/)).toBeNull());
});

test('작업은 끝났는데 전체를 읽지 못하면 결과를 모른다고 하고, 끝난 작업을 더 묻지 않는다', async () => {
  const { api, server, user } = await follow();
  const answer = api.routes[REVIEW]!;
  api.routes[REVIEW] = () => failure(400, 'VALIDATION_FAILED');
  Object.assign(server, { state: 'REVIEW_REQUIRED', jobs: [render(1, 'SUCCEEDED')] });
  await tick();
  await screen.findByText('작업이 끝나거나 멈췄지만 결과를 읽지 못했습니다. ‘다시 읽기’를 누르세요. 아래는 그 전의 상태입니다.');
  expect(line()).toBe('합성 작업 · 실행 중');
  expect(screen.queryByText(/저절로 보입니다/)).toBeNull();
  const asked = api.callsTo(JOB).length;
  await tick();
  await tick();
  expect([api.callsTo(REVIEW).length, api.callsTo(JOB).length]).toEqual([2, asked]);
  api.routes[REVIEW] = answer;
  await user.click(screen.getByRole('button', { name: '다시 읽기' }));
  await waitFor(() => expect(line()).toBe('완성본이 있습니다'));
});

test.each([[404, 'RESOURCE_NOT_FOUND'], [403, 'CHANNEL_ACCESS_DENIED']] as const)('작업이 %i 이면 그만 묻고 전체를 읽어 볼 수 있는지 확인한다', async (code, name) => {
  const { api } = await follow();
  api.routes[JOB] = api.routes[CONTENT] = () => failure(code, name);
  await tick();
  await screen.findByText('콘텐츠를 볼 수 없습니다');
  const asked = api.callsTo(JOB).length;
  await tick();
  expect(api.callsTo(JOB)).toHaveLength(asked);
});

test('작업을 묻다 세션이 끝났으면 로그인으로 돌아간다', async () => {
  const { api } = await follow();
  api.routes[JOB] = api.routes['GET /api/v1/auth/session'] = () => failure(401, 'AUTHENTICATION_REQUIRED');
  await tick();
  await screen.findByRole('heading', { name: /로그인/ });
});

test('화면이 감춰졌거나 승인을 보내는 동안은 작업을 묻지 않는다', async () => {
  const { api, server, user } = await follow();
  act(() => focusManager.setFocused(false));
  const asked = api.callsTo(JOB).length;
  await tick();
  expect(api.callsTo(JOB)).toHaveLength(asked);

  reapprove(server);
  await comeBack();
  await waitFor(() => expect(line()).toBe('앞의 제작을 쓸 수 없습니다'));
  const release = hold(api, APPROVE);
  await approve(user);
  await waitFor(() => expect(api.callsTo(APPROVE)).toHaveLength(1));
  const before = [api.callsTo(JOB).length, api.callsTo(REVIEW).length];
  await tick();
  expect([api.callsTo(JOB).length, api.callsTo(REVIEW).length]).toEqual(before);
  await release();
  await waitFor(() => expect(line()).toBe('합성 작업 · 실행 대기'));
});

test('작업이 보내는 사이 끝났어도 승인의 응답을 받은 뒤에 읽는다', async () => {
  const { api, server, user } = await follow();
  reapprove(server);
  await comeBack();
  await waitFor(() => expect(line()).toBe('앞의 제작을 쓸 수 없습니다'));
  const release = hold(api, APPROVE);
  await user.click(await opener());
  // 보내기 전에 물은 작업의 답이 늦는다
  const answer = api.routes[JOB]!;
  const job = hold(api, JOB);
  await turn();
  api.routes[JOB] = answer;
  await user.click(submit());
  await waitFor(() => expect(api.callsTo(APPROVE)).toHaveLength(1));
  const before = api.callsTo(REVIEW).length;
  server.jobs = [render(1, 'FAILED', { lastErrorCode: 'PRODUCTION_SUPERSEDED' })];
  await job();
  // 작업이 끝난 것을 화면이 안 뒤에도 읽지 않는다
  await screen.findByText('작업이 끝나거나 멈춰 결과를 읽고 있습니다.');
  expect(api.callsTo(REVIEW)).toHaveLength(before);
  await release();
  await waitFor(() => expect(line()).toBe('합성 작업 · 실행 대기'));
  expect(screen.queryByText(/바뀐 것/)).toBeNull();
});

test('근거를 다시 승인했으면 진행 중이어도 저장하지 않는다고 먼저 말한다', async () => {
  const { server } = await follow();
  reapprove(server);
  await comeBack();
  await waitFor(() => expect(line()).toBe('앞의 제작을 쓸 수 없습니다'));
  screen.getByText('작업 상태 실행 중');
  screen.getByText('지금 작업은 완성본을 저장하지 않습니다. 합성이 끝날 때까지 진행 중으로 보일 수 있습니다.');
  expect(screen.queryByText(/얼마나 남았는지는/)).toBeNull();
  expect(canApprove()).toBe(true);
});

test('다른 사람이 다시 접수해 지켜보던 작업이 취소되면 새 작업을 이어서 본다', async () => {
  const { api, server } = await follow();
  server.jobs = [render(2, 'READY'), render(1, 'CANCELLED')];
  await tick();
  await waitFor(() => expect(line()).toBe('합성 작업 · 실행 대기'));
  server.jobs = [render(2, 'RUNNING'), render(1, 'CANCELLED')];
  await tick();
  await waitFor(() => expect(line()).toBe('합성 작업 · 실행 중'));
  expect(api.callsTo(`GET /api/v1/jobs/${uuid(702)}`).length).toBeGreaterThan(0);
});

const at = (second: number) => ({ updatedAt: `2026-12-01T01:00:0${second}Z` });
test('앞의 상태가 늦게 닿아도 뒤로 가지 않고, 끝난 직후에는 둘 가운데 나중 것을 보인다', async () => {
  const { api, server } = await follow({ ...RUNNING, jobs: [render(1, 'READY', at(1))] });
  await tick();
  server.jobs = [render(1, 'RUNNING', at(3))];
  // 전체를 읽을 때만 새 상태를 받는다
  const [answer, script] = [api.routes[JOB]!, api.routes[REVISION]!];
  const late = () => reply(200, render(1, 'READY', at(1)));
  api.routes[JOB] = late;
  api.routes[REVISION] = (init) => {
    api.routes[JOB] = (each) => {
      api.routes[JOB] = late;
      return answer(each);
    };
    return script(init);
  };
  await comeBack();
  await waitFor(() => expect(line()).toBe('합성 작업 · 실행 중'));
  await tick();
  expect(line()).toBe('합성 작업 · 실행 중');

  Object.assign(api.routes, { [JOB]: answer, [REVISION]: script });
  const release = hold(api, REVIEW);
  server.jobs = [render(1, 'FAILED', { lastErrorCode: 'RENDER_TIMEOUT', ...at(5) })];
  await turn();
  await screen.findByText('작업이 끝나거나 멈춰 결과를 읽고 있습니다.');
  expect(line()).toBe('합성 작업 · 실행 중');
  await release();
  await waitFor(() => expect(line()).toBe('합성 작업 · 실패'));
});

test('이어서 보던 새 작업이 끝난 직후에 앞 작업의 상태를 보이지 않는다', async () => {
  const { api, server } = await follow();
  await tick();
  server.jobs = [render(2, 'READY'), render(1, 'CANCELLED')];
  // 전체를 읽은 뒤 새 작업을 처음 물은 답이 이미 끝난 것이다
  const NEXT = `GET /api/v1/jobs/${uuid(702)}`;
  const answer = api.routes[NEXT]!;
  let job = async () => {};
  api.routes[NEXT] = (init) => {
    const first = answer(init);
    api.routes[NEXT] = answer;
    job = hold(api, NEXT);
    return first;
  };
  await tick();
  await waitFor(() => expect(line()).toBe('합성 작업 · 실행 대기'));
  const release = hold(api, REVIEW);
  server.jobs = [render(2, 'FAILED', { lastErrorCode: 'RENDER_TIMEOUT' }), render(1, 'CANCELLED')];
  await job();
  await screen.findByText('작업이 끝나거나 멈춰 결과를 읽고 있습니다.');
  expect(line()).toBe('합성 작업 · 실행 대기');
  await release();
  await waitFor(() => expect(line()).toBe('합성 작업 · 실패'));
});

test('승인이 접수된 뒤 지금 상태를 읽을 때까지 앞 작업의 할 일을 보이지 않는다', async () => {
  const { user, api } = open({ ...FAILED, jobs: [render(1, 'FAILED', { lastErrorCode: 'RENDER_TIMEOUT' })] });
  await screen.findByText('합성 작업 · 실패');
  const accept = hold(api, APPROVE);
  await approve(user);
  await waitFor(() => expect(api.callsTo(APPROVE)).toHaveLength(1));
  const read = hold(api, REVIEW);
  await accept();
  await screen.findByText(/지금 상태를 다시 읽고 있습니다/);
  expect(screen.queryByText(/^합성 작업 · |재시도하세요/)).toBeNull();
  await read();
  await waitFor(() => expect(line()).toBe('합성 작업 · 실행 대기'));
});

test('접수한 뒤 장면 영상을 바꿨다 되돌려 접수 전으로 돌아갔으면 달라진 내용으로 알린다', async () => {
  const { server } = open(FAILED);
  await opener();
  server.state = 'ASSETS_PENDING';
  await comeBack();
  await screen.findByText(/바뀐 것: 콘텐츠의 상태/);
  expect(canApprove()).toBe(false);
});

test('콘텐츠를 읽은 뒤 접수됐으면 한 번 더 읽고, 접수 전으로 돌아온 것이면 그대로 둔다', async () => {
  const pending = { state: 'ASSETS_PENDING' as const, approved: ALL, jobs: [render(1, 'READY')] };
  const first = open(pending);
  const answer = first.api.routes[CONTENT]!;
  first.api.routes[CONTENT] = (init) => {
    const before = answer(init);
    first.server.state = 'RENDER_READY';
    return before;
  };
  await screen.findByText(/끝나거나 멈출 때까지 다시 접수할 것은 없습니다/);
  expect(first.api.callsTo(REVIEW)).toHaveLength(2);
  expect(canApprove()).toBe(false);
  cleanup();

  const { api } = open(pending);
  await opener();
  expect(api.callsTo(REVIEW)).toHaveLength(2);
  screen.getByText(/콘텐츠가 ‘파일 준비 중’으로 돌아와 앞의 합성 작업을 잇지 않습니다/);
  screen.getByText(/지금 작업은 완성본을 저장하지 않습니다/);
});

test('1차 확인을 읽은 뒤 작업이 끝났으면 한 번 더 읽는다', async () => {
  const { api, server } = open(RUNNING);
  const answer = api.routes[REVIEW]!;
  api.routes[REVIEW] = async (init) => {
    const before = await answer(init);
    Object.assign(server, { state: 'REVIEW_REQUIRED', jobs: [render(1, 'SUCCEEDED')] });
    return before;
  };
  await screen.findByText('지금 다시 접수할 것은 없습니다.');
  expect(api.callsTo(REVIEW)).toHaveLength(2);
});

test('진행 자리로 이은 주소면 그 자리로 옮기고, 사람이 이미 둔 초점은 빼앗지 않는다', async () => {
  window.location.hash = '#approval';
  const other = document.body.appendChild(document.createElement('button'));
  try {
    open(RUNNING);
    const place = await screen.findByRole('region', { name: '접수된 제작' });
    expect(document.activeElement).toBe(place);
    cleanup();
    other.focus();
    open(RUNNING);
    await screen.findByRole('region', { name: '접수된 제작' });
    expect(document.activeElement).toBe(other);
  } finally {
    other.remove();
    window.location.hash = '';
  }
});

test('막힌 이유가 있으면 바로 접수하라고 하지 않고, 빈 문단을 그리지 않는다', async () => {
  open({ ...FAILED, jobs: [render(1, 'CANCELLED')], problems: [{ sceneNo: 1, reason: '짧습니다' }] });
  await screen.findByText('지금은 접수할 수 없습니다. 이 화면에서 막힌 이유를 보고 먼저 해결하세요.');
  expect(screen.queryByText(/다시 접수하세요|다시 접수하면 새/)).toBeNull();
  expect([...document.querySelectorAll('p')].filter(({ textContent }) => !textContent)).toEqual([]);
});

test('보관한 채널이면 앞 작업의 할 일도 복원이 먼저다', async () => {
  const { api } = open(FAILED);
  api.routes['GET /api/v1/channels'] = () => reply(200, { items: [], nextCursor: null });
  api.routes['GET /api/v1/channels?archived=true'] = () => reply(200, {
    items: [{ ...channel('history'), channelId: CHANNEL_ID, archivedAt: '2026-12-01T00:00:00Z' }], nextCursor: null });
  await screen.findByText('보관한 채널이나 콘텐츠입니다. 다시 시작하려면 먼저 복원하세요.');
});

/** 대본을 먼저 승인하고 줄 음성을 모두 만든 제작. */
const SPEECH = { state: 'ASSETS_PENDING' as const, approved: { topic: true, script: true, production: false }, voiceSource: 'APP_SPEECH' as const, track: uuid(901) };
const src = (n: number) => `/api/v1/assets/${uuid(n)}/content`;
/** 브라우저의 재생을 대신한다. 누른 순서대로 어느 음성을 재생했는지 남긴다. */
function sound() {
  const played: (string | null)[] = [];
  const answer = { play: () => Promise.resolve() };
  vi.spyOn(HTMLMediaElement.prototype, 'play').mockImplementation(function (this: HTMLMediaElement) {
    played.push(this.getAttribute('src'));
    return answer.play();
  });
  const pause = vi.spyOn(HTMLMediaElement.prototype, 'pause').mockImplementation(() => undefined);
  return { played, answer, pause };
}
const refuse = (name: string) => () => Promise.reject(new DOMException('', name));
const bar = async () => within(await screen.findByRole('group', { name: '앱 음성 듣기' }));
const listen = async (user: UserEvent, name = /^(처음부터|이어서|처음부터 다시) 듣기$/) => user.click((await bar()).getByRole('button', { name }));
const audio = () => document.querySelector('audio')!;
type End = { spans?: [number, number][]; duration?: number; muted?: boolean; volume?: number };
/** 지금 줄이 끝났다. spans 는 실제로 재생한 구간이고, 적지 않으면 끝까지 재생했다. */
function finish({ spans, duration = Number(document.querySelector('li[aria-current]')!.id.slice(5)) * 1.1, muted = false, volume = 1 }: End = {}) {
  const ranges = spans ?? [[0, duration / 2], [duration / 2, duration]];
  const values = { duration, muted, volume, played: { length: ranges.length, start: (n: number) => ranges[n]![0], end: (n: number) => ranges[n]![1] } };
  Object.defineProperties(audio(), Object.fromEntries(Object.entries(values).map(([name, value]) => [name, { value, configurable: true }])));
  fireEvent.ended(audio());
}
async function hearAll(user: UserEvent, count = 3) {
  await listen(user);
  for (let n = 0; n < count; n++) finish();
}
const lineAt = (n: number) => within(document.getElementById(`line-${n}`)!);
const heard = () => [1, 2, 3].filter((n) => document.getElementById(`line-${n}`) && lineAt(n).queryByText('들음'));
const LEFT = /앱 음성을 모두 끝까지 들어야/;

/** 앱이 장면 2를 만든다. 음성을 듣는 것은 첫 시험에서만 보고, 나머지는 장면 영상의 목소리로 둔다. */
const MADE = { clips: [uuid(11), null], generates: true };
type Step = MadeScene['steps'][number];
/** 장면 2의 작업. n 은 몇 번째로 넣은 작업인지다. */
const madeScene = (image: Step['status'], video: Step['status'], values: { sceneNo?: number; n?: number; code?: string | null; imageCode?: string | null; regenerated?: boolean } = {}): MadeScene => {
  const { sceneNo = 2, n = 1, code = null, imageCode = null, regenerated = false } = values;
  return { sceneId: `scene-${sceneNo}`, sceneNo, regenerated, steps: [
    { step: 'IMAGE', jobId: uuid(7000 + sceneNo * 100 + n), status: image, lastErrorCode: imageCode },
    { step: 'VIDEO', jobId: uuid(8000 + sceneNo * 100 + n), status: video, lastErrorCode: code },
  ] };
};
/** 접수해 합성이 장면 2를 기다린다. */
const WAITING = { ...MADE, state: 'RENDER_READY' as const, approved: { ...ALL }, jobs: [render(1, 'WAITING_DEPENDENCY')], progress: [madeScene('READY', 'WAITING_DEPENDENCY')] };
const sceneRow = (sceneNo: number) => within(screen.getByRole('list', { name: '앱이 만드는 장면' })).getByText(`장면 ${sceneNo}`, { selector: 'span.font-medium' }).closest('li')!;
const summary = () => screen.getByText(/앱이 만드는 장면 \d+개 가운데/);

test('앱이 만들 장면을 접수하기 전에 알리고, 음성을 모두 들으면 접수한다', async () => {
  sound();
  const { user, server, sent } = open({ ...SPEECH, ...MADE, next: [madeScene('READY', 'WAITING_DEPENDENCY')] });
  const notice = within((await screen.findByRole('heading', { name: '접수하면 앱이 장면 1개의 그림과 영상을 만듭니다' })).parentElement!);
  expect(notice.getAllByRole('link').map((link) => link.getAttribute('href'))).toEqual(['#scene-2', `/scene-videos?id=${CONTENT_ID}`]);
  for (const text of [/장면마다 한 번만 스스로 다시 만듭니다/, /접수하기 전에 볼 수 없습니다. 완성본을 2차 확인에서/, /시험용 공급사만 씁니다.*2차 확인에서 승인할 수 없습니다/]) notice.getByText(text);
  // 만들 장면은 무엇을 만들지 바로 보이고, 영상을 연결할 길도 둔다
  const scene = within(document.getElementById('scene-2')!);
  scene.getByText('접수하면 앱이 그림을 만들고, 그 그림으로 이 장면의 영상을 만듭니다.');
  expect(scene.getByText('이미지 프롬프트').closest('details')).toBeNull();
  expect(scene.queryByText('연결한 영상이 없습니다.')).toBeNull();
  expect(scene.getByRole('link', { name: '영상을 직접 연결하기' }).getAttribute('href')).toBe(`/scene-videos?id=${CONTENT_ID}`);
  expect(within(document.getElementById('scene-1')!).getByText('이미지 프롬프트').closest('details')).not.toBeNull();
  screen.getByText(/유료 공급사는 부르지 않습니다/);
  expect(screen.queryByText(/외부 공급사를 부르지 않습니다/)).toBeNull();
  expect(screen.getByRole('link', { name: '공급사 계정과 한도 보기' }).getAttribute('href')).toBe('/quotas');
  expect(canApprove()).toBe(false);
  await hearAll(user);
  await user.click(await opener());
  within(group()!).getByText(/장면 2개 가운데 1개\(장면 2\)는 앱이 시험용 공급사로 그림과 영상을 만듭니다/);
  await user.click(submit());
  await waitFor(async () => expect(await status()).toBe('제작 1번이 접수돼 있습니다.'));
  // 해시에 없어 본문에도 없다
  expect(sent().map(({ body }) => Object.keys(body).sort())).toEqual([Object.keys(BODY).sort()]);
  expect(line()).toBe('합성 작업 · 선행 작업 대기');
  screen.getByText('장면 2의 영상 작업이 끝나면 합성을 시작합니다.');
  expect(within(document.getElementById('scene-2')!).queryByText(/접수하면/)).toBeNull();
  expect(screen.queryByRole('heading', { name: /앱이 .*장면 1개/ })).toBeNull();
  expect(server.jobs).toHaveLength(1);
});

test('승인할 수 없는 이유가 있으면 접수하면 만든다는 안내보다 그것을 먼저 보인다', async () => {
  open({ ...MADE, problems: [{ sceneNo: 2, reason: '영상 프롬프트가 비었습니다' }] });
  await screen.findByText(/이유 1개/);
  expect(screen.queryByRole('heading', { name: /앱이 장면 1개/ })).toBeNull();
  expect(screen.getAllByRole('link', { name: '장면 영상 만들기' })).toHaveLength(1);
  expect(screen.queryByText(/앱이 만들던 장면입니다/)).toBeNull();
});

test('한도 화면은 관리자에게만 잇는다', async () => {
  open({ ...MADE, admin: false });
  await screen.findByText('공급사 계정과 한도는 관리자만 볼 수 있습니다.');
  expect(screen.queryByRole('link', { name: '공급사 계정과 한도 보기' })).toBeNull();
});

test('만들 장면이 본 뒤에 달라지면 보내지 않고, 다시 확인해야 보낸다', async () => {
  const { user, server, sent } = open({ clips: [uuid(11), null], problems: [] });
  await user.click(await opener());
  // 해시와 나머지 값은 그대로다
  server.generates = true;
  await user.click(submit());
  await waitFor(async () => expect(await status()).toMatch(/내용이 바뀌어 승인을 보내지 않았습니다.*바뀐 것: 앱이 만들 장면\./));
  expect([sent().length, canApprove()]).toEqual([0, false]);
  await user.click(ack());
  await approve(user);
  await waitFor(() => expect(sent()).toHaveLength(1));
});

test('만들 장면이 줄어든 것도 바뀐 것이고, 앞의 것으로 돌아오면 지운다', async () => {
  const { server } = open(MADE);
  await opener();
  server.generates = false;
  await comeBack();
  await waitFor(async () => expect(await status()).toMatch(/바뀐 것: 앱이 만들 장면\./));
  expect(canApprove()).toBe(false);
  server.generates = true;
  await comeBack();
  await opener();
});

test('만들 장면을 알리지 않는 앞의 서버에서는 지금처럼 승인한다', async () => {
  const { user, server, sent } = open({ old: true });
  await opener();
  expect(screen.queryByText(/앱이 .*만듭니다/)).toBeNull();
  // 새 서버로 바뀌어도 만들 장면이 없으면 같은 것이다
  server.old = false;
  await comeBack();
  await approve(user);
  await waitFor(() => expect(sent()).toHaveLength(1));
});

test('만들 장면인지의 값이 이상하면 없는 것으로 보지 않는다', async () => {
  open({ ...MADE, generates: 'yes' as unknown as boolean });
  await screen.findByText('지금은 승인할 수 있는지 알 수 없습니다.');
  expect(canApprove()).toBe(false);
});

test('합성이 장면을 기다리는 동안 1차 확인 조회 하나로 진행을 보이고, 이어지면 전체를 한 번 읽는다', async () => {
  const { api, server } = await follow(WAITING);
  const asked = () => [REVIEW, CONTENT, JOB].map((route) => api.callsTo(route).length);
  expect([asked(), canApprove()]).toEqual([[1, 1, 1], false]);
  expect(summary().textContent).toBe('앱이 만드는 장면 1개 가운데 0개의 작업이 끝났습니다.');
  const written = vi.fn();
  const watch = new MutationObserver(written);
  watch.observe(summary(), { childList: true, characterData: true, subtree: true });
  server.progress = [madeScene('SUCCEEDED', 'RUNNING')];
  await tick();
  await waitFor(() => expect(sceneRow(2).textContent).toMatch(/그림 · 완료.*영상 · 실행 중/));
  await tick();
  // 전체를 읽지 않고, 낭독할 글은 그대로다
  expect([asked(), written.mock.calls.length]).toEqual([[3, 1, 1], 0]);

  Object.assign(server, { progress: [madeScene('SUCCEEDED', 'SUCCEEDED')], jobs: [render(1, 'READY')] });
  await tick();
  await waitFor(() => expect(line()).toBe('합성 작업 · 실행 대기'));
  expect([asked(), written.mock.calls.length]).toEqual([[5, 2, 3], 1]);
  watch.disconnect();
  await tick();
  // 이제부터는 합성 작업만 묻는다
  expect(asked()).toEqual([5, 2, 4]);
  expect(screen.queryByText(/바뀐 것/)).toBeNull();
});

test('장면이 멈추면 합성이 기다리는 중이어도 이유를 보이고 다시 접수할 수 있다', async () => {
  const { user, api, server, sent } = await follow(WAITING);
  screen.getByText(/바뀐 상태는 이 화면에 저절로 보입니다/);
  Object.assign(server, { remake: true, next: [madeScene('SUCCEEDED', 'READY', { n: 2, regenerated: true })],
    progress: [madeScene('SUCCEEDED', 'FAILED', { code: 'SCENE_GENERATION_FAILED', regenerated: true })] });
  await tick();
  await screen.findByText('장면 2의 작업이 멈춰 합성을 시작하지 못할 수 있습니다.');
  expect(summary().textContent).toBe('앱이 만드는 장면 1개 가운데 0개의 작업이 끝났습니다. 장면 2의 작업은 멈췄습니다.');
  expect(sceneRow(2).textContent).toMatch(/공급사가 만들기를 실패로 끝냈습니다.*한 번을 이미 썼습니다.*오류 코드 SCENE_GENERATION_FAILED/);
  // 다시 접수한 결과는 한 문단에만 있고, 접수하기 전의 설명을 되풀이하지 않는다
  expect((await screen.findByText(/^다시 접수하면 결과가 없는 장면만 새로 만들고/)).textContent)
    .toMatch(/이미 만든 그림과 영상은 다시 만들지 않습니다. 그 뒤에도 장면 2의 작업이 그대로면.*OWNER가.*버튼이 아직 없습니다. 영상을 직접 연결하거나 대본을 고치면 새 제작이 되어/);
  expect((await area()).getAllByText(/다시 접수/)).toHaveLength(2);
  expect((await area()).queryByRole('heading', { name: /앱이/ })).toBeNull();
  within(document.getElementById('scene-2')!).getByText('앱이 그림을 만들고, 그 그림으로 영상을 만드는 장면입니다.');
  expect((await area()).getByText(/^앱이 만드는 장면은 시험용 영상이라/).querySelector('a')?.getAttribute('href')).toBe(`/scene-videos?id=${CONTENT_ID}`);
  expect(screen.queryByText(/저절로 보입니다|바뀐 것/)).toBeNull();
  const reads = [api.callsTo(REVIEW).length, api.callsTo(CONTENT).length];
  expect(reads).toEqual([3, 2]);
  // 다른 곳에서 다시 낼 수 있어 계속 묻지만 전체는 읽지 않는다
  await tick();
  expect([api.callsTo(REVIEW).length, api.callsTo(CONTENT).length]).toEqual([4, 2]);

  await user.click(await opener());
  within(group()!).getByText(/만들고 있는 장면의 작업은 그대로 이어집니다/);
  await user.click(submit());
  await waitFor(() => expect(sent()).toHaveLength(1));
  await waitFor(() => expect(sceneRow(2).textContent).toMatch(/영상 · 실행 대기/));
  expect(line()).toBe('합성 작업 · 선행 작업 대기');
  expect(canApprove()).toBe(false);
});

test('멈춘 장면에 받을 결과가 남아 서버가 그대로 두면 새로 만든 것이 없다고 한다', async () => {
  const { user } = open({ ...WAITING, progress: [madeScene('SUCCEEDED', 'FAILED', { code: 'SCENE_UNAVAILABLE' })] });
  await approve(user);
  await waitFor(async () => expect(await status()).toMatch(/^제작 1번을 그대로 두었고 새로 만든 작업은 없습니다.*OWNER가 그 작업을 다시 내야/));
  expect(screen.queryByText(/접수돼 있습니다/)).toBeNull();
});

test('새로 만들 수 없는 장면은 다시 접수하면 거절된다고 하고, OWNER의 일로 말하지 않는다', async () => {
  open({ ...WAITING, progress: [madeScene('SUCCEEDED', 'FAILED', { code: 'SCENE_FILE_UNREADABLE' })] });
  await screen.findByText(/^그대로 다시 접수하면 장면 2의 만든 파일을 쓸 수 없어 거절됩니다/);
  expect(screen.queryByText(/OWNER/)).toBeNull();
});

test('그대로 둔 제작이 그 사이 무효가 됐으면 이어진다고 하지 않는다', async () => {
  const { user, api, server } = open({ ...WAITING, progress: [madeScene('SUCCEEDED', 'FAILED', { code: 'SCENE_UNAVAILABLE' })] });
  await opener();
  const answer = api.routes[APPROVE]!;
  api.routes[APPROVE] = (init) => {
    const kept = answer(init);
    reapprove(server);
    return kept;
  };
  await approve(user);
  await screen.findByText('앞의 제작을 쓸 수 없습니다');
  expect(await status()).toMatch(/^제작 1번이 접수돼 있습니다/);
});

test('새로 만든 작업도 곧바로 멈췄으면 그대로 두었다고 하지 않는다', async () => {
  const failed = (n: number) => [madeScene('SUCCEEDED', 'FAILED', { n, code: 'BUDGET_EXHAUSTED' })];
  const { user } = open({ ...WAITING, remake: true, progress: failed(1), next: failed(2) });
  await approve(user);
  await waitFor(async () => expect(await status()).toBe('제작 1번이 접수돼 있습니다.'));
  await screen.findByText('장면 2의 작업이 멈춰 합성을 시작하지 못할 수 있습니다.');
});

test('다시 접수해도 취소된 장면만 그대로면 이미 만든 것이라 하고 OWNER의 일로 말하지 않는다', async () => {
  const { user } = open({ ...WAITING, clips: [null, null], progress: [madeScene('SUCCEEDED', 'CANCELLED', { sceneNo: 1 }), madeScene('SUCCEEDED', 'RUNNING')] });
  await opener();
  expect(screen.queryByText(/OWNER/)).toBeNull();
  await approve(user);
  await waitFor(async () => expect(await status()).toMatch(/^제작 1번을 그대로 두었고 새로 만든 작업은 없습니다. 장면 1의 영상은 이미 만들어 합성이 기다리지 않습니다. 나머지 장면이 끝나면 저절로/));
  expect(screen.queryByText(/OWNER/)).toBeNull();
});

test('응답을 잃은 뒤 앞의 답을 다시 받았고 같은 작업이 멈춰 있으면, 다시 누를 때 새 요청으로 보낸다고 한다', async () => {
  const { user, api, server, sent } = open({ ...WAITING, progress: [madeScene('SUCCEEDED', 'FAILED', { code: 'SCENE_UNAVAILABLE' })] });
  await opener();
  const answer = api.routes[APPROVE]!;
  // 서버는 그대로 두기로 답했지만 응답이 오지 않았다
  api.routes[APPROVE] = (init) => {
    server.accept(init);
    return networkError();
  };
  await approve(user);
  await waitFor(async () => expect(await status()).toBe(LOST));
  api.routes[APPROVE] = answer;
  // 그 사이 새로 만들 수 있게 됐어도 같은 키에는 앞의 답이 온다
  Object.assign(server, { remake: true, next: [madeScene('SUCCEEDED', 'READY', { n: 2 })] });
  await approve(user);
  await waitFor(async () => expect(await status()).toBe(
    '제작 1번을 그대로 두었고 새로 만든 작업은 없습니다. 앞에서 보낸 승인의 답을 다시 받은 것일 수 있습니다. 다시 승인하면 새 요청으로 보냅니다.'));
  await approve(user);
  await waitFor(() => expect(sceneRow(2).textContent).toMatch(/영상 · 실행 대기/));
  const [first, second, third] = sent().map(({ key }) => key);
  expect([second === first, third === first]).toEqual([true, false]);
});

test('한 장면이 멈춰도 그림만 끝난 다른 장면의 진행과, 다른 곳에서 다시 낸 것을 저절로 보인다', async () => {
  const stuck = (values: Parameters<typeof madeScene>[2] = {}) => madeScene('SUCCEEDED', 'FAILED', { sceneNo: 1, code: 'SCENE_GENERATION_FAILED', ...values });
  // 그림이 끝났지만 영상 작업이 아직 열리지 않았다
  const { server } = await follow({ ...WAITING, clips: [null, null], progress: [stuck(), madeScene('SUCCEEDED', 'WAITING_DEPENDENCY')] });
  await opener();
  server.progress = [stuck(), madeScene('SUCCEEDED', 'RUNNING')];
  await tick();
  await waitFor(() => expect(sceneRow(2).textContent).toMatch(/영상 · 실행 중/));
  server.progress = [stuck(), madeScene('SUCCEEDED', 'FAILED', { code: 'SCENE_UNAVAILABLE' })];
  await tick();
  await waitFor(() => expect(summary().textContent).toMatch(/장면 1, 2의 작업은 멈췄습니다/));
  // OWNER 가 API 로 다시 냈다
  server.progress = [madeScene('SUCCEEDED', 'READY', { sceneNo: 1 }), madeScene('SUCCEEDED', 'READY')];
  await tick();
  await screen.findByText(/끝나거나 멈출 때까지 다시 접수할 것은 없습니다/);
  expect(canApprove()).toBe(false);
});

test('접수한 뒤 서버가 장면 만들기를 꺼도 접수한 제작은 이어진다고 하고, 영상을 연결하게 하지 않는다', async () => {
  const problems = [{ sceneNo: 2, reason: '장면에 연결한 영상이 없습니다' }];
  const { server } = await follow({ ...WAITING, generates: false, problems });
  screen.getByText(/이미 접수한 제작은 그대로 이어집니다. 그 장면에 영상을 연결하면 이 제작을 쓰지 못합니다/);
  const scene = () => within(document.getElementById('scene-2')!);
  scene().getByText('앱이 그림을 만들고, 그 그림으로 영상을 만드는 장면입니다.');
  expect(scene().queryByText(/연결한 영상이 없습니다/)).toBeNull();
  expect([screen.queryByText(/승인할 수 없습니다/), screen.queryByRole('link', { name: /장면 영상 만들기/ })]).toEqual([null, null]);
  // 그 뒤에 멈추면 다시 켜거나 영상을 연결해야 접수할 수 있다
  server.progress = [madeScene('SUCCEEDED', 'FAILED', { code: 'SCENE_GENERATION_FAILED' })];
  await tick();
  await screen.findByText('지금은 승인할 수 없습니다. 이유 1개');
  screen.getByText(/앱이 만들던 장면입니다. 서버가 장면 만들기를 꺼 두었으면, 서버 관리자가 다시 켠 뒤에도 접수할 수 있습니다/);
  scene().getByText('장면에 연결한 영상이 없습니다');
  expect([canApprove(), screen.queryByText(/그대로 이어집니다/)]).toEqual([false, null]);
  // 새 제작이 될 것이면 앞에서 만들던 장면을 말하지 않는다
  reapprove(server);
  await comeBack();
  await waitFor(() => expect(line()).toBe('앞의 제작을 쓸 수 없습니다'));
  expect(screen.queryByText(/앱이 만들던 장면입니다/)).toBeNull();
});

test('합성 작업을 읽지 못해도 장면의 진행은 보이고, 진행을 다시 읽지 못하면 앞의 것이라고 한다', async () => {
  vi.useFakeTimers({ toFake: ['setInterval', 'clearInterval'] });
  const { api } = (followed = open({ ...WAITING, jobsFail: true }));
  await screen.findByText('합성 작업을 읽지 못해 합성의 상태나 멈춘 이유를 보일 수 없습니다.');
  sceneRow(2);
  const stale = '장면의 진행을 다시 읽지 못했습니다. 아래는 앞에서 읽은 것입니다.';
  expect(screen.queryByText(stale)).toBeNull();
  api.routes[REVIEW] = () => failure(400, 'VALIDATION_FAILED');
  await tick();
  await screen.findByText(stale);
});

test('결과를 대조할 장면은 다시 접수로 이끌지 않고 OWNER의 일이라 한다', async () => {
  const { server } = await follow(WAITING);
  server.progress = [madeScene('SUCCEEDED', 'NEEDS_RECONCILIATION', { code: 'LEASE_EXPIRED' })];
  await tick();
  await waitFor(() => expect(sceneRow(2).textContent).toMatch(/영상 · 결과 대조 필요/));
  expect(sceneRow(2).textContent).toMatch(/다시 접수해도 이 작업은 풀리지 않습니다.*OWNER가.*이 관리 화면에는 그 버튼이 아직 없어/);
  expect(summary().textContent).toMatch(/장면 2의 작업은 결과를 대조해야 합니다\.$/);
  expect([canApprove(), screen.queryByText(/다시 접수하세요|다시 접수하면/)]).toEqual([false, null]);
  // 다시 내면 스스로 이어진다
  server.progress = [madeScene('SUCCEEDED', 'RUNNING', { code: 'LEASE_EXPIRED' })];
  await tick();
  await waitFor(() => expect(sceneRow(2).textContent).toMatch(/영상 · 실행 중/));
  expect(sceneRow(2).textContent).not.toMatch(/LEASE_EXPIRED|OWNER/);
});

test('진행을 다시 읽는 조회는 사람이 본 값을 바꾸지 않고, 바뀐 것은 보내기 전에 알린다', async () => {
  const { user, api, server, sent } = await follow({
    ...WAITING, clips: [null, null], remake: true, progress: [madeScene('SUCCEEDED', 'RUNNING', { sceneNo: 1 }), madeScene('SUCCEEDED', 'FAILED', { code: 'SCENE_GENERATION_FAILED' })],
  });
  await opener();
  Object.assign(server, { brief: '그 사이 고친 설명', clips: [null, uuid(22)], generates: true });
  server.progress = [madeScene('SUCCEEDED', 'SUCCEEDED', { sceneNo: 1 }), server.progress[1]!];
  await tick();
  // 장면의 진행만 새것이다
  await waitFor(() => expect(sceneRow(1).textContent).toMatch(/영상 · 완료/));
  expect([api.callsTo(REVIEW).length, api.callsTo(CONTENT).length]).toEqual([2, 1]);
  screen.getByText('글자를 만든 사람과 까닭을 다룹니다.');
  expect(screen.queryByText(/바뀐 것|그 사이 고친 설명/)).toBeNull();
  await approve(user);
  await waitFor(async () => expect(await status()).toMatch(/승인을 보내지 않았습니다.*바뀐 것: 주제의 설명, 장면 2의 영상, .*앱이 만들 장면/));
  expect(sent()).toHaveLength(0);
});

test('화면이 감춰졌거나 승인을 보내는 동안은 장면의 진행을 묻지 않는다', async () => {
  const { user, api } = await follow({
    ...WAITING, clips: [null, null], remake: true, next: [madeScene('SUCCEEDED', 'RUNNING', { sceneNo: 1 }), madeScene('SUCCEEDED', 'READY', { n: 2 })],
    progress: [madeScene('SUCCEEDED', 'RUNNING', { sceneNo: 1 }), madeScene('SUCCEEDED', 'FAILED', { code: 'SCENE_GENERATION_FAILED' })],
  });
  await tick();
  const asked = () => api.callsTo(REVIEW).length;
  expect(asked()).toBe(2);
  act(() => focusManager.setFocused(false));
  await tick();
  expect(asked()).toBe(2);
  await comeBack();
  // 돌아오면 전체를 읽는 것으로 충분하다
  await waitFor(() => expect(api.callsTo(CONTENT)).toHaveLength(2));
  expect(asked()).toBe(3);
  const release = hold(api, APPROVE);
  await approve(user);
  await waitFor(() => expect(api.callsTo(APPROVE)).toHaveLength(1));
  const before = asked();
  await tick();
  await tick();
  expect(asked()).toBe(before);
  await release();
  await waitFor(() => expect(sceneRow(2).textContent).toMatch(/영상 · 실행 대기/));
});

test('기다리는 사이 제작이 무효가 되거나 다른 사람이 다시 접수하면 전체를 읽어 바로 알린다', async () => {
  const { api, server } = await follow(WAITING);
  const answer = api.routes[CONTENT]!;
  api.routes[CONTENT] = () => failure(400, 'VALIDATION_FAILED');
  Object.assign(server, { jobs: [render(2, 'WAITING_DEPENDENCY'), render(1, 'CANCELLED')], progress: [madeScene('SUCCEEDED', 'RUNNING', { n: 2 })] });
  await tick();
  await screen.findByText(/전체를 다시 읽지 못했습니다/);
  // 새 작업의 장면을 앞 작업의 것으로 보이지 않는다
  expect(sceneRow(2).textContent).toMatch(/그림 · 실행 대기/);
  api.routes[CONTENT] = answer;
  await comeBack();
  await waitFor(() => expect(sceneRow(2).textContent).toMatch(/영상 · 실행 중/));
  reapprove(server);
  await tick();
  await waitFor(() => expect(line()).toBe('앞의 제작을 쓸 수 없습니다'));
  expect(canApprove()).toBe(true);
});

test('장면의 진행을 읽지 못하면 앞의 상태라고 하고, 읽히면 지운다', async () => {
  const { api } = await follow(WAITING);
  const answer = api.routes[REVIEW]!;
  api.routes[REVIEW] = () => failure(400, 'VALIDATION_FAILED');
  await tick();
  await screen.findByText('작업의 지금 상태를 읽지 못했습니다. 아래는 앞에서 읽은 상태입니다.');
  expect(sceneRow(2).textContent).toMatch(/그림 · 실행 대기/);
  api.routes[REVIEW] = answer;
  await tick();
  await waitFor(() => expect(screen.queryByText(/앞에서 읽은 상태입니다/)).toBeNull());
});

test('진행의 답이 이 화면이 아는 모양이 아니면 읽지 못한 것으로 본다', async () => {
  const { server } = await follow(WAITING);
  server.strip = ['problems'];
  // 한 번 더 물은 뒤에 안다
  await turn();
  await screen.findByText(/앞에서 읽은 상태입니다/, {}, { timeout: 3000 });
  expect(sceneRow(2).textContent).toMatch(/그림 · 실행 대기/);
});

test('장면의 진행이 바뀌었는데 전체를 읽지 못하면 그렇게 말하고 더 묻지 않는다', async () => {
  const { api, server } = await follow({ ...WAITING, clips: [null, null], progress: [madeScene('SUCCEEDED', 'RUNNING', { sceneNo: 1 }), madeScene('READY', 'WAITING_DEPENDENCY')] });
  api.routes[CONTENT] = () => failure(400, 'VALIDATION_FAILED');
  server.progress = [madeScene('SUCCEEDED', 'RUNNING', { sceneNo: 1 }), madeScene('FAILED', 'WAITING_DEPENDENCY', { imageCode: 'BUDGET_EXHAUSTED' })];
  await tick();
  await screen.findByText('진행이 바뀌었지만 전체를 다시 읽지 못했습니다. ‘다시 읽기’를 누르세요.');
  expect([screen.queryByText(/저절로 보입니다/), canApprove()]).toEqual([null, false]);
  const asked = api.callsTo(REVIEW).length;
  await tick();
  expect(api.callsTo(REVIEW)).toHaveLength(asked);
});

test.each([[404, 'RESOURCE_NOT_FOUND', '콘텐츠를 볼 수 없습니다'], [409, 'APPROVAL_STALE', '지금은 1차 확인을 할 수 없습니다.']] as const)(
  '진행을 묻다 %i 이면 그만 묻고 전체를 읽어 지금 상태를 말한다', async (code, name, text) => {
    const { api, server } = await follow(WAITING);
    if (code === 409) server.refusal = name;
    else api.routes[CONTENT] = api.routes[REVIEW] = () => failure(code, name);
    await tick();
    await screen.findByText(text);
    const asked = api.callsTo(REVIEW).length;
    await tick();
    expect(api.callsTo(REVIEW)).toHaveLength(asked);
  });

test('장면의 진행이 없는 앞의 서버면 지금처럼 합성 작업을 묻는다', async () => {
  const { api } = await follow({ ...WAITING, old: true, progress: undefined });
  screen.getByText('먼저 끝나야 하는 작업을 기다립니다.');
  expect([screen.queryByText(/앱이 만드는 장면/), canApprove()]).toEqual([null, false]);
  await tick();
  expect([api.callsTo(REVIEW).length, api.callsTo(JOB).length]).toEqual([1, 3]);
});

test.each<[string, Partial<View['server']>]>([
  ['완성본을 반려했다', { state: 'ASSETS_PENDING', made: true, jobs: [render(1, 'SUCCEEDED')] }],
  ['앱 음성이 바뀌었다', { revoiced: true }],
])('같은 제작을 잇지 않으면 앞에서 만든 장면을 쓰지 않는다고 한다: %s', async (_, values) => {
  open({ ...WAITING, progress: [madeScene('SUCCEEDED', 'SUCCEEDED')], ...values });
  await screen.findByText('다시 접수하면 새 제작이 됩니다. 앞의 제작에서 앱이 만든 그림과 영상은 쓰지 않습니다.');
  screen.getByRole('heading', { name: '접수하면 앱이 장면 1개의 그림과 영상을 만듭니다' });
});

test('새 제작이 되면 앱이 앞에서 만든 것을 쓰지 않는다고 하고, 앞의 장면에 할 일을 말하지 않는다', async () => {
  const { server } = open({ ...WAITING, progress: [madeScene('SUCCEEDED', 'FAILED', { code: 'SCENE_GENERATION_FAILED' })] });
  reapprove(server);
  await screen.findByText('다시 접수하면 새 제작이 됩니다. 앞의 제작에서 앱이 만든 그림과 영상은 쓰지 않습니다.');
  expect(summary().textContent).toMatch(/^앞의 제작에서 앱이 만드는 장면/);
  sceneRow(2);
  expect(screen.queryByText(/이미 만든 그림과 영상은|OWNER/)).toBeNull();
});

test('만들 계정이나 한도가 없어 거절되면 공급사 계정의 일이라 하고, 만들 수 없는 장면은 그 장면을 말한다', async () => {
  const { user } = open({ ...MADE, reject: [422, 'VALIDATION_FAILED', [{ path: '/providerAccount', reason: '쓸 수 있는 계정이 없습니다' }, { path: '/scenes/2', reason: '만든 파일을 쓸 수 없습니다' }]] });
  await approve(user);
  await screen.findByText('공급사 계정 · 쓸 수 있는 계정이 없습니다');
  screen.getByText('장면 2 · 만든 파일을 쓸 수 없습니다');
});

test('앱 음성은 안 들은 줄부터 차례로 들려주고, 모두 끝까지 들어야 승인한다', async () => {
  const { played } = sound();
  const { user, sent, api } = open(SPEECH);
  const here = await area();
  await here.findByText(/들어야 승인할 수 있습니다. 남은 줄이 3개입니다/);
  expect(here.getByRole('link', { name: '장면 1의 1번째 줄' }).getAttribute('href')).toBe('#line-1');
  screen.getByText(/연결한 영상과 앱이 이미 만든 음성만 쓰고 외부 공급사를 부르지 않습니다/);
  // 사람이 누르기 전에는 재생하지 않는다
  expect([audio(), played.length]).toEqual([null, 0]);
  lineAt(3).getByText('자막 줄 3');
  lineAt(3).getByText('자막 줄 삼');
  lineAt(3).getByText('3.3초');
  await listen(user, /^처음부터 듣기$/);
  const element = audio();
  expect([element.controls, element.preload]).toEqual([true, 'none']);
  expect(document.getElementById('line-1')!.getAttribute('aria-current')).toBe('true');
  finish();
  expect(document.getElementById('line-1')!.getAttribute('aria-current')).toBeNull();
  expect((await bar()).getByRole('link', { name: '장면 1의 2번째 줄' }).getAttribute('href')).toBe('#line-2');
  finish();
  (await bar()).getByRole('link', { name: '장면 2의 1번째 줄' });
  (await bar()).getByText('앱 음성 3줄 가운데 2줄을 들었습니다.');
  here.getByText(/남은 줄이 1개입니다/);
  expect(canApprove()).toBe(false);
  finish();
  expect(played).toEqual([801, 802, 803].map(src));
  // 줄이 바뀌어도 사람이 누른 재생기를 그대로 쓴다
  expect(audio()).toBe(element);
  expect(heard()).toEqual([1, 2, 3]);
  await user.click(await opener());
  within(group()!).getByText(/영상의 소리 대신 위에서 들은 앱 음성을 씁니다/);
  await user.click(submit());
  await waitFor(async () => expect(await status()).toBe('제작 1번이 접수돼 있습니다.'));
  // 줄 계획의 ID 는 제작의 해시에 들어 있어 따로 보내지 않는다
  expect(sent().map(({ body }) => body)).toStrictEqual([{ ...BODY, lastScriptDecisionId: uuid(303) }]);
  expect(api.callsTo(PLAN)).toHaveLength(3);
  // 다 들은 뒤에는 처음부터 모두 다시 듣는다
  await listen(user, /^처음부터 다시 듣기$/);
  finish();
  expect(played.slice(3)).toEqual([801, 802].map(src));
});

test('한 줄만 들으면 다음 줄로 넘어가지 않고, 이어 들으면 들은 줄을 건너뛴다', async () => {
  const { played } = sound();
  const { user } = open(SPEECH);
  await user.click(await screen.findByRole('button', { name: '장면 1의 2번째 줄 듣기' }));
  finish();
  expect([played, heard()]).toEqual([[src(802)], [2]]);
  expect(canApprove()).toBe(false);
  await listen(user, /^이어서 듣기$/);
  finish();
  expect(played).toEqual([802, 801, 803].map(src));
  expect(canApprove()).toBe(false);
  finish();
  expect(canApprove()).toBe(true);
});

test('탐색해 끝으로 가면 들은 것으로 세지 않고, 처음부터 끝까지 들어야 다음 줄로 간다', async () => {
  const { played } = sound();
  const { user } = open(SPEECH);
  await listen(user);
  load.mockClear();
  finish({ spans: [[0, 0.3], [1, 1.1]] });
  (await bar()).getByText(/건너뛴 부분이 있어 들은 것으로 세지 않았습니다/);
  expect([played, heard()]).toEqual([[src(801)], []]);
  // 앞에서 재생한 구간을 남기면 나머지만 듣고 지나간다
  expect(load).toHaveBeenCalledOnce();
  await listen(user);
  finish();
  expect([played, heard()]).toEqual([[801, 801, 802].map(src), [1]]);
});

test('재생하지 못한 줄은 까닭과 함께 승인을 막고, 다시 열어 끝까지 들어야 푼다', async () => {
  const { played } = sound();
  const { user, api } = open(SPEECH);
  api.routes[bytes(uuid(802))] = () => failure(404, 'RESOURCE_NOT_FOUND');
  await listen(user);
  finish();
  fireEvent.error(audio());
  const here = await bar();
  expect(here.getByRole('status').textContent).toBe('이 줄을 재생하지 못했습니다. 까닭은 그 줄에 있습니다.');
  await lineAt(2).findByText('찾을 수 없습니다');
  lineAt(2).getByText('재생하지 못함');
  expect(lineAt(2).getByRole('link', { name: '내려받기' }).getAttribute('href')).toBe(`${src(802)}?download`);
  // 다른 방법으로 확인했다는 표시로 풀지 않는다
  expect(screen.queryByRole('checkbox')).toBeNull();
  const why = (await area()).getByText(/들어야 승인할 수 있습니다. 재생하지 못한 줄이 1개입니다. 다시 열어 들으세요/);
  expect(within(why).getByRole('link', { name: '장면 1의 2번째 줄' }).getAttribute('href')).toBe('#line-2');
  // 재생기에 둔 초점을 잃지 않게 감추지 않는다
  expect(audio().hidden).toBe(false);
  // 이어 들으면 그 줄을 두고 나머지를 듣는다
  await listen(user);
  finish();
  expect(played).toEqual([801, 802, 803].map(src));
  expect([heard(), canApprove()]).toEqual([[1, 3], false]);
  // 남은 것이 그 줄뿐이면 다시 연다
  await listen(user);
  fireEvent.error(audio());
  api.routes[bytes(uuid(802))] = () => new Response('x', { status: 206 });
  load.mockClear();
  await user.click(screen.getByRole('button', { name: '장면 1의 2번째 줄 다시 열기' }));
  expect([load.mock.calls.length, played.slice(3)]).toEqual([1, [src(802), src(802)]]);
  expect(here.getByRole('status').textContent).toBe('');
  expect(canApprove()).toBe(false);
  finish();
  await opener();
  // 들은 줄도 다시 듣다 재생하지 못하면 막는다
  await listen(user);
  fireEvent.error(audio());
  expect([heard(), canApprove()]).toEqual([[2, 3], false]);
});

test('앞에 듣지 않은 줄이 있어도 재생하지 못한 줄로 먼저 잇는다', async () => {
  sound();
  const { user, api } = open(SPEECH);
  api.routes[bytes(uuid(803))] = () => failure(404, 'RESOURCE_NOT_FOUND');
  await user.click(await screen.findByRole('button', { name: '장면 2의 1번째 줄 듣기' }));
  fireEvent.error(audio());
  const why = (await area()).getByText(/재생하지 못한 줄이 1개입니다/);
  expect(within(why).getByRole('link').getAttribute('href')).toBe('#line-3');
});

test('바뀐 앱 음성을 읽지 못했으면 위의 새 내용을 확인하라고 하지 않고, 읽은 뒤 듣게 한다', async () => {
  sound();
  const { user, server, sent } = open(SPEECH);
  await hearAll(user);
  await user.click(await opener());
  Object.assign(server, { track: uuid(902), lines: [lineOf(1, 'scene-1'), lineOf(2, 'scene-2', 812)], planFail: true });
  await user.click(submit());
  await waitFor(async () => expect(await status()).toBe(
    `확인하는 사이 내용이 바뀌어 승인을 보내지 않았습니다. 앞에서 본 것과 다릅니다. 바뀐 것: 앱 음성.${UNREAD_PLAN}${NOT_YET}`));
  expect([sent().length, screen.queryByRole('checkbox'), audio()]).toEqual([0, null, null]);
  server.planFail = false;
  await user.click(screen.getByRole('button', { name: '다시 읽기' }));
  await waitFor(async () => expect(await status()).toMatch(/바뀐 것: 앱 음성. 위의 새 내용을 확인하세요\.$/));
  expect([ack().disabled, heard()]).toEqual([true, [1]]);
});

test('거절된 뒤 앱 음성을 읽지 못했으면 다시 읽은 내용을 확인하라고 하지 않는다', async () => {
  sound();
  const { user, api, server } = open(SPEECH);
  await hearAll(user);
  await user.click(await opener());
  api.routes[APPROVE] = () => {
    server.planFail = true;
    return failure(409, 'APPROVAL_STALE');
  };
  await user.click(submit());
  await screen.findByText(/내용이 바뀌었거나.*다시 읽은 뒤 확인하세요/);
  expect(screen.queryByText(/다시 읽은 내용을 확인하세요/)).toBeNull();
});

test('재생이 실패한 까닭을 가려, 브라우저가 막은 것은 다시 누르게 하고 멈춘 것은 알리지 않는다', async () => {
  const { answer } = sound();
  const { user, api } = open(SPEECH);
  api.routes[bytes(uuid(801))] = () => new Response('x', { status: 206 });
  answer.play = refuse('NotAllowedError');
  await listen(user);
  await (await bar()).findByText('브라우저가 재생을 막았습니다. 다시 누르세요.');
  // 브라우저의 재생 버튼으로 다시 재생해도 지난 안내를 지운다
  fireEvent.play(audio());
  expect((await bar()).getByRole('status').textContent).toBe('');
  answer.play = refuse('AbortError');
  await listen(user);
  expect((await bar()).getByRole('status').textContent).toBe('');
  expect(lineAt(1).queryByText('재생하지 못함')).toBeNull();
  answer.play = refuse('NotSupportedError');
  await listen(user);
  await lineAt(1).findByText(/파일은 받을 수 있습니다. 받다가 끊겼거나 이 브라우저가 재생하지 못하는 형식일 수 있습니다/);
  lineAt(1).getByText('재생하지 못함');
});

test('장면 영상과 앱 음성은 하나씩만 울리고, 정보만 읽힌 영상은 아무것도 멈추지 않는다', async () => {
  const { pause } = sound();
  const { user } = open(SPEECH);
  await listen(user);
  fireEvent.play(audio());
  expect(pause.mock.contexts).toEqual([video(1), video(2)]);
  pause.mockClear();
  fireEvent.loadedMetadata(video(1));
  expect(pause).not.toHaveBeenCalled();
  fireEvent.play(video(2));
  expect(pause.mock.contexts).toEqual([video(1), audio()]);
  cleanup();
  pause.mockClear();
  open();
  await opener();
  fireEvent.play(video(1));
  expect(pause.mock.contexts).toEqual([video(2)]);
});

test.each<[string, number, End, 'HEARD' | 'SKIPPED' | 'BROKEN']>([
  ['긴 줄에서 0.2초가 모자란다', 60000, { duration: 60, spans: [[0, 59.8]] }, 'HEARD'],
  ['긴 줄에서 0.3초를 건너뛰었다', 60000, { duration: 60, spans: [[0, 30], [30.3, 60]] }, 'SKIPPED'],
  ['짧은 줄에서 0.09초가 모자란다', 400, { duration: 0.4, spans: [[0, 0.31]] }, 'HEARD'],
  ['짧은 줄에서 0.11초를 건너뛰었다', 400, { duration: 0.4, spans: [[0, 0.1], [0.21, 0.4]] }, 'SKIPPED'],
  ['파일의 길이가 0.2초 짧다', 20000, { duration: 19.8 }, 'HEARD'],
  ['파일을 받다가 0.3초 앞에서 끊겼다', 20000, { duration: 19.7 }, 'BROKEN'],
  ['짧은 파일을 받다가 끊겼다', 400, { duration: 0.25 }, 'BROKEN'],
  ['길이를 모른다', 400, { duration: NaN, spans: [[0, 0.4]] }, 'BROKEN'],
  ['소리를 껐다', 400, { duration: 0.4, muted: true }, 'SKIPPED'],
  ['소리를 0 으로 줄였다', 400, { duration: 0.4, volume: 0 }, 'SKIPPED'],
])('끝까지 들었는지 재생한 구간과 서버가 잰 길이로 가린다: %s', async (_, durationMs, end, expected) => {
  sound();
  const { user } = open({ ...SPEECH, lines: [{ ...lineOf(1, 'scene-1'), audio: { assetId: uuid(801), durationMs } }] });
  await listen(user);
  finish(end);
  expect(heard()).toEqual(expected === 'HEARD' ? [1] : []);
  expect(lineAt(1).queryByText('재생하지 못함') !== null).toBe(expected === 'BROKEN');
  const here = (await bar()).getByRole('status').textContent;
  expect(here).toMatch({ HEARD: /^$/, SKIPPED: end.spans ? /^건너뛴 부분이 있어/ : /^소리가 꺼져 있어 .*소리를 켜고/, BROKEN: /^이 줄을 재생하지 못했습니다/ }[expected]);
  expect(canApprove()).toBe(expected === 'HEARD');
});

test('이미 들은 줄은 다시 듣다 건너뛰거나 소리를 꺼도 알리지 않고 다음 줄로 간다', async () => {
  const { played } = sound();
  const { user } = open(SPEECH);
  await hearAll(user);
  await listen(user, /^처음부터 다시 듣기$/);
  finish({ spans: [[0, 0.1]] });
  finish({ muted: true });
  expect((await bar()).getByRole('status').textContent).toBe('');
  expect([played.slice(3), heard()]).toEqual([[801, 802, 803].map(src), [1, 2, 3]]);
});

test('줄이 바뀌면 같은 음성 파일이라도 처음부터 듣고, 멈춘 줄은 그 자리에서 이어 듣는다', async () => {
  const { played } = sound();
  const { user } = open({ ...SPEECH, lines: [lineOf(1, 'scene-1'), lineOf(2, 'scene-1', 801), lineOf(3, 'scene-2')] });
  await listen(user);
  expect(load).toHaveBeenCalledOnce();
  await listen(user, /^이어서 듣기$/);
  await user.click(screen.getByRole('button', { name: '장면 1의 1번째 줄 듣기' }));
  expect(load).toHaveBeenCalledOnce();
  await user.click(screen.getByRole('button', { name: '장면 1의 2번째 줄 듣기' }));
  expect([load.mock.calls.length, played]).toEqual([2, [801, 801, 801, 801].map(src)]);
  // 아직 안 들은 지금 줄부터 잇는다
  await listen(user, /^이어서 듣기$/);
  expect([load.mock.calls.length, document.querySelector('li[aria-current]')!.id]).toEqual([2, 'line-2']);
  finish();
  finish();
  finish();
  expect([played.slice(5), heard()]).toEqual([[803, 801].map(src), [1, 2, 3]]);
  // 첫 줄을 듣다 멈췄어도 처음부터 다시 듣는다
  load.mockClear();
  await listen(user, /^처음부터 다시 듣기$/);
  await listen(user, /^처음부터 다시 듣기$/);
  expect(load).toHaveBeenCalledTimes(2);
});

test('승인할 수 없는 사람에게는 들어야 승인할 수 있다고 하지 않는다', async () => {
  sound();
  const { user } = open({ ...SPEECH, reject: [403, 'CHANNEL_ACCESS_DENIED'] });
  await hearAll(user);
  await approve(user);
  await screen.findByText(/1차 확인은 근거와 대본을 모두 승인할 수 있는 REVIEWER 이상만/);
  await listen(user);
  fireEvent.error(audio());
  lineAt(1).getByText('재생하지 못함');
  expect(screen.queryByText(LEFT)).toBeNull();
  cleanup();
  const { server } = open({ ...SPEECH, archivedAt: '2026-12-01T00:00:00Z' });
  await screen.findByText(/복원하기 전에는 승인할 수 없습니다/);
  await bar();
  expect(screen.queryByText(LEFT)).toBeNull();
  // 바뀐 음성은 들어야 확인했다고 표시할 수 있어 그 까닭은 보인다
  Object.assign(server, { track: uuid(902), lines: [lineOf(1, 'scene-1', 811)] });
  await comeBack();
  const why = await screen.findByText(/들어야 바뀐 내용을 확인했다고 표시할 수 있습니다/);
  expect([ack().disabled, ack().getAttribute('aria-describedby')]).toEqual([true, why.id]);
});

const UNREAD_PLAN = '들려줄 앱 음성을 읽지 못했습니다. 다시 읽으세요.';
const OTHER_PLAN = '읽은 앱 음성이 이 제작의 음성과 맞지 않아 들려주지 못합니다. 읽는 사이 바뀌었을 수 있으니 다시 읽으세요.';
const NOT_YET = ' 그 전에는 승인할 수 없습니다.';

test('줄 계획이 승인할 음성과 다르면 한 번만 더 읽고, 그래도 다르면 들려주지 않고 막는다', async () => {
  sound();
  const { user, server, api } = open({ ...SPEECH, planTrack: uuid(902) });
  await waitFor(async () => expect(await status()).toBe(OTHER_PLAN + NOT_YET));
  expect(api.callsTo(PLAN)).toHaveLength(2);
  expect([audio(), screen.queryByRole('group', { name: '앱 음성 듣기' }), canApprove()]).toEqual([null, null, false]);
  expect(screen.queryByText(LEFT)).toBeNull();
  server.planTrack = null;
  await user.click(screen.getByRole('button', { name: '다시 읽기' }));
  await hearAll(user);
  await opener();
  // 앞에서 읽지 못한 것을 바뀐 것으로 알리지 않는다
  expect(screen.queryByText(/바뀐 것/)).toBeNull();
  expect(api.callsTo(PLAN)).toHaveLength(3);
});

test('읽는 사이 앱 음성이 바뀌었으면 다시 읽은 것으로 들려준다', async () => {
  sound();
  const { api, server } = open(SPEECH);
  const answer = api.routes[REVIEW]!;
  api.routes[REVIEW] = (init) => {
    const before = answer(init);
    server.track = uuid(902);
    return before;
  };
  await bar();
  expect(api.callsTo(PLAN)).toHaveLength(2);
  expect(await status()).toBe('');
});

test('줄 계획을 읽지 못하면 막고 다시 읽게 하며, 들은 줄은 그대로 둔다', async () => {
  sound();
  const { user, server, api } = open(SPEECH);
  await listen(user);
  finish();
  server.planFail = true;
  await comeBack();
  await waitFor(async () => expect(await status()).toBe(UNREAD_PLAN + NOT_YET));
  expect(api.callsTo(PLAN)).toHaveLength(2);
  expect(canApprove()).toBe(false);
  server.planFail = false;
  await user.click(screen.getByRole('button', { name: '다시 읽기' }));
  await bar();
  expect(heard()).toEqual([1]);
  await hearAll(user, 2);
  await opener();
});

test.each<[string, Partial<View['server']>]>([
  ['음성이 없는 줄이 있다', { lines: [lineOf(1, 'scene-1'), lineOf(2, 'scene-2', null)] }],
  ['줄이 없다', { lines: [] }],
  ['줄이 목록이 아니다', { lines: null as never }],
  ['다른 대본의 장면이다', { lines: [lineOf(1, 'scene-1'), lineOf(2, 'scene-9')] }],
  ['음성의 ID 가 ID 가 아니다', { lines: [{ ...lineOf(1, 'scene-1'), audio: { assetId: '../auth', durationMs: 1 } }] }],
  ['음성의 길이가 없다', { lines: [{ ...lineOf(1, 'scene-1'), audio: { assetId: uuid(801) } as never }] }],
  ['음성의 필드가 없다', { lines: [{ ...lineOf(1, 'scene-1'), audio: undefined as never }] }],
  ['자막이 없다', { lines: [{ ...lineOf(1, 'scene-1'), displayText: null as never }] }],
  ['읽은 문구가 없다', { lines: [{ ...lineOf(1, 'scene-1'), spokenText: undefined as never }] }],
  ['저장한 줄 계획이 없는데 승인할 수 없는 이유도 없다', { track: null }],
])('들려줄 수 없는 줄 계획이면 승인할 수 없다: %s', async (_, values) => {
  open({ ...SPEECH, ...values });
  await waitFor(async () => expect(await status()).toBe(OTHER_PLAN + NOT_YET));
  expect([audio(), canApprove()]).toEqual([null, false]);
});

test('줄 계획을 믿을 수 없는 것을 앞서 내린 결정을 확인하지 못한 것으로 말하지 않는다', async () => {
  open({ ...SPEECH, approved: { topic: true, script: false, production: false }, planFail: true });
  await waitFor(async () => expect(await status()).toBe(UNREAD_PLAN + NOT_YET));
  screen.getByText('이 버전에는 아직 승인이나 반려가 없습니다.');
  expect(screen.queryByText(/앞서 내린 결정을 확인하지 못했습니다/)).toBeNull();
});

test('줄 계획의 ID 가 없으면 앱 음성을 쓰는 제작만 승인할 수 있는지 모른다고 한다', async () => {
  open({ ...SPEECH, strip: ['narrationTrackId'] });
  await screen.findByText('지금은 승인할 수 있는지 알 수 없습니다.');
  cleanup();
  open({ strip: ['narrationTrackId'] });
  await opener();
});

test('확인하는 사이 앱 음성이 바뀌면 보내지 않고, 바뀐 줄만 다시 들은 뒤 확인받는다', async () => {
  const { played } = sound();
  const { user, server, sent } = open(SPEECH);
  await hearAll(user);
  await user.click(await opener());
  Object.assign(server, { track: uuid(902), revoiced: true, lines: [lineOf(1, 'scene-1'), { ...lineOf(2, 'scene-1', 812), spokenText: '자막 줄 이' }, lineOf(3, 'scene-2')] });
  await user.click(submit());
  await waitFor(async () => expect(await status()).toBe(
    '확인하는 사이 내용이 바뀌어 승인을 보내지 않았습니다. 앞에서 본 것과 다릅니다. 바뀐 것: 앱 음성. 위의 새 내용을 확인하세요.'));
  expect([sent().length, heard()]).toEqual([0, [1, 3]]);
  within(screen.getByRole('region', { name: '제작' })).getByText('바뀜');
  const why = (await area()).getByText(/들어야 바뀐 내용을 확인했다고 표시할 수 있습니다. 남은 줄이 1개입니다/);
  expect([ack().disabled, ack().getAttribute('aria-describedby')]).toEqual([true, why.id]);
  await listen(user);
  finish();
  expect(played.slice(3)).toEqual([src(812)]);
  expect([ack().disabled, ack().getAttribute('aria-describedby'), canApprove()]).toEqual([false, null, false]);
  await user.click(ack());
  await approve(user);
  await waitFor(() => expect(sent()).toHaveLength(1));
  expect(sent()[0]!.body.productionHash).toBe(hash('d1112e'));
});

test('듣던 줄이 새 줄 계획에 없으면 멈추고, 그대로인 줄은 이어서 듣는다', async () => {
  const { played } = sound();
  const { user, server } = open(SPEECH);
  await listen(user);
  finish();
  const element = audio();
  // 듣는 줄은 그대로이고 다음 줄만 바뀐다
  Object.assign(server, { track: uuid(902), lines: [lineOf(1, 'scene-1'), lineOf(2, 'scene-1'), lineOf(3, 'scene-2', 813)] });
  await comeBack();
  await waitFor(() => screen.getByText(/바뀐 것: 앱 음성\./));
  expect(audio()).toBe(element);
  finish();
  expect(played).toEqual([801, 802, 813].map(src));
  Object.assign(server, { track: uuid(903), lines: [lineOf(1, 'scene-1'), lineOf(2, 'scene-1'), lineOf(3, 'scene-2', 823)] });
  await comeBack();
  await waitFor(() => expect(audio()).toBeNull());
  expect([heard(), canApprove()]).toEqual([[1, 2], false]);
});

test('같은 음성이라도 줄이 다르거나 글이 바뀌었으면 따로 듣는다', async () => {
  sound();
  const { user, server } = open({ ...SPEECH, lines: [lineOf(1, 'scene-1'), lineOf(2, 'scene-1'), lineOf(3, 'scene-2', 801)] });
  await listen(user);
  finish();
  finish();
  expect(heard()).toEqual([1, 2]);
  Object.assign(server, { track: uuid(902), lines: [lineOf(1, 'scene-1'), { ...lineOf(2, 'scene-1'), displayText: '고친 자막' }, lineOf(3, 'scene-2', 801)] });
  await comeBack();
  await screen.findByText('고친 자막');
  expect(heard()).toEqual([1]);
});

test('보내기 직전에 읽은 줄 가운데 듣지 않은 것이 있으면 보내지 않는다', async () => {
  sound();
  const { user, server, sent } = open(SPEECH);
  await hearAll(user);
  await user.click(await opener());
  // 줄 계획의 ID 가 같아도 들은 음성과 다르면 믿지 않는다
  server.lines = [lineOf(1, 'scene-1'), lineOf(2, 'scene-1', 812), lineOf(3, 'scene-2')];
  await user.click(submit());
  await waitFor(async () => expect(await status()).toBe('확인하는 사이 승인할 수 없게 되어 보내지 않았습니다.'));
  expect([sent().length, canApprove(), group()]).toEqual([0, false, null]);
});

test('이미 접수된 제작이면 듣지 않아도 되지만 들을 수는 있다', async () => {
  const { played } = sound();
  const { user, server } = open({ ...RUNNING, voiceSource: 'APP_SPEECH', track: uuid(901) });
  await screen.findByRole('region', { name: '접수된 제작' });
  await listen(user);
  finish();
  expect(played).toEqual([801, 802].map(src));
  expect(screen.queryByText(LEFT)).toBeNull();
  server.planFail = true;
  await comeBack();
  await waitFor(async () => expect(await status()).toBe(UNREAD_PLAN));
});

test('접수한 뒤 앱 음성이 바뀌었으면 앞의 제작이 유효해도 새 음성을 듣고 다시 접수하게 한다', async () => {
  sound();
  const { user, server, sent } = open({ ...RUNNING, voiceSource: 'APP_SPEECH', track: uuid(901) });
  await screen.findByRole('region', { name: '접수된 제작' });
  Object.assign(server, { track: uuid(902), revoiced: true, lines: [lineOf(1, 'scene-1', 811), lineOf(2, 'scene-2')] });
  await comeBack();
  await waitFor(async () => expect(await status()).toMatch(/바뀐 것: 앱 음성, 이미 승인된 대상\./));
  screen.getByText(/이 작업은 앞에서 확인한 음성으로 완성본을 만듭니다. 지금 음성으로 만들려면 이 화면에서 지금 내용을 확인하고 다시 접수하세요/);
  await hearAll(user, 2);
  await user.click(ack());
  await approve(user);
  await waitFor(async () => expect(await status()).toBe('제작 2번이 접수돼 있습니다.'));
  expect(sent()).toHaveLength(1);
});

test('접수가 꺼졌거나 다른 까닭이 있으면 그것을 먼저 말하고, 음성은 들을 수 있게 둔다', async () => {
  const { played } = sound();
  const { user, server } = open({ ...SPEECH, enabled: false });
  await bar();
  expect(await status()).toBe(OFF);
  expect(screen.queryByText(LEFT)).toBeNull();
  Object.assign(server, { enabled: true, problems: [{ sceneNo: null, reason: '보류하거나 반려한 주제입니다' }] });
  await comeBack();
  await screen.findByText(/이유 1개/);
  expect(screen.queryByText(LEFT)).toBeNull();
  // 음성이 모두 있으면 음성을 만들라고 하지 않는다
  expect(screen.queryByText(/앱 음성을 만드는 화면/)).toBeNull();
  await listen(user);
  expect(played).toEqual([src(801)]);
});

test('음성이 빠진 줄은 그 장면에 보이고, 음성을 만드는 화면이 아직 없다고 한다', async () => {
  const { played } = sound();
  const { user, api } = open({
    ...SPEECH, lines: [lineOf(1, 'scene-1', null), lineOf(2, 'scene-1'), lineOf(3, 'scene-2')], problems: [{ sceneNo: 1, reason: '자막 1: 음성이 없습니다' }],
  });
  await bar();
  expect(api.callsTo(PLAN)).toHaveLength(1);
  lineAt(1).getByText('음성이 없습니다.');
  expect(lineAt(1).queryByRole('button')).toBeNull();
  const here = await area();
  here.getByText(/앱 음성을 만드는 화면은 아직 없습니다. 장면 영상의 목소리를 쓰려면.*대본을 다시 승인해야 합니다/);
  here.getByText('영상이 이유이면 장면 영상 만들기에서 연결하세요.');
  expect(here.queryByRole('link', { name: /발음 사전/ })).toBeNull();
  expect(here.queryByRole('link', { name: '콘텐츠 화면에서 대본 승인하기' })).toBeNull();
  expect(screen.queryByText(LEFT)).toBeNull();
  await listen(user);
  finish();
  finish();
  expect(played).toEqual([802, 803].map(src));
  (await bar()).getByText('앱 음성 2줄 가운데 2줄을 들었습니다.');
  expect(canApprove()).toBe(false);
});

test('줄의 글 때문에 줄 계획을 만들지 못했으면 대본이나 발음 사전을 고치게 하고, 음성을 만들라고 하지 않는다', async () => {
  const { server, api } = open({ ...SPEECH, track: null, problems: [{ sceneNo: 2, reason: '줄 1: 읽을 글자나 숫자가 없습니다' }] });
  const here = await area();
  here.getByText('줄의 글이나 읽는 문구가 이유이면 대본이나 발음 사전을 고치세요.');
  const link = here.getByRole('link', { name: '발음 사전 열기 (새 창)' });
  expect([link.getAttribute('href'), link.getAttribute('target')]).toEqual([`/channels/pronunciation?id=${CHANNEL_ID}`, '_blank']);
  expect(screen.queryByText(/앱 음성을 만드는 화면/)).toBeNull();
  expect([await status(), api.callsTo(PLAN).length]).toEqual(['', 0]);
  // 만든 적이 없으면 제작 전체의 이유로 온다
  server.problems = [{ sceneNo: null, reason: '승인한 대본을 지금 발음 사전으로 읽은 음성이 없습니다' }];
  await comeBack();
  await here.findByText(/앱 음성을 만드는 화면은 아직 없습니다/);
  expect(here.queryByRole('link', { name: /발음 사전/ })).toBeNull();
});

test('빠졌던 음성이 생기면 바뀐 것으로 알리고 그 줄을 듣게 한다', async () => {
  sound();
  const { user, server } = open({ ...SPEECH, lines: [lineOf(1, 'scene-1', null), lineOf(2, 'scene-2')], problems: [{ sceneNo: 1, reason: '자막 1: 음성이 없습니다' }] });
  await hearAll(user, 1);
  Object.assign(server, { lines: [lineOf(1, 'scene-1'), lineOf(2, 'scene-2')], problems: [], revoiced: true });
  await comeBack();
  await waitFor(async () => expect(await status()).toMatch(/바뀐 것: 앱 음성이나 연결한 영상의 크기나 길이, 승인할 수 없는 이유\./));
  await user.click(ack());
  (await area()).getByText(/남은 줄이 1개입니다/);
  expect(canApprove()).toBe(false);
  await hearAll(user, 1);
  await opener();
});

test('앱 음성을 쓰는 제작의 대본을 아직 승인하지 않았으면 대본 승인으로 잇고, 줄 계획은 읽지 않는다', async () => {
  const { api } = open({ voiceSource: 'APP_SPEECH', problems: [{ sceneNo: null, reason: '대본을 먼저 승인하고 음성을 만들어야 합니다' }, { sceneNo: 1, reason: '연결한 영상이 없습니다' }] });
  const here = await area();
  here.getByText(/앱 음성은 승인한 대본으로 만듭니다/);
  expect(here.getByRole('link', { name: '콘텐츠 화면에서 대본 승인하기' }).getAttribute('href')).toBe(`/contents/view?id=${CONTENT_ID}`);
  expect(here.getByText(/앱 음성을 만드는 화면은 아직 없습니다/).textContent).not.toMatch(/다시 승인/);
  expect(here.queryByRole('link', { name: /발음 사전/ })).toBeNull();
  expect(await status()).toBe('');
  expect(api.callsTo(PLAN)).toHaveLength(0);
});

test('장면 영상의 목소리를 쓰면 승인할 수 없는 이유에 앱 음성의 할 일을 적지 않는다', async () => {
  open({ approved: { topic: true, script: true, production: false }, problems: [{ sceneNo: null, reason: '보류한 주제입니다' }, { sceneNo: 1, reason: '영상이 없습니다' }] });
  const here = await area();
  await here.findByText(/이유 2개/);
  expect(here.queryByText(/앱 음성/)).toBeNull();
  expect(here.queryByRole('link', { name: /발음 사전/ })).toBeNull();
});

test('장면 영상의 목소리를 쓰면 줄 계획을 읽지 않고 들을 것도 없다', async () => {
  const { user, api } = open({ track: uuid(901) });
  await opener();
  screen.getByText(/연결한 영상만 쓰고/);
  await approve(user);
  await waitFor(async () => expect(await status()).toBe('제작 1번이 접수돼 있습니다.'));
  expect(api.callsTo(PLAN)).toHaveLength(0);
  expect(screen.queryByRole('group', { name: '앱 음성 듣기' })).toBeNull();
  // 이미 접수했으면 한도를 쓸 것처럼 말하지 않는다
  expect(screen.queryByRole('region', { name: '한도와 비용' })).toBeNull();
});

test('앱 음성을 쓰는 제작도 영상이 바뀌면 영상만 바뀌었다고 한다', async () => {
  const { server } = open(SPEECH);
  await bar();
  server.clips = [uuid(13), uuid(12)];
  await comeBack();
  await waitFor(async () => expect(await status()).toMatch(/바뀐 것: 장면 1의 영상\./));
  expect((await area()).getByText(LEFT).textContent).toMatch(/들어야 승인할 수 있습니다/);
});
