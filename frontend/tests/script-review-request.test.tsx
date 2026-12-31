import { act, screen, waitFor, within } from '@testing-library/react';
import { expect, test, vi } from 'vitest';
import type { ContentState } from '@/api/contents';
import type { Content } from '@/api/conversations';
import { ContentView } from '@/components/content-view';
import { STATES } from '@/contents/states';
import { CONTENT_ID, revision, withScript } from './content-helpers';
import { channel, CHANNEL_ID, failure, networkError, renderApp, reply, session, stubApi } from './helpers';

vi.mock('next/navigation', () => ({ usePathname: () => '/', useSearchParams: () => new URLSearchParams(`id=${CONTENT_ID}`) }));

const NAME = '대본 검수 요청';
const VIEW = `GET /api/v1/contents/${CONTENT_ID}`;
const REVISION = `${VIEW}/revisions/3`;
const REQUEST = `POST /api/v1/revisions/${revision().revisionId}/script-review-requests`;
const DECISIONS = `GET /api/v1/revisions/${revision().revisionId}/script-approvals`;
const [OLD, NEW] = ['c'.repeat(64), 'd'.repeat(64)];
const READY: ContentState[] = ['DRAFT', 'RESEARCH_READY', 'CLAIMS_VERIFIED', 'SCRIPT_READY'];

/** 같은 키에는 처음의 답을 주고, 저장하면 버전을 올린다. 서버와 같다. */
function open(values: Partial<Content> = {}) {
  const server = {
    hash: OLD, content: withScript('주제', { version: 4, ...values }), items: [] as object[], answers: new Map<string, object>(),
  };
  const move = (state: ContentState) => {
    server.content = { ...server.content, state, version: server.content.version + 1 };
  };
  const api = stubApi({
    'GET /api/v1/auth/session': () => reply(200, session()),
    'GET /api/v1/channels': () => reply(200, { items: [{ ...channel('history'), channelId: CHANNEL_ID }], nextCursor: null }),
    [`GET /api/v1/channels/${CHANNEL_ID}/production-settings`]: () => failure(404, 'RESOURCE_NOT_FOUND'),
    [VIEW]: () => reply(200, server.content),
    [REVISION]: () => reply(200, { ...revision(), scriptSubjectHash: server.hash }),
    [`${VIEW}/revisions/2`]: () => reply(200, { ...revision(), revisionNo: 2 }),
    [DECISIONS]: () => reply(200, { items: server.items, effectiveApprovalId: null, reapproval: null }),
    [REQUEST]: (init) => {
      const key = new Headers(init.headers).get('Idempotency-Key')!;
      if (server.answers.has(key)) return reply(200, server.answers.get(key));
      if (JSON.parse(String(init.body)).subjectHash !== server.hash) return failure(409, 'APPROVAL_STALE');
      if (server.content.state !== 'AWAITING_SCRIPT_REVIEW') {
        if (!READY.includes(server.content.state)) return failure(409, 'CONTENT_STATE_CONFLICT');
        move('AWAITING_SCRIPT_REVIEW');
      }
      const answer = {
        contentId: CONTENT_ID, revisionId: revision().revisionId, state: server.content.state, version: server.content.version,
      };
      server.answers.set(key, answer);
      return reply(200, answer);
    },
  });
  const sent = () => api.callsTo(REQUEST).map(({ init }) => {
    const headers = new Headers(init.headers);
    return { body: JSON.parse(String(init.body)), key: headers.get('Idempotency-Key'), csrf: headers.get('X-CSRF-Token') };
  });
  return { ...renderApp(<ContentView />), api, server, move, sent };
}

const region = () => screen.findByRole('region', { name: NAME });
const opener = () => screen.findByRole('button', { name: NAME });
const group = () => screen.queryByRole('group', { name: `${NAME} 확인` });
const submit = () => within(group()!).getByRole('button', { name: NAME });
const status = async () => within(await region()).getByRole('status').textContent;
const reload = (client: ReturnType<typeof open>['client'], key = 'content') =>
  act(() => void client.invalidateQueries({ queryKey: [key] }));
const approve = () => screen.findByRole('button', { name: '대본과 장면 승인' });

test.each(READY)('%s 이면 대본을 읽은 뒤 사실 확인을 알리고 검수를 요청하게 한다', async (state) => {
  open({ state });
  const ask = await region();
  within(ask).getByRole('button', { name: NAME });
  within(ask).getByText(/주장과 연결되지 않은 대본이나 문구는 서버가 사실을 확인하지 않습니다.*직접 확인해야 합니다/);
  const last = screen.getAllByText('내레이션').at(-1)!;
  expect(last.compareDocumentPosition(ask) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy();
  within(screen.getByRole('region', { name: '영상 제작 안내' })).getByText(/대본 아래에서 검수를 요청하세요/);
});

test.each([
  ...(Object.keys(STATES) as ContentState[]).filter((state) => !READY.includes(state)).map((state) => ({ state })),
  { archivedAt: '2026-10-05T00:00:00Z' },
  { currentRevision: null },
] as Partial<Content>[])('요청할 수 없는 콘텐츠에는 보이지 않는다 %o', async (values) => {
  open(values);
  await screen.findByText('마지막 변경');
  await screen.findByText(/한글의 탄생|아직 대본이 없습니다/, { selector: 'section > p' });
  expect(screen.queryByRole('region', { name: NAME })).toBeNull();
  expect(screen.queryByText(/검수를 요청하세요/)).toBeNull();
});

test('채널을 보관했으면 보이지 않는다', async () => {
  const { api } = open();
  api.routes['GET /api/v1/channels'] = () =>
    reply(200, { items: [{ ...channel('history'), channelId: CHANNEL_ID, archivedAt: '2026-10-05T00:00:00Z' }], nextCursor: null });
  await screen.findByText('한글의 탄생');
  await waitFor(() => expect(screen.queryByRole('region', { name: NAME })).toBeNull());
});

test('본 버전과 해시를 한 번 보내고, 다시 읽어 승인 구역과 결과를 보인다', async () => {
  const { user, api, sent } = open();
  await user.click(await opener());
  within(group()!).getByText(/버전 3의 대본과 장면 2개.*‘1차 확인 대기’/);
  within(group()!).getByText(/요청은 승인이 아닙니다. 검수하는 사람이 대본을 확인하고 승인해야 다음 단계로/);
  expect(document.getElementById(group()!.getAttribute('aria-describedby')!)!.textContent).toMatch(/서버가 사실을 확인하지 않습니다/);
  const answer = api.routes[REQUEST]!;
  let finish = () => {};
  api.routes[REQUEST] = (init) => new Promise((done) => (finish = async () => done(await answer(init))));
  const button = submit();
  await user.dblClick(button);
  await waitFor(() => expect(sent()).toHaveLength(1));
  await user.click(button);
  await act(async () => finish());
  await approve();
  expect(await status()).toBe('대본 검수를 요청했습니다. 아직 승인되지 않았습니다. 검수하는 사람이 대본을 확인하고 승인해야 다음 단계로 넘어갑니다.');
  expect(screen.queryByRole('button', { name: NAME })).toBeNull();
  expect(document.activeElement).toBe(await region());
  // 승인하는 자리에도 같은 고지가 있다
  within(screen.getByRole('region', { name: '승인 전 확인' })).getByText(/서버가 사실을 확인하지 않습니다/);
  expect(sent()).toEqual([{ body: { subjectVersion: 3, subjectHash: OLD }, key: expect.stringMatching(/^[0-9a-f]{32}$/), csrf: 'csrf-1' }]);
});

test('저장한 뒤 콘텐츠를 다시 읽지 못하면 다시 누르게 하지 않는다', async () => {
  const { user, api } = open();
  await user.click(await opener());
  const [answer, read] = [api.routes[REQUEST]!, api.routes[VIEW]!];
  api.routes[REQUEST] = (init) => {
    api.routes[VIEW] = () => failure(400, 'VALIDATION_FAILED');
    return answer(init);
  };
  await user.click(submit());
  await waitFor(async () => expect(await status()).toMatch(/^대본 검수를 요청했습니다. 콘텐츠를 다시 읽고 있습니다/));
  expect(screen.queryByRole('button', { name: NAME })).toBeNull();
  api.routes[VIEW] = read;
  await user.click(await screen.findByRole('button', { name: '다시 시도' }));
  await approve();
  expect(await status()).toMatch(/아직 승인되지 않았습니다/);
});

test.each<[string, (view: ReturnType<typeof open>) => void]>([
  ['해시가', (view) => void (view.server.hash = NEW)],
  ['상태가', (view) => view.move('SCRIPT_READY')],
  ['다른 사람의 요청과 결정을 거쳐 버전만', (view) => { view.move('AWAITING_SCRIPT_REVIEW'); view.move('CLAIMS_VERIFIED'); }],
])('보내기 직전에 %s 달라졌으면 보내지 않고 다시 확인받는다', async (_, change) => {
  const view = open({ state: 'CLAIMS_VERIFIED' });
  const { user, server, sent } = view;
  await user.click(await opener());
  change(view);
  await user.click(submit());
  await screen.findByText(/바뀌어 실행하지 않았습니다/);
  await waitFor(async () => expect(await status()).toMatch(/바뀌어 검수 요청을 보내지 않았습니다/));
  expect(group()).toBeNull();
  expect(sent()).toHaveLength(0);
  await user.click(await opener());
  expect(await status()).toBe('');
  await user.click(submit());
  await approve();
  expect(sent().map(({ body }) => body)).toEqual([{ subjectVersion: 3, subjectHash: server.hash }]);
});

test.each([
  ['AWAITING_SCRIPT_REVIEW', /보내지 않았습니다. 그사이 콘텐츠가 이미 대본 검수를 기다리는/],
  ['ASSETS_PENDING', /보내지 않았습니다. 지금 상태는 ‘파일 준비 중’입니다/],
] as const)('보내기 직전에 이미 %s 이면 보내지 않고, 구역의 버튼이 사라져도 이유를 남긴다', async (state, text) => {
  const { user, move, sent } = open();
  await user.click(await opener());
  move(state);
  await user.click(submit());
  await waitFor(async () => expect(await status()).toMatch(text));
  expect(within(await region()).queryByRole('button')).toBeNull();
  expect(document.activeElement).toBe(await region());
  expect(sent()).toHaveLength(0);
});

test('확인하는 동안 새 버전이 저장됐으면 옛 버전으로 보내지 않는다', async () => {
  const { user, api, server, sent } = open();
  const next = { ...server.content.currentRevision!, revisionId: '9d8c7b6a-5555-4666-8777-eeeeffff0000', revisionNo: 4 };
  api.routes[`${VIEW}/revisions/4`] = () => reply(200, { ...revision(), ...next });
  await user.click(await opener());
  server.content = { ...server.content, version: 5, currentRevision: next };
  await user.click(submit());
  await waitFor(async () => expect(await status()).toMatch(/바뀌어 검수 요청을 보내지 않았습니다/));
  await screen.findByText(/버전 4/);
  expect(group()).toBeNull();
  expect(sent()).toHaveLength(0);
});

test('대본을 읽은 뒤 보내기 전에 바뀌어 APPROVAL_STALE 이면 새 해시를 읽고 새 키로 다시 확인받는다', async () => {
  const { user, api, server, sent } = open();
  await user.click(await opener());
  const answer = api.routes[REQUEST]!;
  api.routes[REQUEST] = (init) => {
    server.hash = NEW;
    api.routes[REQUEST] = answer;
    return answer(init);
  };
  await user.click(submit());
  await within(await region()).findByText('검수를 다시 해야 합니다');
  expect(group()).toBeNull();
  await user.click(await opener());
  await user.click(submit());
  await approve();
  expect(screen.queryByText('검수를 다시 해야 합니다')).toBeNull();
  const [first, second] = sent();
  expect([first!.body.subjectHash, second!.body.subjectHash]).toEqual([OLD, NEW]);
  expect(second!.key).not.toBe(first!.key);
});

test('검수를 지난 콘텐츠라 거절되면 구역이 바뀌어도 이유를 남긴다', async () => {
  const { user, api, move } = open();
  await user.click(await opener());
  const answer = api.routes[REQUEST]!;
  api.routes[REQUEST] = (init) => {
    move('ASSETS_PENDING');
    return answer(init);
  };
  await user.click(submit());
  await screen.findByText('파일 준비 중');
  within(await region()).getByText('지금은 콘텐츠를 바꿀 수 없습니다');
  within(await region()).getByText(/검수를 요청하지 못했습니다/);
  expect(within(await region()).queryByRole('button')).toBeNull();
  expect(document.activeElement).toBe(await region());
});

test('권한이 없으면 필요한 역할을 알리고 버튼을 감춘다. 콘텐츠는 계속 보인다', async () => {
  const { user, api } = open();
  api.routes[REQUEST] = () => failure(403, 'CHANNEL_ACCESS_DENIED');
  await user.click(await opener());
  await user.click(submit());
  await screen.findByText(/EDITOR 이상만 할 수 있습니다/);
  expect(screen.queryByRole('button', { name: NAME })).toBeNull();
  screen.getByText('한글의 탄생');
});

test('이 경로만 404 이면 콘텐츠를 볼 수 없다고 하지 않고, 콘텐츠도 404 이면 감춘다', async () => {
  const { user, api, sent } = open();
  api.routes[REQUEST] = () => failure(404, 'RESOURCE_NOT_FOUND');
  await user.click(await opener());
  const reads = api.callsTo(VIEW).length;
  await user.click(submit());
  await screen.findByText(/서버가 아직 이 기능을 지원하지 않을 수 있습니다/);
  // 보내기 직전에 한 번, 거절된 뒤 다시 한 번 읽는다
  await waitFor(() => expect(api.callsTo(VIEW)).toHaveLength(reads + 2));
  screen.getByText('한글의 탄생');

  api.routes[REQUEST] = () => {
    api.routes[VIEW] = () => failure(404, 'RESOURCE_NOT_FOUND');
    return failure(404, 'RESOURCE_NOT_FOUND');
  };
  await user.click(submit());
  await waitFor(() => expect(screen.queryByText('한글의 탄생')).toBeNull());
  expect(sent()).toHaveLength(2);
});

test('응답을 잃고 저장되지 않았으면 저절로 보내지 않고, 다시 누르면 같은 키로 보낸다', async () => {
  const { user, api, sent } = open();
  const answer = api.routes[REQUEST]!;
  api.routes[REQUEST] = networkError;
  await user.click(await opener());
  const reads = api.callsTo(VIEW).length;
  await user.click(submit());
  await screen.findByText(/처리됐는지 알 수 없습니다/);
  screen.getByText(/다시 누르면 두 번 요청되지 않습니다/);
  await waitFor(() => expect(api.callsTo(VIEW)).toHaveLength(reads + 2));
  expect(sent()).toHaveLength(1);
  api.routes[REQUEST] = answer;
  await user.click(submit());
  await approve();
  const [first, second] = sent();
  expect(second).toEqual(first);
});

test('응답을 잃었지만 검수를 기다리고 있으면 내 요청이라고 단정하지 않고, 반려된 뒤에는 새 키로 요청한다', async () => {
  const { user, api, client, move, sent } = open();
  const answer = api.routes[REQUEST]!;
  api.routes[REQUEST] = async (init) => {
    await answer(init);
    return networkError();
  };
  await user.click(await opener());
  await user.click(submit());
  await approve();
  expect(await status()).toBe(
    '응답을 받지 못했지만 다시 읽어 보니 콘텐츠가 대본 검수를 기다리고 있습니다. 이 요청으로 바뀌었는지는 알 수 없습니다.',
  );
  expect(document.activeElement).toBe(await region());

  // 앞의 키로 보내면 서버가 처음의 200 만 다시 답하고 아무것도 옮기지 않는다
  api.routes[REQUEST] = answer;
  move('SCRIPT_READY');
  act(() => void client.invalidateQueries({ queryKey: ['content'] }));
  await user.click(await opener());
  await user.click(submit());
  await approve();
  const [first, second] = sent();
  expect(second!.key).not.toBe(first!.key);
});

test('응답보다 진행 알림이 먼저 와 화면이 새로 그려져도 결과와 초점을 남긴다', async () => {
  const sources: EventTarget[] = [];
  vi.stubGlobal('EventSource', class extends EventTarget {
    static CLOSED = 2;
    readyState = 1;
    constructor() { super(); sources.push(this); }
    close() {}
  });
  const { user, api, sent } = open();
  await user.click(await opener());
  const [answer, read] = [api.routes[REQUEST]!, api.routes[VIEW]!];
  let finish = () => {};
  api.routes[REQUEST] = async (init) => {
    const response = await answer(init);
    return new Promise((done) => (finish = () => done(response)));
  };
  await user.click(submit());
  await waitFor(() => expect(sent()).toHaveLength(1));
  let show = () => {};
  api.routes[VIEW] = (init) => new Promise((done) => (show = async () => done(await read(init))));
  await act(async () => void sources.at(-1)!.dispatchEvent(
    new MessageEvent('snapshot', { data: JSON.stringify({ contentId: CONTENT_ID, version: 5, jobs: {} }) })));
  await screen.findByText('최신 콘텐츠를 불러오는 중입니다');
  await act(async () => finish());
  api.routes[VIEW] = read;
  await act(async () => show());
  await approve();
  expect(await status()).toMatch(/^대본 검수를 요청했습니다. 아직 승인되지 않았습니다/);
  expect(document.activeElement).toBe(await region());
});

test('지난 결과는 콘텐츠가 다시 바뀌면 지운다', async () => {
  const { user, client, move } = open();
  await user.click(await opener());
  await user.click(submit());
  await approve();
  move('ASSETS_PENDING');
  act(() => void client.invalidateQueries({ queryKey: ['content'] }));
  await screen.findByText('파일 준비 중');
  await waitFor(() => expect(screen.queryByRole('region', { name: NAME })).toBeNull());
});

test('반려된 대본은 메모를 보이고 고치지 않고 다시 요청할 수 있다', async () => {
  const { user, server } = open({ state: 'SCRIPT_READY' });
  server.items = [{ approvalId: 'a-2', decision: 'REJECT', notes: '도입이 깁니다', decidedAt: '2026-10-04T03:04:05Z' }, { approvalId: 'a-1', decision: 'APPROVE' }];
  await screen.findByText('반려 메모: 도입이 깁니다');
  await user.click(await opener());
  await user.click(submit());
  await approve();
});

test('마지막 결정이 반려가 아니면 반려를 알리지 않고, 읽지 못해도 요청할 수 있다', async () => {
  const { user, api, client, server } = open({ state: 'SCRIPT_READY' });
  server.items = [{ approvalId: 'a-2', decision: 'APPROVE' }, { approvalId: 'a-1', decision: 'REJECT', notes: '지난 메모' }];
  await opener();
  await waitFor(() => expect(api.callsTo(DECISIONS)).toHaveLength(1));
  expect(screen.queryByText(/반려됐습니다/)).toBeNull();
  api.routes[DECISIONS] = () => failure(400, 'VALIDATION_FAILED');
  act(() => void client.resetQueries({ queryKey: ['script-decisions'] }));
  await screen.findByText(/반려된 적이 있는지 확인하지 못했습니다/);
  await user.click(await opener());
  await user.click(submit());
  await waitFor(async () => expect(await status()).toMatch(/아직 승인되지 않았습니다/));
});

test('마지막 반려는 대본 준비됨에서만 묻고, 배경에서 다시 반려되면 새 메모를 보인다', async () => {
  const { api, client, server, move } = open({ state: 'DRAFT' });
  const reject = (notes: string) => ({ approvalId: notes, decision: 'REJECT', notes, decidedAt: '2026-10-04T03:04:05Z' });
  server.items = [reject('첫 메모')];
  await opener();
  expect(api.callsTo(DECISIONS)).toHaveLength(0);
  expect(screen.queryByText(/반려 메모/)).toBeNull();
  move('SCRIPT_READY');
  reload(client);
  await screen.findByText('반려 메모: 첫 메모');
  server.items = [reject('둘째 메모'), ...server.items];
  move('SCRIPT_READY');
  reload(client);
  await screen.findByText('반려 메모: 둘째 메모');
});

test('응답을 잃은 뒤 취소하고 확인을 다시 열어도, 나중에 저장되면 보내지 않았다고 하지 않는다', async () => {
  const { user, api, client, move } = open();
  api.routes[REQUEST] = networkError;
  await user.click(await opener());
  await user.click(submit());
  await screen.findByText(/처리됐는지 알 수 없습니다/);
  await user.click(within(group()!).getByRole('button', { name: '취소' }));
  await user.click(await opener());
  move('AWAITING_SCRIPT_REVIEW');
  reload(client);
  await approve();
  expect(await status()).toMatch(/^응답을 받지 못했지만/);
});

test('검수를 요청해도 승인하다 만난 충돌부터의 변경을 그대로 비교한다', async () => {
  const { user, api, server } = open({ state: 'AWAITING_SCRIPT_REVIEW' });
  const next = { ...server.content.currentRevision!, revisionId: '9d8c7b6a-5555-4666-8777-eeeeffff0000', revisionNo: 5 };
  for (const revisionNo of [4, 5]) {
    api.routes[`${VIEW}/revisions/${revisionNo}`] = () => reply(200, { ...revision(), ...next, revisionNo });
  }
  api.routes[DECISIONS.replace(revision().revisionId, next.revisionId)] = api.routes[DECISIONS]!;
  api.routes[REQUEST.replace(revision().revisionId, next.revisionId)] = api.routes[REQUEST]!;
  api.routes[DECISIONS.replace('GET', 'POST')] = () => {
    server.content = { ...server.content, version: 6, state: 'SCRIPT_READY', currentRevision: next };
    return failure(409, 'APPROVAL_STALE');
  };
  await user.click(await approve());
  await user.click(within(screen.getByRole('group', { name: '대본과 장면 승인 확인' })).getByRole('button', { name: '대본과 장면 승인' }));
  await screen.findByText('버전 3 이후 변경 사항이 없습니다');
  await user.click(await opener());
  await user.click(submit());
  await approve();
  screen.getByText('버전 3 이후 변경 사항이 없습니다');
});

test('확인을 취소한 뒤 다른 사람이 요청했으면 보내지 않았다고 알리지 않는다', async () => {
  const { user, client, move } = open();
  await user.click(await opener());
  await user.click(within(group()!).getByRole('button', { name: '취소' }));
  move('AWAITING_SCRIPT_REVIEW');
  reload(client);
  await approve();
  expect(screen.queryByRole('region', { name: NAME })).toBeNull();
});

test('확인을 연 뒤 배경에서 두 번 바뀌어도 다시 열 때까지 보내지 않았다고 알린다', async () => {
  const { user, client, move } = open();
  await user.click(await opener());
  for (const version of [5, 6]) {
    move('CLAIMS_VERIFIED');
    reload(client);
    await screen.findByText(`진행 버전 ${version}`);
    expect(await status()).toMatch(/바뀌어 검수 요청을 보내지 않았습니다/);
  }
  await user.click(await opener());
  expect(await status()).toBe('');
});

test('해시가 먼저 바뀌어 보인 뒤 콘텐츠가 바뀌어도 잃은 요청의 결과를 알린다', async () => {
  const { user, api, client, server, move } = open();
  api.routes[REQUEST] = networkError;
  await user.click(await opener());
  await user.click(submit());
  await screen.findByText(/처리됐는지 알 수 없습니다/);
  server.hash = NEW;
  reload(client, 'content-revision');
  await waitFor(async () => expect(await status()).toMatch(/요청이 저장됐는지 알 수 없습니다. 지금 상태는 ‘초안’입니다/));
  move('AWAITING_SCRIPT_REVIEW');
  reload(client);
  await approve();
  expect(await status()).toMatch(/^응답을 받지 못했지만/);
});

test('저장된 요청의 응답을 잃고 해시만 새로 읽힌 채 확인을 다시 열어도 보내지 않았다고 하지 않는다', async () => {
  const { user, api, server, sent } = open();
  const [answer, read] = [api.routes[REQUEST]!, api.routes[VIEW]!];
  api.routes[REQUEST] = async (init) => {
    await answer(init);
    server.hash = NEW;
    api.routes[VIEW] = () => failure(400, 'VALIDATION_FAILED');
    return networkError();
  };
  await user.click(await opener());
  await user.click(submit());
  await screen.findByText(/처리됐는지 알 수 없습니다/);
  await user.click(submit());
  await screen.findByText(/읽지 못해 실행하지 않았습니다/);
  await waitFor(() => expect(group()).toBeNull());
  await user.click(await opener());
  api.routes[VIEW] = read;
  await user.click(submit());
  await approve();
  expect(await status()).toMatch(/^응답을 받지 못했지만/);
  expect(sent()).toHaveLength(1);
});

test('응답보다 새 콘텐츠를 먼저 읽었어도, 결과는 콘텐츠가 또 바뀌면 지운다', async () => {
  const { user, api, client, move } = open();
  const answer = api.routes[REQUEST]!;
  let finish = () => {};
  api.routes[REQUEST] = async (init) => {
    const response = await answer(init);
    return new Promise((done) => (finish = () => done(response)));
  };
  await user.click(await opener());
  await user.click(submit());
  await waitFor(() => expect(api.callsTo(REQUEST)).toHaveLength(1));
  reload(client);
  await approve();
  await act(async () => finish());
  expect(await status()).toMatch(/^대본 검수를 요청했습니다. 아직 승인되지 않았습니다/);
  move('ASSETS_PENDING');
  reload(client);
  await screen.findByText('파일 준비 중');
  await waitFor(() => expect(screen.queryByRole('region', { name: NAME })).toBeNull());
});

test('확인하는 동안 보관됐으면 버전이 같아도 보내지 않는다', async () => {
  const { user, server, sent } = open();
  await user.click(await opener());
  server.content = { ...server.content, archivedAt: '2026-10-05T00:00:00Z' };
  await user.click(submit());
  await waitFor(async () => expect(await status()).toMatch(/보내지 않았습니다. 지금 상태는 ‘보관됨’입니다/));
  expect(sent()).toHaveLength(0);
});

test('다시 보내면 앞의 거절을 지운다', async () => {
  const { user, api } = open();
  api.routes[REQUEST] = () => failure(409, 'APPROVAL_STALE');
  await user.click(await opener());
  await user.click(submit());
  await screen.findByText(/검수를 요청하지 못했습니다/);
  api.routes[REQUEST] = () => new Promise(() => {});
  await user.click(await opener());
  await user.click(submit());
  await waitFor(() => expect(api.callsTo(REQUEST)).toHaveLength(2));
  await waitFor(() => expect(screen.queryByText(/검수를 요청하지 못했습니다/)).toBeNull());
});

test.each([
  [403, 'CSRF_TOKEN_INVALID', true],
  [409, 'APPROVAL_STALE', true],
  [409, 'IDEMPOTENCY_CONFLICT', false],
] as const)('%s %s 뒤 같은 대상을 다시 보낼 때 같은 키인지 %s', async (code, name, same) => {
  const { user, api, sent } = open();
  const answer = api.routes[REQUEST]!;
  api.routes[REQUEST] = () => failure(code, name);
  await user.click(await opener());
  await user.click(submit());
  await screen.findByText(`${name} 설명`);
  api.routes[REQUEST] = answer;
  if (!group()) await user.click(await opener());
  await user.click(submit());
  await approve();
  const [first, second] = sent();
  expect(second!.key === first!.key).toBe(same);
});

test('응답을 잃은 뒤 다시 보낸 것이 권한으로 거절돼도 앞의 요청을 모른다는 것은 남긴다', async () => {
  const { user, api, client, move } = open();
  api.routes[REQUEST] = networkError;
  await user.click(await opener());
  await user.click(submit());
  await screen.findByText(/처리됐는지 알 수 없습니다/);
  api.routes[REQUEST] = () => failure(403, 'CHANNEL_ACCESS_DENIED');
  await user.click(submit());
  await screen.findByText(/EDITOR 이상만 할 수 있습니다/);
  move('AWAITING_SCRIPT_REVIEW');
  reload(client);
  await approve();
  expect(await status()).toMatch(/^응답을 받지 못했지만/);
});

test('제작 기록에 검수 요청과 주장 연결 저장의 이름을 보인다', async () => {
  const { user, api } = open({ archivedAt: '2026-10-05T00:00:00Z' });
  const page = (items: object[]) => () => reply(200, { items, nextCursor: null });
  const items = ['SCRIPT_REVIEW_REQUESTED', 'REVISION_CLAIMS_SAVED'].map((type) => (
    { eventId: type, type, revisionNo: 3, occurredAt: '2026-10-04T03:04:05Z' }));
  api.routes[`${VIEW}/history`] = page(items);
  await user.click(await screen.findByRole('button', { name: '버전 이력' }));
  await screen.findByText('버전 3 · 대본 검수 요청');
  screen.getByText('버전 3 · 주장 연결 저장');
});
