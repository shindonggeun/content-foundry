import { focusManager } from '@tanstack/react-query';
import { act, cleanup, fireEvent, screen, waitFor, within } from '@testing-library/react';
import type { UserEvent } from '@testing-library/user-event';
import { afterEach, beforeEach, expect, test, vi } from 'vitest';
import type { ErrorCode } from '@/api/client';
import type { ContentState } from '@/api/contents';
import type { FinalReview, FinalVideoApproval } from '@/api/final-review';
import type { components } from '@/api/schema.gen';
import { FinalReviewView } from '@/jobs/final-review';
import { CONTENT_ID, TOPIC_ID, withScript } from './content-helpers';
import { CHANNEL_ID, channel, failure, networkError, renderApp, reply, session, stubApi } from './helpers';

let search = `id=${CONTENT_ID}`;
vi.mock('next/navigation', () => ({ usePathname: () => '/contents/final-review', useSearchParams: () => new URLSearchParams(search) }));
const load = vi.fn();
beforeEach(() => {
  search = `id=${CONTENT_ID}`;
  vi.spyOn(HTMLMediaElement.prototype, 'load').mockImplementation(load);
});
afterEach(() => {
  cleanup();
  load.mockReset();
  vi.restoreAllMocks();
  focusManager.setFocused(undefined);
});

const uuid = (n: number) => `00000000-0000-4000-8000-${String(n).padStart(12, '0')}`;
const hash = (letter: string) => letter.repeat(64);
const CONTENT = `GET /api/v1/contents/${CONTENT_ID}`;
const REVIEW = `${CONTENT}/final-review`;
const CHANNELS = 'GET /api/v1/channels';
const ARCHIVED = `${CHANNELS}?archived=true`;
const decideAt = (n: number) => `POST /api/v1/renders/${uuid(100 + n)}/approvals`;
const bytes = (n: number) => `/api/v1/assets/${uuid(200 + n)}/content`;
const SECONDS = 45;

type Problems = FinalReview['problems'];
type Last = FinalReview['lastDecision'];
/** n 번째 제작의 완성본. */
const videoOf = (n: number, subjectHash = hash('a')) => ({
  renderId: uuid(100 + n), productionId: uuid(300 + n), productionNo: n, revisionId: uuid(400), revisionNo: 3, assetId: uuid(200 + n),
  sha256: hash('f'), sizeBytes: 9_000_000, durationMs: SECONDS * 1000, createdAt: '2026-12-01T03:00:00Z', subjectHash,
});
const lastOf = (decision: FinalVideoApproval['decision'], values: Partial<NonNullable<Last>> = {}): NonNullable<Last> => ({
  approvalId: uuid(500), subjectId: uuid(102), subjectVersion: 2, subjectHash: hash('a'), decision, decidedAt: '2026-12-02T03:00:00Z', notes: null, ...values,
});
const RIGHTS = '완성본에 쓴 영상의 이용 권리를 아직 확인하지 않았습니다. 공개해도 되는 영상인지 확인해야 승인할 수 있습니다';
const RECORDS = '완성본에 넣은 음악이나 효과음의 권리 기록';
const keyOf = (init: RequestInit) => new Headers(init.headers).get('Idempotency-Key');

const start = () => ({
  state: 'REVIEW_REQUIRED' as ContentState, archivedAt: null as string | null, video: videoOf(2) as FinalReview['video'], last: null as Last, problems: [] as Problems,
  /** 채널에서의 내 역할. 이전 API 는 주지 않는다. */
  role: undefined as components['schemas']['ChannelRole'] | undefined,
  /** 2차 확인이 없거나(NONE) 조회만 있던(READ_ONLY) 서버다. */
  old: null as 'NONE' | 'READ_ONLY' | null,
  /** 다음 결정을 이 오류로 거절한다. */
  reject: null as [number, ErrorCode, { path: string; reason: string }[]?] | null,
  /** 응답을 잃는다. STORED 면 저장한 뒤다. */
  lost: null as 'STORED' | 'DROPPED' | null,
  answers: new Map<string | null, () => Response>(), saved: 0,
});

/** 접수를 서버처럼 한다. 같은 키에는 처음의 답을 다시 주고, 상태, 본 값, 마지막 결정, 이유의 순서로 판정한다. */
function open(values: Partial<ReturnType<typeof start>> = {}) {
  const server = { ...start(), ...values };
  const decide = (init: RequestInit) => {
    const answered = server.answers.get(keyOf(init));
    if (answered) return answered();
    if (server.reject) return failure(...server.reject);
    const body = JSON.parse(String(init.body)) as FinalVideoApproval;
    const { video, last, problems } = server;
    if (server.archivedAt || server.state !== 'REVIEW_REQUIRED') return failure(409, 'CONTENT_STATE_CONFLICT');
    if (body.subjectVersion !== video!.productionNo || body.subjectHash !== video!.subjectHash || body.lastDecisionId !== (last?.approvalId ?? null)) return failure(409, 'APPROVAL_STALE');
    if (body.decision === 'APPROVE' && problems.length > 0) return failure(422, 'UNPROCESSABLE_REQUEST', [{ path: '/scenes/2', reason: problems[0]!.reason }]);
    const saved = lastOf(body.decision, { approvalId: uuid(600 + ++server.saved), subjectHash: body.subjectHash, notes: body.notes ?? null });
    Object.assign(server, { last: saved, state: body.decision === 'APPROVE' ? 'APPROVED' : 'ASSETS_PENDING' });
    // 접수의 답에는 메모가 없다
    const answer = () => reply(201, { ...saved, notes: undefined });
    server.answers.set(keyOf(init), answer);
    return answer();
  };
  const api = stubApi({
    'GET /api/v1/auth/session': () => reply(200, session()),
    [CHANNELS]: () => reply(200, { items: [{ ...channel('history'), channelId: CHANNEL_ID, myRole: server.role }], nextCursor: null }),
    [CONTENT]: () => reply(200, withScript('한글은 누가 만들었나', { state: server.state, archivedAt: server.archivedAt })),
    [REVIEW]: () => {
      const { state, video, last, problems, old } = server;
      if (old === 'NONE') return failure(404, 'RESOURCE_NOT_FOUND');
      return reply(200, { contentId: CONTENT_ID, state, video, ...(old === null && { lastDecision: last }), problems });
    },
    ...Object.fromEntries([1, 2, 3].map((n) => [decideAt(n), (init: RequestInit) => {
      if (server.lost === 'DROPPED') return networkError();
      const answer = decide(init);
      return server.lost ? networkError() : answer;
    }])),
  });
  const app = renderApp(<FinalReviewView />);
  return {
    ...app, api, server,
    sent: () => [1, 2, 3].flatMap((n) => api.callsTo(decideAt(n))).map(({ init }) => ({
      key: keyOf(init), csrf: new Headers(init.headers).get('X-CSRF-Token'), body: JSON.parse(String(init.body)) as FinalVideoApproval,
    })),
  };
}
type View = ReturnType<typeof open>;

/** 이유의 글에 나올 수 있는 일을 하는 화면. */
const SCENES = `/scene-videos?id=${CONTENT_ID}`;
const TO_DO = [
  `/topics/research?id=${TOPIC_ID}&content=${CONTENT_ID}`, `/contents/view?id=${CONTENT_ID}#script`, SCENES,
  `/channels/sounds?id=${CHANNEL_ID}`, `/channels/settings?id=${CHANNEL_ID}`,
];

const APPROVE = '완성본 승인';
const REJECT = '완성본 반려';
const ONLY = /완성본의 승인과 반려는 이 채널의 REVIEWER 이상만 할 수 있습니다/;
const ready = () => screen.findByRole('region', { name: '완성본' });
const area = () => screen.getByRole('region', { name: '승인과 반려' });
const said = () => document.getElementById('decision-result')!.textContent;
const has = (name: string) => screen.queryByRole('button', { name }) !== null;
const group = (name: string) => screen.queryByRole('group', { name: `${name} 확인` });
const submit = (name: string) => within(group(name)!).getByRole('button', { name: new RegExp(`^(${name}|보내는 중)$`) });
const player = () => screen.getByLabelText<HTMLVideoElement>('완성본 영상');
const reason = () => screen.getByRole('textbox', { name: '반려하는 이유' });
/** 재생한 구간만큼 재생한 것으로 만든다. 끝으로 옮기기만 해도 ended 는 온다. */
function play(...ranges: [number, number][]) {
  const played = { length: ranges.length, start: (n: number) => ranges[n]![0], end: (n: number) => ranges[n]![1] };
  Object.defineProperties(player(), { played: { configurable: true, value: played }, duration: { configurable: true, value: SECONDS } });
  fireEvent.timeUpdate(player());
  fireEvent.ended(player());
}
async function openApproval(user: UserEvent) {
  await ready();
  play([0, SECONDS]);
  await user.click(await screen.findByRole('button', { name: APPROVE }));
}
async function openRejection(user: UserEvent, note = '자막이 틀렸습니다') {
  await ready();
  await user.click(await screen.findByRole('button', { name: REJECT }));
  if (note) await user.type(reason(), note);
}
/** 결정을 받은 뒤, 화면이 다시 읽기 전에 서버를 바꾼다. */
function afterDecision({ api, server }: View, change: Partial<View['server']>) {
  const post = api.routes[decideAt(2)]!;
  api.routes[decideAt(2)] = (init) => {
    const answer = post(init);
    Object.assign(server, change);
    return answer;
  };
}
/** 이 경로의 답을 release 할 때까지 늦춘다. */
function hold({ api }: View, route: string) {
  const answer = api.routes[route]!;
  const waiting: (() => void)[] = [];
  api.routes[route] = (init) => new Promise((done) => void waiting.push(() => done(answer(init) as Response)));
  return () => act(async () => {
    api.routes[route] = answer;
    waiting.splice(0).forEach((done) => done());
  });
}
/** 5xx 는 한 번 더 읽은 뒤에 알린다. */
const RETRIED = { timeout: 5000 };
const comeBack = () => act(async () => {
  focusManager.setFocused(false);
  focusManager.setFocused(true);
});
const link = (name: string) => screen.queryByRole('link', { name })?.getAttribute('href');
const BODY = { decision: 'APPROVE', subjectVersion: 2, subjectHash: hash('a'), lastDecisionId: null };

test('끝까지 보고 승인하면 화면에 보인 값을 그대로 보내고, 공개가 아니라고 알린다', async () => {
  const { user, sent, api } = open();
  const video = within(await ready());
  for (const text of ['2번', '버전 3', '45초', /소리를 켜고 처음부터 끝까지/]) video.getByText(text);
  expect([player().getAttribute('src'), player().hasAttribute('playsinline'), player().controls]).toEqual([bytes(2), true, true]);
  await within(area()).findByText(/REVIEWER 이상만 승인하거나 반려할 수 있습니다. 승인해도 영상을 올리거나 공개하지 않습니다/);
  within(area()).getByText(/처음부터 끝까지 재생해야 승인할 수 있습니다/);
  expect([has(APPROVE), has(REJECT)]).toEqual([false, true]);

  await openApproval(user);
  for (const text of [/승인해도 영상을 올리거나 공개하지 않습니다/, /화면과 자막, 소리를 처음부터 끝까지 확인했을 때만 승인하세요/]) within(group(APPROVE)!).getByText(text);
  expect(sent()).toHaveLength(0);
  await user.click(submit(APPROVE));
  await screen.findByText('제작 2번의 완성본을 승인했습니다.');
  // null 도 빼지 않는다
  expect(sent()).toStrictEqual([{ key: expect.stringMatching(/^[0-9a-f]{32}$/), csrf: 'csrf-1', body: BODY }]);
  within(area()).getByText('이 완성본의 승인이 유효합니다.');
  expect([has(APPROVE), has(REJECT)]).toEqual([false, false]);
  // 내 승인으로 바뀐 것을 남의 변경으로 보이지 않는다
  expect(said()).not.toContain('바뀐 것');
  expect(document.activeElement).toBe(area());
  // 처음, 보내기 직전, 보낸 뒤
  expect(api.callsTo(REVIEW)).toHaveLength(3);
});

test('끝까지 가도 건너뛴 곳이 있으면 승인할 수 없다', async () => {
  open();
  await ready();
  await screen.findByRole('button', { name: REJECT });
  play([0, 10], [40, SECONDS]);
  expect(has(APPROVE)).toBe(false);
  play([5, SECONDS]);
  expect(has(APPROVE)).toBe(false);
  play([0, 10.2], [10.4, SECONDS - 0.1]);
  await screen.findByRole('button', { name: APPROVE });
  screen.getByText('완성본을 끝까지 재생했습니다.');
});

test('결정을 저장하면 콘텐츠와 목록, 이력이 다음에 새 상태를 읽게 하고, 거절되면 그대로 둔다', async () => {
  const { user, client, server } = open({ reject: [404, 'RESOURCE_NOT_FOUND'] });
  const keys = [['content', 'user-1', CONTENT_ID], ['contents', 'user-1', CHANNEL_ID, 'list'], ['content-history', 'user-1', CONTENT_ID, 3]];
  const outdated = () => keys.map((key) => client.getQueryState(key)?.isInvalidated);
  await openApproval(user);
  for (const key of keys) client.setQueryData(key, {});
  await user.click(submit(APPROVE));
  await screen.findByText(/이번 결정으로 저장된 것은 없습니다/);
  expect(outdated()).toEqual([false, false, false]);
  server.reject = null;
  await user.click(submit(APPROVE));
  await screen.findByText('제작 2번의 완성본을 승인했습니다.');
  expect(outdated()).toEqual([true, true, true]);
});

test('저장한 뒤 다시 읽는 동안에는 결정 버튼이 없고, 저장된 것은 알린다', async () => {
  const view = open();
  const { user, api, sent } = view;
  await openApproval(user);
  let release = async () => {};
  const post = api.routes[decideAt(2)]!;
  api.routes[decideAt(2)] = (init) => {
    release = hold(view, REVIEW);
    return post(init);
  };
  await user.click(submit(APPROVE));
  await waitFor(() => expect(said()).toBe('제작 2번의 완성본을 승인했습니다. 지금 상태를 다시 읽고 있습니다.'));
  expect([has(APPROVE), has(REJECT)]).toEqual([false, false]);
  await release();
  await waitFor(() => expect(said()).toBe('제작 2번의 완성본을 승인했습니다.'));
  expect(sent()).toHaveLength(1);
});

test('저장한 뒤 새 완성본이 보이면 결과를 지우지 않고 완성본이 바뀌었다고 알리며, 새 완성본의 결정은 처음부터 받는다', async () => {
  const view = open();
  const { user, sent } = view;
  await openRejection(user);
  afterDecision(view, { state: 'REVIEW_REQUIRED', video: videoOf(3), last: null });
  await user.click(submit(REJECT));
  await waitFor(() => expect(said()).toBe('제작 2번의 완성본을 반려했습니다.앞에서 본 것과 다릅니다. 바뀐 것: 완성본. 다시 확인한 뒤 결정하세요.'));
  expect([has(APPROVE), has(REJECT), group(REJECT), sent().length]).toEqual([false, true, null, 1]);
  await user.click(screen.getByRole('button', { name: REJECT }));
  within(group(REJECT)!).getByText(/제작 3번의 완성본을 반려합니다/);
  // 앞의 완성본에 적은 이유가 새 완성본에 따라가지 않는다
  expect((reason() as HTMLTextAreaElement).value).toBe('');
});

test.each<[string, Partial<View['server']>, string]>([
  ['이전 서버로 돌아갔다', { old: 'NONE' }, '제작 2번의 완성본을 승인했습니다.'],
  ['다른 사람이 뒤에 결정했다', { state: 'ASSETS_PENDING', last: lastOf('REJECT') },
    '제작 2번의 완성본을 승인했습니다. 그 뒤에 다른 결정(반려)이 저장돼, 지금은 그 결정이 마지막입니다.앞에서 본 것과 다릅니다. 바뀐 것: 콘텐츠의 상태, 마지막 결정.'],
])('저장됐다는 답을 받았으면 다시 읽은 것이 달라도 저장했다고 한다: %s', async (_, change, text) => {
  const view = open();
  await openApproval(view.user);
  afterDecision(view, change);
  await view.user.click(submit(APPROVE));
  await waitFor(() => expect(said()).toBe(text));
  expect([has(APPROVE), has(REJECT)]).toEqual([false, false]);
});

test('응답을 기다리는 동안에는 메모를 고칠 수 없고 다시 읽지 않으며, 역할이 바뀌어도 확인 단계를 없애지 않는다', async () => {
  const view = open({ role: 'REVIEWER' });
  const { user, api, server, sent } = view;
  await openRejection(user);
  const release = hold(view, decideAt(2));
  await user.click(submit(REJECT));
  await waitFor(() => expect(sent()).toHaveLength(1));
  const [reviews, channels] = [REVIEW, CHANNELS].map((route) => api.callsTo(route).length);
  server.role = 'EDITOR';
  await comeBack();
  await waitFor(() => expect(api.callsTo(CHANNELS).length).toBeGreaterThan(channels!));
  await screen.findByText(ONLY);
  expect([group(REJECT) !== null, api.callsTo(REVIEW).length]).toEqual([true, reviews]);
  await user.type(reason(), ' 더 적기');
  expect((reason() as HTMLTextAreaElement).value).toBe('자막이 틀렸습니다');
  server.reject = [404, 'RESOURCE_NOT_FOUND'];
  await release();
  await waitFor(() => expect(has(REJECT)).toBe(false));
  // 역할을 돌려받으면 둘 다 다시 보인다
  Object.assign(server, { role: 'REVIEWER', reject: null });
  await comeBack();
  play([0, SECONDS]);
  await screen.findByRole('button', { name: APPROVE });
  expect(has(REJECT)).toBe(true);
});

test('두 번 눌러도 요청은 하나다', async () => {
  const { user, api, sent } = open();
  await openApproval(user);
  let release = () => {};
  const answer = api.routes[decideAt(2)]!;
  api.routes[decideAt(2)] = (init) => new Promise((done) => (release = () => done(answer(init) as Response)));
  const button = submit(APPROVE);
  act(() => {
    button.click();
    button.click();
  });
  await waitFor(() => expect(sent()).toHaveLength(1));
  await user.click(submit(APPROVE));
  // 응답을 기다리는 동안 다른 결정을 보내지 못한다
  expect(has(REJECT)).toBe(false);
  await act(async () => release());
  await screen.findByText('제작 2번의 완성본을 승인했습니다.');
  expect(sent()).toHaveLength(1);
});

test('승인할 수 없는 이유를 장면마다 그대로 보이고, 재생하지 않았어도 이유를 적으면 반려한다', async () => {
  const problems = [{ sceneNo: null, reason: '완성본에 넣은 소리 <b>를 확인하세요' }, { sceneNo: 2, reason: RIGHTS }, { sceneNo: 2, reason: '다른 이유' }, { sceneNo: 3, reason: RIGHTS }];
  const { user, sent } = open({ problems });
  const why = within(await screen.findByRole('region', { name: '승인할 수 없는 이유 4개' }));
  expect(why.getAllByRole('heading', { level: 3 }).map((title) => [title.textContent, ...within(title.parentElement!).getAllByRole('listitem').map((item) => item.textContent)]))
    .toEqual([['완성본 전체', problems[0]!.reason], ['장면 2', RIGHTS, '다른 이유'], ['장면 3', RIGHTS]]);
  expect(why.getAllByRole('link').map((to) => to.getAttribute('href'))).toEqual(TO_DO);
  play([0, SECONDS]);
  await within(area()).findByText(/지금은 승인할 수 없습니다. .*적힌 대로 하세요.*새로 만들어야 하면 먼저 반려하세요/);
  expect(has(APPROVE)).toBe(false);

  await openRejection(user, '');
  const confirm = within(group(REJECT)!);
  for (const text of [/다시 승인할 수 없습니다/, /1차 확인부터 다시.*고칠 것이 없어도 1차 확인을 다시 하면 새 완성본/, /처음부터 다시 만들고, 한도도 다시 씁니다/, /이유를 적어야 반려할 수 있습니다/]) confirm.getByText(text);
  expect(submit(REJECT).getAttribute('aria-disabled')).toBe('true');
  await user.type(reason(), '  \n ');
  await user.click(submit(REJECT));
  expect(sent()).toHaveLength(0);
  // 조합하지 않은 한글(NFD)과 앞뒤 빈칸
  fireEvent.change(reason(), { target: { value: ` ${'자막'.normalize('NFD')}이 틀렸습니다\n2번 장면 ` } });
  await user.click(submit(REJECT));
  await waitFor(() => expect(said()).toBe('제작 2번의 완성본을 반려했습니다.'));
  expect(sent().map(({ body }) => body)).toStrictEqual([{ ...BODY, decision: 'REJECT', notes: '자막이 틀렸습니다\n2번 장면' }]);
  // 메모는 글자로만, 줄바꿈을 살려 보인다
  const memo = screen.getAllByRole('definition').at(-1)!;
  expect([memo.textContent, memo.className]).toEqual(['자막이 틀렸습니다\n2번 장면', expect.stringContaining('whitespace-pre-wrap')]);
  within(area()).getByText(/이 완성본을 반려했습니다/);
  within(area()).getByText(/고칠 것이 없어도 1차 확인을 다시 하면 새 완성본.*한도도 다시 씁니다/);
  expect(link('1차 확인 열기')).toBe(`/contents/first-review?id=${CONTENT_ID}`);
});

test('메모는 서버와 같이 코드포인트로 2000자까지 세고, 넘거나 제어 문자가 있으면 보내지 못한다', async () => {
  const { user, sent } = open();
  await openApproval(user);
  const memo = screen.getByRole('textbox', { name: '승인 메모 (선택)' });
  fireEvent.change(memo, { target: { value: '\u{1F600}'.repeat(2001) } });
  screen.getByText('2000자까지 적을 수 있습니다. 지금 2001자입니다');
  await user.click(submit(APPROVE));
  // 표에서 복사하면 탭이 딸려 온다
  fireEvent.change(memo, { target: { value: '자막\t좋음' } });
  screen.getByText(/탭 같은 제어 문자는 쓸 수 없습니다/);
  await user.click(submit(APPROVE));
  expect([sent().length, submit(APPROVE).getAttribute('aria-disabled'), memo.getAttribute('aria-invalid')]).toEqual([0, 'true', 'true']);
  fireEvent.change(memo, { target: { value: '\u{1F600}'.repeat(2000) } });
  await user.click(submit(APPROVE));
  await screen.findByText('제작 2번의 완성본을 승인했습니다.');
  expect([...sent()[0]!.body.notes!]).toHaveLength(2000);
});

test.each<[string, Partial<View['server']>, string]>([
  ['권리', { video: videoOf(2, hash('b')) }, RECORDS],
  ['완성본', { video: videoOf(3) }, '완성본'],
  ['마지막 결정', { last: lastOf('REJECT') }, '마지막 결정'],
  ['상태', { state: 'ASSETS_PENDING' }, '콘텐츠의 상태'],
  ['이유', { problems: [{ sceneNo: 2, reason: RIGHTS }] }, '승인할 수 없는 이유'],
  ['보관', { archivedAt: '2026-12-03T00:00:00Z' }, '보관 여부'],
])('확인하는 사이 달라지면 승인을 보내지 않고 무엇이 달라졌는지 알린다: %s', async (_, change, name) => {
  const { user, server, sent } = open();
  await openApproval(user);
  Object.assign(server, change);
  await user.click(submit(APPROVE));
  await waitFor(() => expect(said()).toBe(`확인하는 사이 달라진 것이 있어 승인을 보내지 않았습니다. 앞에서 본 것과 다릅니다. 바뀐 것: ${name}.${change.state || change.archivedAt ? '' : ' 다시 확인한 뒤 결정하세요.'}`));
  expect(group(APPROVE)).toBeNull();
  expect(sent()).toHaveLength(0);
  if (name !== RECORDS) return;
  // 새로 보고 다시 누르면 그때 보인 값을 보낸다
  await user.click(screen.getByRole('button', { name: APPROVE }));
  expect(said()).toBe('');
  await user.click(submit(APPROVE));
  await waitFor(() => expect(sent().map(({ body }) => body.subjectHash)).toEqual([hash('b')]));
});

test('반려는 확인하는 사이 승인할 수 없는 이유가 생겨도 보내고, 완성본이 바뀌면 보내지 않는다', async () => {
  const first = open();
  await openRejection(first.user);
  first.server.video = videoOf(3);
  await first.user.click(submit(REJECT));
  await waitFor(() => expect(said()).toMatch(/반려를 보내지 않았습니다. .*바뀐 것: 완성본/));
  expect(first.sent()).toHaveLength(0);
  // 적은 메모를 잃지 않는다
  await first.user.click(screen.getByRole('button', { name: REJECT }));
  expect((reason() as HTMLTextAreaElement).value).toBe('자막이 틀렸습니다');
  first.server.problems = [{ sceneNo: 2, reason: RIGHTS }];
  await first.user.click(submit(REJECT));
  await screen.findByText('제작 3번의 완성본을 반려했습니다.');
  expect(first.sent().map(({ body }) => [body.subjectVersion, body.notes])).toEqual([[3, '자막이 틀렸습니다']]);
});

test('화면이 저절로 다시 읽혀 달라지면 알리고, 같은 완성본의 재생은 끊지 않는다', async () => {
  const { user, server, api } = open();
  await openApproval(user);
  const playing = player();
  await comeBack();
  await waitFor(() => expect(api.callsTo(REVIEW)).toHaveLength(2));
  expect([player(), said()]).toEqual([playing, '']);
  expect(group(APPROVE)).not.toBeNull();
  server.video = videoOf(2, hash('b'));
  await comeBack();
  await waitFor(() => expect(said()).toBe(`앞에서 본 것과 다릅니다. 바뀐 것: ${RECORDS}. 다시 확인한 뒤 결정하세요.`));
  expect(player()).toBe(playing);
  expect(group(APPROVE)).toBeNull();
  // 새 완성본은 다시 봐야 한다
  server.video = videoOf(3, hash('b'));
  await comeBack();
  await waitFor(() => expect(player().getAttribute('src')).toBe(bytes(3)));
  expect(said()).toContain('바뀐 것: 완성본.');
  expect([has(APPROVE), has(REJECT)]).toEqual([false, true]);
});

test('응답을 잃으면 다시 보내지 않고, 저장된 것이 없으면 같은 키로 다시 누를 수 있다', async () => {
  const { user, server, sent } = open({ lost: 'DROPPED' });
  await openApproval(user);
  await user.click(submit(APPROVE));
  await waitFor(() => expect(said()).toBe('응답을 받지 못했습니다. 다시 읽어 보니 새로 저장된 결정은 아직 없습니다.'));
  screen.getByText(/자동으로 다시 보내지 않습니다/);
  expect(sent()).toHaveLength(1);
  server.lost = null;
  await user.click(submit(APPROVE));
  await waitFor(() => expect(said()).toBe('제작 2번의 완성본을 승인했습니다.'));
  expect(sent()).toHaveLength(2);
  expect(sent()[1]).toStrictEqual(sent()[0]);
});

test('같은 키를 지금 판정해 거절하면 앞의 요청도 저장되지 않은 것이라, 모른다는 말을 지운다', async () => {
  const { user, server, sent } = open({ lost: 'DROPPED' });
  await openApproval(user);
  await user.click(submit(APPROVE));
  await waitFor(() => expect(said()).toContain('새로 저장된 결정은 아직 없습니다'));
  Object.assign(server, { lost: null, reject: [422, 'UNPROCESSABLE_REQUEST', [{ path: '/scenes/2', reason: RIGHTS }, { path: 'renderId', reason: '소리' }]] });
  await user.click(submit(APPROVE));
  // 다시 읽은 것에 이유가 없으면 거절에 적힌 이유를 보인다
  const alert = within(await screen.findByRole('alert'));
  expect((await alert.findAllByRole('listitem')).map((item) => item.textContent)).toEqual([`장면 2: ${RIGHTS}`, '완성본 전체: 소리']);
  expect(said()).toBe('');
  expect(sent()[1]!.key).toBe(sent()[0]!.key);
});

test.each<[number, ErrorCode]>([[404, 'RESOURCE_NOT_FOUND'], [403, 'CHANNEL_ACCESS_DENIED'], [400, 'VALIDATION_FAILED']])(
  '응답을 잃은 뒤 같은 요청이 %s 로 거절되면 앞의 것이 어떻게 됐는지는 아직 모른다고 한다', async (status, code) => {
    const { user, server, sent } = open({ lost: 'DROPPED' });
    await openApproval(user);
    await user.click(submit(APPROVE));
    const unknown = '응답을 받지 못했습니다. 다시 읽어 보니 새로 저장된 결정은 아직 없습니다.';
    await waitFor(() => expect(said()).toBe(unknown));
    Object.assign(server, { lost: null, reject: [status, code] });
    await user.click(submit(APPROVE));
    await screen.findAllByText(new RegExp(code));
    await waitFor(() => expect(said()).toBe(unknown));
    expect(sent()[1]!.key).toBe(sent()[0]!.key);
  },
);

test('반려의 응답을 잃은 뒤 승인하면 앞의 반려가 저장됐을 수 있다고 알리고, 완성본이 바뀌면 그 말을 지운다', async () => {
  const { user, server } = open({ lost: 'DROPPED' });
  await openRejection(user);
  await user.click(submit(REJECT));
  await waitFor(() => expect(said()).toContain('새로 저장된 결정은 아직 없습니다'));
  await openApproval(user);
  const doubt = '응답을 받지 못한 앞의 반려가 먼저 저장됐으면 이 승인은 받지 않습니다.';
  within(group(APPROVE)!).getByText(doubt);
  // 앞의 완성본에 보낸 결정은 새 완성본의 결정을 막지 않는다
  server.video = videoOf(3);
  await comeBack();
  await waitFor(() => expect(player().getAttribute('src')).toBe(bytes(3)));
  await openApproval(user);
  expect(within(group(APPROVE)!).queryByText(doubt)).toBeNull();
});

test('응답을 잃은 뒤 새 결정이 보이면 내가 보낸 것이라고 단정하지 않는다', async () => {
  const { user, server, sent } = open({ lost: 'STORED' });
  await openApproval(user);
  await user.click(submit(APPROVE));
  await waitFor(() => expect(said()).toBe('응답을 받지 못했지만 다시 읽어 보니 새로 저장된 결정(승인)이 있습니다. 보낸 결정인지, 다른 사람이 한 것인지는 알 수 없습니다.앞에서 본 것과 다릅니다. 바뀐 것: 콘텐츠의 상태, 마지막 결정.'));
  within(area()).getByText('이 완성본의 승인이 유효합니다.');
  expect([has(APPROVE), has(REJECT), sent().length, server.saved]).toEqual([false, false, 1, 1]);
  expect(document.activeElement).toBe(area());
});

test('응답을 잃고 지금 상태도 읽지 못하면 모른다고 하고, 다시 읽으면 결과를 알린다', async () => {
  const { user, server, api } = open({ lost: 'DROPPED' });
  await openRejection(user);
  const review = api.routes[REVIEW]!;
  const post = api.routes[decideAt(2)]!;
  api.routes[decideAt(2)] = (init) => {
    api.routes[REVIEW] = () => failure(400, 'VALIDATION_FAILED');
    return post(init);
  };
  await user.click(submit(REJECT));
  await waitFor(() => expect(said()).toBe('응답을 받지 못했고 지금 상태도 읽지 못해, 보낸 결정이 저장됐는지 알 수 없습니다.'));
  api.routes[REVIEW] = review;
  // 그사이 완성본이 바뀌었으면 그 완성본의 결정은 볼 수 없다
  server.video = videoOf(3);
  await user.click(screen.getByRole('button', { name: '다시 읽기' }));
  await waitFor(() => expect(said()).toMatch(/그 완성본이 더는 보이지 않아, 보낸 결정이 저장됐는지는 알 수 없습니다. ?앞에서 본 것과 다릅니다. 바뀐 것: 완성본/));
});

test('승인의 응답을 잃은 뒤 반려하면 앞의 승인이 저장됐을 수 있다고 알리고, 늦게 저장된 승인을 덮지 않는다', async () => {
  const { user, server, sent, api } = open({ lost: 'DROPPED' });
  await openApproval(user);
  await user.click(submit(APPROVE));
  await waitFor(() => expect(said()).toContain('새로 저장된 결정은 아직 없습니다'));
  await openRejection(user);
  within(group(REJECT)!).getByText('응답을 받지 못한 앞의 승인이 먼저 저장됐으면 이 반려는 받지 않습니다.');
  // 보내기 직전에 읽은 뒤 저장됐다
  server.lost = null;
  const post = api.routes[decideAt(2)]!;
  api.routes[decideAt(2)] = (init) => {
    Object.assign(server, { state: 'APPROVED', last: lastOf('APPROVE') });
    return post(init);
  };
  await user.click(submit(REJECT));
  await screen.findByText(/이번 결정은 저장하지 않았습니다/);
  await waitFor(() => expect(said()).toMatch(/새로 저장된 결정\(승인\)이 있습니다. 보낸 결정인지/));
  expect(sent().map(({ body }) => [body.decision, body.lastDecisionId])).toEqual([['APPROVE', null], ['REJECT', null]]);
  expect(sent()[0]!.key).not.toBe(sent()[1]!.key);
});

test.each<[string, [number, ErrorCode], Partial<View['server']>, RegExp]>([
  ['APPROVAL_STALE', [409, 'APPROVAL_STALE'], { problems: [{ sceneNo: null, reason: '근거의 승인이 끝났습니다' }] }, /본 뒤에 .*다시 읽은 내용을 확인하세요/],
  ['CONTENT_STATE_CONFLICT', [409, 'CONTENT_STATE_CONFLICT'], { state: 'ASSETS_PENDING' }, /콘텐츠의 상태가 바뀌었거나, 콘텐츠나 채널을 보관했습니다. 다시 읽은/],
  ['422', [422, 'UNPROCESSABLE_REQUEST'], { problems: [{ sceneNo: 2, reason: RIGHTS }] }, /위의 승인할 수 없는 이유를 확인하세요/],
])('거절되면 확인 단계를 닫고 다시 읽어 지금 이유를 보인다: %s', async (_, reject, change, text) => {
  const { user, server, api, sent } = open();
  await openApproval(user);
  await user.type(screen.getByRole('textbox'), '좋습니다');
  api.routes[decideAt(2)] = () => {
    Object.assign(server, change);
    return failure(...reject);
  };
  await user.click(submit(APPROVE));
  const alert = within(await screen.findByRole('alert'));
  await alert.findByText(text);
  alert.getByText(/이번 결정은 저장하지 않았습니다/);
  expect([group(APPROVE), has(APPROVE), sent().length]).toEqual([null, false, 1]);
  if (change.problems) {
    screen.getByText(change.problems[0]!.reason);
    // 이유가 없어지면 지난 거절을 지우고, 적은 메모로 다시 할 수 있다
    server.problems = [];
    await comeBack();
    await user.click(await screen.findByRole('button', { name: APPROVE }));
    expect(screen.queryByRole('alert')).toBeNull();
    expect(screen.getByRole<HTMLTextAreaElement>('textbox').value).toBe('좋습니다');
  }
});

test('같은 요청 번호가 이미 쓰였으면 키를 버리고, 이전 서버의 404 와 틀린 메모는 다시 누를 수 있게 둔다', async () => {
  const { user, server, sent } = open({ reject: [409, 'IDEMPOTENCY_CONFLICT'] });
  await openApproval(user);
  await user.click(submit(APPROVE));
  await screen.findByText(/같은 요청 번호로 다른 내용을 보낸 기록/);
  server.reject = [404, 'RESOURCE_NOT_FOUND'];
  await user.click(screen.getByRole('button', { name: APPROVE }));
  await user.click(submit(APPROVE));
  await screen.findByText(/이번 결정으로 저장된 것은 없습니다.*서버를 새 버전으로 바꾸는 중/);
  server.reject = [400, 'VALIDATION_FAILED'];
  await user.click(submit(APPROVE));
  await screen.findByText(/탭이나 보이지 않는 글자/);
  server.reject = null;
  await user.click(submit(APPROVE));
  await screen.findByText('제작 2번의 완성본을 승인했습니다.');
  const keys = sent().map(({ key }) => key);
  expect(keys[0]).not.toBe(keys[1]);
  expect(new Set(keys.slice(1)).size).toBe(1);
});

test.each<[string, boolean]>([
  ['VIEWER', false], ['EDITOR', false], ['REVIEWER', true], ['OWNER', true], ['모르는 역할', true],
])('역할이 %s 면 승인과 반려 버튼을 보이는지: %s', async (role, allowed) => {
  const { api } = open({ role: role as View['server']['role'] });
  // 내 채널이 둘째 쪽에 있다
  const mine = api.routes[CHANNELS]!;
  api.routes[CHANNELS] = () => reply(200, { items: [{ ...channel('science'), myRole: 'OWNER' }], nextCursor: 'next' });
  api.routes[`${CHANNELS}?cursor=next`] = mine;
  await ready();
  play([0, SECONDS]);
  await screen.findByText('완성본을 끝까지 재생했습니다.');
  await waitFor(() => expect(api.callsTo(`${CHANNELS}?cursor=next`)).toHaveLength(1));
  if (!allowed) await screen.findByText(ONLY);
  await act(async () => {});
  expect([has(APPROVE), has(REJECT), screen.queryByText(ONLY) !== null]).toEqual([allowed, allowed, !allowed]);
});

test.each<[string, (api: View['api']) => void]>([
  ['조회 실패', (api) => (api.routes[CHANNELS] = () => failure(400, 'VALIDATION_FAILED'))],
  ['목록에 없는 채널', (api) => {
    api.routes[CHANNELS] = () => reply(200, { items: [{ ...channel('science'), myRole: 'VIEWER' }], nextCursor: null });
    api.routes[ARCHIVED] = () => reply(200, { items: [], nextCursor: null });
  }],
])('역할을 알 수 없어도 완성본과 이유를 보이고 결정은 서버의 답을 따른다: %s', async (_, change) => {
  const { user, api, sent } = open({ problems: [{ sceneNo: 2, reason: RIGHTS }] });
  change(api);
  await openRejection(user);
  await waitFor(() => expect(api.callsTo(CHANNELS)).not.toHaveLength(0));
  screen.getByText(RIGHTS);
  expect(player().getAttribute('src')).toBe(bytes(2));
  await user.click(submit(REJECT));
  await screen.findByText('제작 2번의 완성본을 반려했습니다.');
  expect(sent()).toHaveLength(1);
});

test('역할을 늦게 읽어도 화면은 먼저 보이고, 결정할 수 없는 역할이면 연 확인 단계를 닫고 초점을 되찾는다', async () => {
  const { user, api, server, sent } = open({ role: 'EDITOR' });
  let answer = () => {};
  const list = api.routes[CHANNELS]!;
  api.routes[CHANNELS] = (init) => new Promise((done) => (answer = () => done(list(init) as Response)));
  await openRejection(user);
  expect(screen.queryByText(ONLY)).toBeNull();
  await act(async () => answer());
  await screen.findByText(ONLY);
  expect([has(APPROVE), has(REJECT), group(REJECT), sent().length]).toEqual([false, false, null, 0]);
  await waitFor(() => expect(document.activeElement).toBe(area()));
  // 권한을 받고 돌아오면 다시 열린다. 적은 메모는 남아 있다
  server.role = 'REVIEWER';
  api.routes[CHANNELS] = list;
  await comeBack();
  await user.click(await screen.findByRole('button', { name: REJECT }));
  expect((reason() as HTMLTextAreaElement).value).toBe('자막이 틀렸습니다');
});

test.each<View['server']['role']>([undefined, 'REVIEWER'])('역할이 %s 로 보여도 권한이 없다고 거절되면 버튼을 감추고 누가 할 수 있는지 알린다', async (role) => {
  const { user, sent, api } = open({ role, reject: [403, 'CHANNEL_ACCESS_DENIED'] });
  await openRejection(user);
  await user.click(submit(REJECT));
  await screen.findByText(/REVIEWER 이상만 할 수 있습니다. 채널 관리자에게 권한을 요청하고/);
  screen.getByText('권한이 없습니다');
  play([0, SECONDS]);
  await screen.findByText('완성본을 끝까지 재생했습니다.');
  expect([has(APPROVE), has(REJECT), sent().length]).toEqual([false, false, 1]);
  // 목록이 아직 앞의 역할을 답해도 다시 열지 않는다
  const read = api.callsTo(CHANNELS).length;
  await comeBack();
  await waitFor(() => expect(api.callsTo(CHANNELS).length).toBeGreaterThan(read));
  expect([has(APPROVE), has(REJECT)]).toEqual([false, false]);
});

test('승인한 뒤 이유 없이 해시만 달라지면 승인이 끝났다고 알리고 다시 연결하게 한다', async () => {
  open({ state: 'APPROVED', last: lastOf('APPROVE', { subjectHash: hash('b') }) });
  await screen.findByText('앞의 승인이 끝났습니다. 지금 유효한 승인이 없습니다.');
  within(area()).getByText(`승인한 뒤 ${RECORDS}이 바뀌었습니다. 장면 영상 만들기에서 영상을 풀었다가 다시 연결한 뒤, 1차 확인부터 다시 하세요.`);
  expect(link('장면 영상 만들기')).toBe(SCENES);
  expect([has(APPROVE), has(REJECT), screen.queryByText(/승인이 유효합니다/)]).toEqual([false, false, null]);
});

test.each<[string, Partial<View['server']>, RegExp]>([
  ['이유가 생겼다', { state: 'APPROVED', last: lastOf('APPROVE'), problems: [{ sceneNo: 2, reason: RIGHTS }] }, /앞의 승인이 끝났습니다.*위의 이유에 적힌 대로 하세요/],
  ['마지막 결정이 승인이 아니다', { state: 'APPROVED', last: lastOf('REJECT') }, /앞의 승인이 끝났습니다/],
  ['업로드를 시작한 뒤 끝났다', { state: 'PRIVATE_UPLOADED', last: lastOf('APPROVE', { subjectHash: hash('b') }) }, /앞의 승인이 끝났습니다.*권리 기록이 바뀌었습니다\.$/],
  ['업로드를 시작했다', { state: 'PRIVATE_UPLOADED', last: lastOf('APPROVE') }, /이 완성본의 승인이 유효합니다\. ?$/],
  ['승인한 뒤 앞 상태로 돌아갔다', { state: 'ASSETS_PENDING', last: lastOf('APPROVE') }, /장면 영상이나 대본의 결정이 바뀌어.*앞의 승인도 끝났습니다.*1차 확인부터/],
  ['결정하기 전에 앞 상태로 돌아갔다', { state: 'SCRIPT_READY' }, /대본의 결정이 바뀌어 이 완성본은 승인하거나 반려할 수 없습니다.*대본 검수부터 요청하세요/],
  ['멈췄다', { state: 'BLOCKED' }, /‘멈춤’ 상태라 지금은 승인하거나 반려할 수 없습니다/],
  ['모르는 상태다', { state: 'SOMETHING_NEW' as ContentState }, /‘SOMETHING_NEW’ 상태라 지금은 승인하거나 반려할 수 없습니다/],
])('확인을 기다리지 않으면 버튼 없이 앞의 결정이 어떻게 됐는지 알린다: %s', async (_, values, text) => {
  open(values);
  await ready();
  play([0, SECONDS]);
  await screen.findByText('완성본을 끝까지 재생했습니다.');
  expect(area().textContent).toMatch(text);
  expect([has(APPROVE), has(REJECT)]).toEqual([false, false]);
  expect(area().textContent!.includes('승인이 유효합니다')).toBe(values.state === 'PRIVATE_UPLOADED' && values.last?.subjectHash === hash('a'));
  // 승인한 적이 없으면 끝난 승인도 없다
  if (!values.last) expect(area().textContent).not.toMatch(/앞의 승인/);
  // 업로드를 시작한 뒤에는 장면 영상을 바꿀 수 없다
  if (values.state === 'PRIVATE_UPLOADED') expect([link('장면 영상 만들기'), screen.queryByText(/다시 연결/)]).toEqual([undefined, null]);
});

test.each<[ContentState, boolean]>([['REVIEW_REQUIRED', true], ['ASSETS_PENDING', true], ['APPROVED', true], ['PRIVATE_UPLOADED', false], ['BLOCKED', false]])(
  '이유가 완성본 전체의 것뿐이어도 할 일로 잇고, 장면 영상은 바꿀 수 있을 때만 잇는다: %s %s', async (state, scenes) => {
    open({ state, last: state === 'REVIEW_REQUIRED' ? null : lastOf('APPROVE'), problems: [{ sceneNo: null, reason: '대본의 승인이 끝났습니다' }] });
    const why = within(await screen.findByRole('region', { name: '승인할 수 없는 이유 1개' }));
    expect(why.getAllByRole('link').map((to) => to.getAttribute('href'))).toEqual(TO_DO.filter((to) => scenes || to !== SCENES));
    // 할 일은 이유마다 달라, 승인한 뒤에는 장면 영상만 따로 권하지 않는다
    if (state === 'APPROVED') expect(within(area()).queryByRole('link', { name: '장면 영상 만들기' })).toBeNull();
  },
);

test.each(['NONE', 'READ_ONLY'] as const)('콘텐츠는 읽히는데 2차 확인을 할 수 없는 이전 서버면 그렇게 알리고 다시 읽게 한다: %s', async (old) => {
  const { user, server } = open({ old });
  await screen.findByText('이 서버에서는 아직 2차 확인을 쓸 수 없습니다.');
  expect([has(APPROVE), has(REJECT), screen.queryByLabelText('완성본 영상')]).toEqual([false, false, null]);
  server.old = null;
  await user.click(screen.getByRole('button', { name: '다시 읽기' }));
  await ready();
  expect(said()).toBe('');
  expect(document.activeElement).toBe(area());
});

test('2차 확인을 읽다 오류가 나면 이전 서버로 보지 않는다', async () => {
  const { api } = open();
  api.routes[REVIEW] = () => failure(500, 'INTERNAL_ERROR');
  await screen.findByRole('button', { name: '다시 시도' }, RETRIED);
  expect(screen.queryByText(/이 서버에서는 아직/)).toBeNull();
});

test('콘텐츠도 없으면 볼 수 없다고 하고, 주소가 틀리면 요청하지 않는다', async () => {
  const { api } = open({ old: 'NONE' });
  api.routes[CONTENT] = () => failure(404, 'RESOURCE_NOT_FOUND');
  await comeBack();
  await screen.findByText('콘텐츠를 볼 수 없습니다');
  cleanup();
  search = 'id=1';
  const wrong = open();
  await screen.findByText('콘텐츠를 찾을 수 없습니다. 주소를 확인하세요');
  expect(wrong.api.callsTo(REVIEW)).toHaveLength(0);
});

test.each<[ContentState, string | undefined, string | undefined]>([
  ['CANCELLED', undefined, undefined],
  ['ASSETS_PENDING', '1차 확인 열기', `/contents/first-review?id=${CONTENT_ID}`],
  ['RENDERING', '1차 확인 열기', `/contents/first-review?id=${CONTENT_ID}`],
  ['SCRIPT_READY', '대본 보러 가기', `/contents/view?id=${CONTENT_ID}#script`],
])('완성본이 없으면 까닭을 말하고 할 일로 잇는다: %s', async (state, name, href) => {
  open({ state, video: null });
  await screen.findByText('지금 볼 완성본이 없습니다. 아직 완성하지 않았거나, 완성한 뒤 대본을 고쳤습니다.');
  // 할 일이 없는 상태면 콘텐츠로 돌아가는 링크만 있다
  if (name) expect(link(name)).toBe(href);
  else expect(within(area()).queryAllByRole('link')).toEqual([]);
  expect([has(APPROVE), has(REJECT)]).toEqual([false, false]);
});

test('보관한 콘텐츠나 채널은 보기만 된다', async () => {
  const { api } = open({ archivedAt: '2026-12-03T00:00:00Z' });
  await screen.findByText('보관한 콘텐츠입니다. 복원하기 전에는 보기만 할 수 있습니다.');
  play([0, SECONDS]);
  expect([has(APPROVE), has(REJECT), api.callsTo(REVIEW).length]).toEqual([false, false, 1]);
  cleanup();
  // 결정이 필요 없는 상태에도 보관했다고 알린다
  open({ state: 'ASSETS_PENDING', last: lastOf('REJECT'), archivedAt: '2026-12-03T00:00:00Z' });
  await screen.findByText('보관한 콘텐츠입니다. 복원하기 전에는 보기만 할 수 있습니다.');
  screen.getByText(/이 완성본을 반려했습니다/);
  cleanup();
  const second = open();
  second.api.routes[CHANNELS] = () => reply(200, { items: [], nextCursor: null });
  second.api.routes[ARCHIVED] = () => reply(200, { items: [{ ...channel('history'), channelId: CHANNEL_ID, archivedAt: '2026-12-03T00:00:00Z' }], nextCursor: null });
  await screen.findByText('보관한 채널입니다. 복원하기 전에는 보기만 할 수 있습니다.');
  play([0, SECONDS]);
  expect([has(APPROVE), has(REJECT)]).toEqual([false, false]);
});

test.each<[string, (api: View['api']) => void, string]>([
  ['저장소를 쓸 수 없다', (api) => (api.routes[`GET ${bytes(2)}`] = () => failure(503, 'STORAGE_UNAVAILABLE')), '파일 저장소를 쓸 수 없습니다'],
  ['파일이 없다', (api) => (api.routes[`GET ${bytes(2)}`] = () => failure(404, 'RESOURCE_NOT_FOUND')), '찾을 수 없습니다'],
  ['연결이 끊겼다', (api) => (api.routes[`GET ${bytes(2)}`] = networkError), 'API 에 연결하지 못했습니다'],
])('재생하지 못하고 파일도 받을 수 없으면 다시 열기와 반려만 둔다: %s', async (_, change, text) => {
  const { user, api } = open();
  change(api);
  await ready();
  await screen.findByRole('button', { name: REJECT });
  fireEvent.error(player());
  await screen.findByText(text, {}, RETRIED);
  within(area()).getByText(/완성본을 재생하지 못해 승인할 수 없습니다. 다시 열어 보세요. 반려는 지금도 할 수 있습니다/);
  expect([link('내려받기'), screen.queryByRole('checkbox'), has(APPROVE), has(REJECT)]).toEqual([undefined, null, false, true]);
  const again = screen.getByRole('button', { name: '다시 열기' });
  await user.click(again);
  expect(load).toHaveBeenCalledTimes(1);
  fireEvent.loadedMetadata(player());
  await waitFor(() => expect(screen.queryByRole('button', { name: '다시 열기' })).toBeNull());
  expect(document.activeElement).toBe(await ready());
});

test('파일은 받을 수 있는데 재생만 못 하면, 그동안 다른 방법으로 확인했다고 표시한 것으로 승인할 수 있다', async () => {
  const { user, api } = open();
  api.routes[`GET ${bytes(2)}`] = () => new Response('x', { status: 206 });
  await ready();
  await screen.findByRole('button', { name: REJECT });
  const box = () => screen.findByRole<HTMLInputElement>('checkbox', { name: /다른 방법으로 끝까지 확인했습니다/ });
  fireEvent.error(player());
  await box();
  within(area()).getByText(/다시 열거나, 내려받아 확인한 뒤 확인했다고 표시하세요/);
  expect([link('내려받기'), has(APPROVE)]).toEqual([`${bytes(2)}?download`, false]);
  await user.click(await box());
  await screen.findByRole('button', { name: APPROVE });
  await user.click(await box());
  expect(has(APPROVE)).toBe(false);

  // 다시 열리면 여기서 봐야 한다. 또 재생하지 못해도 앞의 표시를 쓰지 않는다
  await user.click(await box());
  fireEvent.loadedMetadata(player());
  expect([has(APPROVE), screen.queryByRole('checkbox')]).toEqual([false, null]);
  fireEvent.error(player());
  expect((await box()).checked).toBe(false);
  expect(has(APPROVE)).toBe(false);

  // 표시한 뒤 파일을 받을 수 없게 되면 그 표시로 승인할 수 없다
  await user.click(await box());
  await screen.findByRole('button', { name: APPROVE });
  api.routes[`GET ${bytes(2)}`] = () => failure(404, 'RESOURCE_NOT_FOUND');
  fireEvent.error(player());
  await waitFor(() => expect([has(APPROVE), screen.queryByRole('checkbox')]).toEqual([false, null]));
});

test('보내기 직전에 읽는 동안 영상이 다시 열리면 승인을 보내지 않고, 반려는 계속 할 수 있다', async () => {
  const view = open();
  const { user, api, sent } = view;
  api.routes[`GET ${bytes(2)}`] = () => new Response('x', { status: 206 });
  await ready();
  await screen.findByRole('button', { name: REJECT });
  fireEvent.error(player());
  await user.click(await screen.findByRole('checkbox'));
  await user.click(await screen.findByRole('button', { name: APPROVE }));
  const release = hold(view, REVIEW);
  await user.click(submit(APPROVE));
  await waitFor(() => expect(has(REJECT)).toBe(false));
  fireEvent.loadedMetadata(player());
  await release();
  await screen.findByRole('button', { name: REJECT });
  expect([has(APPROVE), group(APPROVE), sent().length]).toEqual([false, null, 0]);
});
