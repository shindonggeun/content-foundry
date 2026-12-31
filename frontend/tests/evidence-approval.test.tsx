import { focusManager } from '@tanstack/react-query';
import { act, cleanup, screen, waitFor, within } from '@testing-library/react';
import type { UserEvent } from '@testing-library/user-event';
import { afterEach, beforeEach, expect, test, vi } from 'vitest';
import type { Claim, EvidenceApprovalRequest, Research, ResearchRevision } from '@/api/research';
import { forgetDrafts, writeDraft } from '@/conversations/drafts';
import { ResearchView } from '@/topics/research-view';
import { TOPIC_ID } from './content-helpers';
import { failure, networkError, renderApp, reply, session, stubApi } from './helpers';

let params: Record<string, string>;
const listeners = new Set<() => void>();
const push = vi.hoisted(() => vi.fn());
vi.mock('next/navigation', async () => {
  const { useSyncExternalStore } = await import('react');
  const watch = (listener: () => void) => {
    listeners.add(listener);
    return () => listeners.delete(listener);
  };
  return {
    usePathname: () => '/topics/research', useRouter: () => ({ push }),
    useSearchParams: () => new URLSearchParams(useSyncExternalStore(watch, () => params)),
  };
});
beforeEach(() => {
  params = { id: TOPIC_ID };
  push.mockReset().mockImplementation((href: string) => {
    params = Object.fromEntries(new URL(href, 'http://x').searchParams);
    listeners.forEach((listener) => listener());
  });
});
afterEach(() => {
  cleanup();
  forgetDrafts();
  focusManager.setFocused(undefined);
});

const PATH = `GET /api/v1/topics/${TOPIC_ID}/research`;
const DECIDE = `POST /api/v1/topics/${TOPIC_ID}/evidence-approvals`;
const REVIEW = `POST /api/v1/topics/${TOPIC_ID}/research-reviews`;
const uuid = (n: number) => `00000000-0000-4000-8000-${String(n).padStart(12, '0')}`;
const hashOf = (no: number) => String(no).repeat(64).slice(0, 64);
const AT = '2026-12-01T00:00:00Z';
type Decision = EvidenceApprovalRequest['decision'];
type Problems = NonNullable<ResearchRevision['approvalProblems']>;

const claim = (n: number, values: Partial<Claim> = {}): Claim => ({
  claimId: uuid(100 + n), version: 1, statement: `주장 글 ${n}`, scope: '범위', type: 'FACT', verificationStatus: 'SUPPORTED',
  evidence: [1, 2].map((at) => ({
    sourceVersionId: uuid(n * 10 + at), locator: `위치 ${at}`, relation: 'SUPPORTS', url: `https://s${n}${at}.example/`, provider: 'HTTP', versionNo: 1, fetchedAt: AT,
    review: { finding: 'DIRECT', locatorConfirmed: true, rightsConfirmed: true, superseded: false, originId: uuid(n * 10 + at + 5), expiresAt: null },
  })),
  ...values,
});
const omitted = (count: number): Partial<ResearchRevision> => ({
  omittedRefutationCount: count,
  omittedRefutations: Array.from({ length: Math.min(count, 200) }, (_, at) => (
    { researchRevision: 1, claimId: uuid(900 + at), version: 1, statement: `빠진 주장 ${at + 1}`, scope: '범위', refutingEvidenceCount: 1, confirmed: false })),
});
const TOPIC: Problems[number] = { path: 'topicId', reason: '보류하거나 반려한 주제입니다' };
const CLAIM: Problems[number] = { path: '/claims/0', reason: '근거로 확인되지 않은 사실 주장입니다(STALE)' };

/** 판정과 저장을 서버처럼 한다. 유효한 승인은 마지막 결정이 지금 회차의 승인이고 막는 이유가 없을 때만 있다. */
function open(values: Partial<ResearchRevision> = {}, start: { no?: number; last?: Research['lastDecision']; valid?: boolean } = {}) {
  const server = {
    no: 4, valid: true, last: null as Research['lastDecision'], problems: [] as Problems, count: 0, strip: [] as string[], hash: null as string | null, ...start, values,
  };
  const save = (decision: Decision) => {
    server.count += 1;
    server.valid = true;
    server.last = { approvalId: uuid(500 + server.count), researchRevision: server.no, decision, decidedAt: '2026-12-02T03:04:05Z' };
    return server.last;
  };
  const effective = () => (server.valid && server.last?.decision === 'APPROVE' && server.last.researchRevision === server.no &&
    server.problems.every(({ path }) => path === 'topicId') ? server.last.approvalId : null);
  const read = (no = server.no) => {
    const latest = no === server.no;
    const research: Record<string, unknown> = {
      researchRevision: no, checkedAt: AT, claims: [claim(1)], ...omitted(0), evidenceSubjectHash: server.hash ?? hashOf(no),
      approvalProblems: latest ? server.problems : null, effectiveApprovalId: latest ? effective() : null, ...server.values,
    };
    const body: Record<string, unknown> = { topicId: TOPIC_ID, latestRevision: server.no, lastDecision: server.last, research };
    for (const name of server.strip) {
      delete research[name];
      delete body[name];
    }
    return reply(200, body);
  };
  const api = stubApi({
    'GET /api/v1/auth/session': () => reply(200, session()),
    [PATH]: () => read(),
    ...Object.fromEntries([1, 2, 3, 4, 5].map((no) => [`${PATH}?researchRevision=${no}`, () => read(no)])),
    [DECIDE]: (init) => {
      const body = JSON.parse(String(init.body)) as EvidenceApprovalRequest;
      if (body.subjectVersion !== server.no || body.subjectHash !== (server.hash ?? hashOf(server.no))) return failure(409, 'APPROVAL_STALE');
      if (body.decision === 'APPROVE') {
        if (server.problems.length > 0) return failure(422, 'UNPROCESSABLE_REQUEST', server.problems);
        if ((body.lastDecisionId ?? null) !== (server.last?.approvalId ?? null)) return failure(409, 'APPROVAL_STALE');
      }
      const { approvalId } = save(body.decision);
      return reply(201, { approvalId, subjectId: TOPIC_ID, subjectVersion: server.no, subjectHash: body.subjectHash, decision: body.decision, decidedAt: AT });
    },
  });
  const app = renderApp(<ResearchView />);
  return {
    ...app, api, server, save,
    sent: () => api.callsTo(DECIDE).map(({ init }) => ({
      key: new Headers(init.headers).get('Idempotency-Key'), csrf: new Headers(init.headers).get('X-CSRF-Token'), body: JSON.parse(String(init.body)),
    })),
  };
}
type View = ReturnType<typeof open>;

const APPROVE = '근거 승인';
const REJECT = '근거 반려';
const WITHDRAW = '근거 승인 거두기';
const region = () => screen.findByRole('region', { name: APPROVE });
const area = async () => within(await region());
const result = async () => (await area()).getAllByRole('status')[0]!.textContent;
const press = (name: string) => screen.findByRole('button', { name });
const has = (name: string) => screen.queryByRole('button', { name }) !== null;
const group = (name: string) => within(screen.getByRole('group', { name: `${name} 확인` }));
const submit = (name: string) => group(name).getByRole('button', { name });
const decide = async (user: UserEvent, name: string) => {
  if (!screen.queryByRole('group', { name: `${name} 확인` })) await user.click(await press(name));
  await waitFor(() => expect(submit(name).getAttribute('aria-disabled')).toBe('false'));
  await user.click(submit(name));
};
const comeBack = () => act(async () => {
  focusManager.setFocused(false);
  focusManager.setFocused(true);
});
/** 다음 응답을 붙잡아 둔다. 답은 놓아줄 때의 서버로 한다. */
function hold(api: View['api'], route: string) {
  const answer = api.routes[route]!;
  const waiting: (() => Promise<void>)[] = [];
  api.routes[route] = (init) => new Promise((done) => waiting.push(async () => done(await answer(init))));
  return () => act(async () => {
    api.routes[route] = answer;
    await Promise.all(waiting.map((finish) => finish()));
  });
}
const go = (next: Record<string, string>) => act(() => {
  params = { id: TOPIC_ID, ...next };
  listeners.forEach((listener) => listener());
});
const CHANGED = '회차, 근거의 상태나 마지막 결정이 앞에서 본 것과 다릅니다. 아래를 다시 확인한 뒤 결정하세요.';
const NONE = '응답을 받지 못했습니다. 다시 읽어 보니 새로 저장된 결정은 아직 없습니다.';
const decided = (values: Partial<NonNullable<Research['lastDecision']>> = {}): NonNullable<Research['lastDecision']> => (
  { approvalId: uuid(400), researchRevision: 4, decision: 'APPROVE', decidedAt: '2026-12-02T03:04:05Z', ...values });
const slot = () => within(screen.getByRole('group', { name: '주장 1 · 근거 1 검토' }));
async function gather(user: UserEvent) {
  await user.click(slot().getByRole('button', { name: /다시 검토|고치기/ }));
  await user.click(slot().getByRole('radio', { name: /^일부만/ }));
  await user.click(slot().getByRole('button', { name: '검토 담기' }));
}

test('조회가 준 회차, 해시, 마지막 결정을 그대로 보내 승인하고 유효하다고 보인다', async () => {
  const { user, api, sent, client } = open({}, { last: decided({ decision: 'REJECT', researchRevision: 3 }) });
  (await area()).getByText(/조사 회차 3번의 근거를 반려했습니다/);
  client.setQueryData(['script-reapproval', 'user-1', 'revision', 4], {});
  await user.click(await press(APPROVE));
  const confirm = group(APPROVE);
  confirm.getByText(/회차 4번의 주장 1개와 근거 2건, 저장된 검토, 빠진 반박 0개를 함께 승인합니다/);
  confirm.getByText(/작업을 만들거나 대본과 콘텐츠의 상태를 바꾸지 않습니다/);
  confirm.getByText(/새 회차가 생기거나, 반려하거나, 사실 주장의 검토 기한이 지나거나, 검토한 원문의 본문이 바뀌면 무효가 됩니다. 저절로 되살아나지 않아/);
  confirm.getByText(/이 화면에서 다시 볼 수 없습니다.*먼저 승인했으면 그 승인을 쓰고 이 메모는 남지 않습니다/);
  expect(sent()).toHaveLength(0);
  const notes = screen.getByLabelText<HTMLTextAreaElement>('승인 메모 (선택)');
  expect(notes.maxLength).toBe(2000);
  await user.type(notes, '  표를 확인했다 '.normalize('NFD'));
  await user.click(submit(APPROVE));
  await waitFor(async () => expect(await result()).toBe('조사 회차 4번의 근거를 승인했습니다.'));
  (await area()).getByText('조사 회차 4번의 근거 승인이 지금 유효합니다.');
  (await area()).getByText(/2026.*에 승인했습니다/);
  expect(has(APPROVE)).toBe(false);
  await press(WITHDRAW);
  expect(document.activeElement).toBe(await region());
  expect(sent()).toMatchObject([{ csrf: 'csrf-1', key: expect.stringMatching(/^[0-9a-f]{32}$/) }]);
  expect(sent()[0]!.body).toStrictEqual({ decision: 'APPROVE', subjectVersion: 4, subjectHash: hashOf(4), lastDecisionId: uuid(400), notes: '표를 확인했다' });
  // 처음, 보내기 직전, 보낸 뒤
  expect(api.callsTo(PATH)).toHaveLength(3);
  expect(client.getQueryData(['script-reapproval', 'user-1', 'revision', 4])).toBeUndefined();
});

test('결정이 없던 주제는 null 을 보내고, 빈 메모는 보내지 않는다', async () => {
  const { user, sent } = open();
  (await area()).getByText('이 주제의 근거를 승인하거나 반려한 적이 없습니다.');
  await user.click(await press(APPROVE));
  await user.type(screen.getByLabelText('승인 메모 (선택)'), '   ');
  await user.click(submit(APPROVE));
  await press(WITHDRAW);
  expect(sent()[0]!.body).toStrictEqual({ decision: 'APPROVE', subjectVersion: 4, subjectHash: hashOf(4), lastDecisionId: null });
});

test('담은 검토 아래에 있다', async () => {
  open();
  const panel = await screen.findByRole('region', { name: /^담은 검토/ });
  expect(panel.compareDocumentPosition(await region()) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy();
});

test('검증 상태가 뒷받침됨이어도 이유가 있으면 승인할 수 없고, 이유의 주장으로 간다', async () => {
  const claims = Array.from({ length: 21 }, (_, at) => claim(at + 1));
  const { user, server } = open({ claims });
  await press(APPROVE);
  server.problems = [
    CLAIM, { path: 'claims/20', reason: '반증으로 검토한 근거가 있는 주장입니다' }, { path: '/omittedRefutations', reason: '빠진 반박 201개 가운데 200개만 볼 수 있습니다' },
    { path: '/unknown/3', reason: '모르는 이유' }, { path: '/claims/21', reason: '없는 주장' }, { path: '/claims/2', reason: '여섯째 이유' },
  ];
  server.values = { claims, ...omitted(201) };
  await comeBack();
  const here = within((await screen.findByText(/^지금은 승인할 수 없습니다. 이유 6개/)).parentElement!);
  expect(has(APPROVE)).toBe(false);
  await press(REJECT);
  here.getByText(/검토를 저장한 뒤 원문이 바뀐 것은 검증 상태에 드러나지 않습니다/);
  here.getByText(CLAIM.reason);
  here.getByText('/unknown/3');
  here.getByText('모르는 이유');
  here.getByText('/claims/21');
  // 다섯 개까지 펼쳐 둔다
  expect(here.getByText('여섯째 이유').closest('details')!.textContent).toMatch(/^이유 1개 더 보기/);
  expect(here.getByText('없는 주장').closest('details')).toBeNull();
  await user.click(here.getByRole('button', { name: '빠진 반박' }));
  expect(document.activeElement?.textContent).toMatch(/^반박이 풀리지 않은 채 빠진 주장 201개/);
  await user.click(here.getByRole('button', { name: '주장 21' }));
  expect(document.activeElement?.id).toBe('claim-21');
});

test('뒷받침되지 않은 상태여도 막는 이유가 없으면 승인할 수 있고, 함께 승인된다고 알린다', async () => {
  const { user } = open({ claims: [claim(1), claim(2, { type: 'OPINION', verificationStatus: 'UNVERIFIED' })] });
  await user.click(await press(APPROVE));
  group(APPROVE).getByText(/‘뒷받침됨’이 아닌 주장 1개도 들어 있습니다/);
});

test.each([
  ['approvalProblems', true], ['effectiveApprovalId', true], ['evidenceSubjectHash', false], ['lastDecision', false],
] as const)('응답에 %s 가 없으면 승인할 수 없다고 보고 다시 읽게 한다', async (name, rejectable) => {
  const { user, server } = open({}, { last: decided({ researchRevision: 3 }) });
  await press(APPROVE);
  server.strip = [name];
  await comeBack();
  await screen.findByText('지금은 승인할 수 있는지 알 수 없습니다.');
  expect(has(APPROVE)).toBe(false);
  // 보낼 값이 없으면 반려도 할 수 없다
  expect(has(REJECT)).toBe(rejectable);
  server.strip = [];
  await user.click(await press('다시 읽기'));
  await press(APPROVE);
  await press(REJECT);
  expect(await result()).toBe('');
});

test('최근 회차인데 approvalProblems 가 null 이어도 승인할 수 없다', async () => {
  open({ approvalProblems: null });
  await screen.findByText('지금은 승인할 수 있는지 알 수 없습니다.');
  expect(has(APPROVE)).toBe(false);
  await press(REJECT);
});

test('보내기 직전에 앞의 버전이 답해 값이 빠지면 보내지 않는다', async () => {
  const { user, server, sent } = open();
  await user.click(await press(APPROVE));
  server.strip = ['lastDecision'];
  await user.click(submit(APPROVE));
  await screen.findByText(/확인하는 사이 상태가 바뀌어 결정을 보내지 않았습니다/);
  expect(sent()).toHaveLength(0);
});

test('빠진 반박이 있으면 읽었다고 확인해야 승인할 수 있다', async () => {
  const { user, sent } = open(omitted(2));
  await user.click(await press(APPROVE));
  group(APPROVE).getByText(/빠진 반박 2개를 함께 승인합니다/);
  await user.click(submit(APPROVE));
  expect(sent()).toHaveLength(0);
  await user.click(group(APPROVE).getByRole('button', { name: '빠진 반박 2개 보기' }));
  expect(document.activeElement?.textContent).toMatch(/^반박이 풀리지 않은 채 빠진 주장 2개/);
  await user.click(group(APPROVE).getByRole('checkbox', { name: /빠진 주장 2개를 읽었습니다/ }));
  await user.click(submit(APPROVE));
  await press(WITHDRAW);
  expect(sent()).toHaveLength(1);
});

test.each([
  ['새 회차', (view) => (view.server.no = 5)],
  ['해시', (view) => (view.server.hash = 'f'.repeat(64))],
  ['다른 사람의 반려', (view) => view.save('REJECT')],
  ['다른 사람의 승인', (view) => view.save('APPROVE')],
  ['막는 이유', (view) => (view.server.problems = [CLAIM])],
] as [string, (view: View) => unknown][])('승인을 확인한 뒤 %s 이(가) 생기면 보내지 않고 다시 확인받는다', async (_, change) => {
  const view = open();
  const { user, sent } = view;
  await user.click(await press(APPROVE));
  await user.type(screen.getByLabelText('승인 메모 (선택)'), '쓰던 메모');
  change(view);
  await user.click(submit(APPROVE));
  await waitFor(async () => expect(await result()).toMatch(/확인하는 사이 상태가 바뀌어 결정을 보내지 않았습니다.*다시 확인한 뒤/));
  expect(screen.queryByRole('group', { name: `${APPROVE} 확인` })).toBeNull();
  expect(sent()).toHaveLength(0);
  expect(document.activeElement).toBe(await region());
  if (!has(APPROVE)) return;
  await user.click(await press(APPROVE));
  expect(screen.getByLabelText<HTMLTextAreaElement>('승인 메모 (선택)').value).toBe('쓰던 메모');
  await user.click(submit(APPROVE));
  await waitFor(async () => expect(await result()).toMatch(/근거를 승인했습니다/));
  expect(sent()).toHaveLength(1);
});

test('유효한 승인이 끝난 것만 바뀌어도 앞의 확인으로 보내지 않는다', async () => {
  const { user, server, sent } = open({}, { last: decided() });
  await user.click(await press(WITHDRAW));
  server.valid = false;
  await user.click(submit(WITHDRAW));
  await screen.findByText(/결정을 보내지 않았습니다/);
  expect(sent()).toHaveLength(0);
  await press(REJECT);
});

test('막는 이유가 새로 생긴 것은 반려를 막지 않는다', async () => {
  const { user, server, sent } = open();
  await user.click(await press(REJECT));
  server.problems = [CLAIM];
  await user.click(submit(REJECT));
  await waitFor(async () => expect(await result()).toBe('조사 회차 4번의 근거를 반려했습니다.'));
  expect(sent()).toHaveLength(1);
});

test('지금 상태를 읽지 못하면 보내지 않는다', async () => {
  const { user, api, sent } = open();
  await user.click(await press(APPROVE));
  api.routes[PATH] = networkError;
  await user.click(submit(APPROVE));
  await screen.findByText(/읽지 못해 실행하지 않았습니다/);
  // 처음과 이번뿐이다. 사람이 기다리는 동안 몰래 다시 읽지 않는다
  expect(api.callsTo(PATH)).toHaveLength(2);
  expect(sent()).toHaveLength(0);
});

test('번호로 연 최근 회차도 회차를 정하지 않고 다시 읽고, 새 회차가 생겼으면 보내지 않고 까닭을 남긴다', async () => {
  params = { id: TOPIC_ID, revision: '4' };
  const { user, api, server, sent } = open();
  await user.click(await press(APPROVE));
  server.no = 5;
  await user.click(submit(APPROVE));
  await waitFor(async () => expect(await result()).toMatch(/결정을 보내지 않았습니다. 그사이 회차 5번이 생겨 이 회차에는 결정할 수 없습니다/));
  expect(api.callsTo(PATH)).toHaveLength(1);
  expect(sent()).toHaveLength(0);
  for (const name of [APPROVE, REJECT]) expect(has(name)).toBe(false);
  expect((await area()).getByRole('link', { name: '최근 회차 보기' }).getAttribute('href')).toBe(`/topics/research?id=${TOPIC_ID}`);
});

test('지난 회차에서는 결정할 수 없고 최근 회차로 안내한다', async () => {
  params = { id: TOPIC_ID, revision: '3' };
  open({}, { last: decided() });
  await screen.findByText(/검토와 근거 승인은 최근 회차에서만 할 수 있습니다/);
  screen.getByRole('link', { name: '최근 회차 보기' });
  expect(screen.queryByRole('region', { name: APPROVE })).toBeNull();
  for (const name of [APPROVE, REJECT, WITHDRAW]) expect(has(name)).toBe(false);
});

test('담은 검토가 있으면 승인만 막고, 반려에는 저장되지 않는다고 알린다', async () => {
  const { user, sent } = open();
  await press(APPROVE);
  await gather(user);
  (await area()).getByText('저장하지 않은 검토가 있어 승인할 수 없습니다.');
  (await area()).getByText(/담은 검토 1건을 저장하거나 비우세요/);
  expect(has(APPROVE)).toBe(false);
  await user.click(await press(REJECT));
  group(REJECT).getByText(/담은 검토 1건과 쓰던 검토 0건은 저장되지 않고/);
  expect(group(REJECT).queryByText(/무효가 됩니다|합성은 실패/)).toBeNull();
  await user.click(submit(REJECT));
  await waitFor(async () => expect(await result()).toMatch(/반려했습니다/));
  // 결정한 뒤에도 담은 검토를 잃지 않는다
  screen.getByText('담은 검토 1건');
  expect(sent()).toHaveLength(1);
  await user.click(slot().getByRole('button', { name: '빼기' }));
  await press(APPROVE);
});

test('담지 않고 쓰던 검토가 있어도 승인을 막고 그 자리로 간다', async () => {
  const { user } = open();
  await press(APPROVE);
  await user.click(slot().getByRole('button', { name: '다시 검토' }));
  (await area()).getByText(/담지 않고 쓰던 검토 1건을 담거나 취소하세요/);
  expect(has(APPROVE)).toBe(false);
  await user.click(await press('쓰던 검토로 가기'));
  expect(document.activeElement?.id).toBe('claim-1-evidence-1');
  await comeBack();
  await user.click(slot().getByRole('button', { name: '취소' }));
  await press(APPROVE);
});

test('검토를 저장하는 동안에는 둘 다 막고, 저장한 회차는 바뀌었다고 하지 않는다', async () => {
  const { user, api, server } = open();
  await press(APPROVE);
  await gather(user);
  let finish: (response: Response) => void = () => {};
  api.routes[REVIEW] = () => new Promise((done) => (finish = done));
  await user.click(await press('담은 검토 저장'));
  await user.click(await press('검토 저장'));
  (await area()).getByText(/검토를 저장하고 있어 지금은 승인하거나 반려할 수 없습니다/);
  for (const name of [APPROVE, REJECT]) expect(has(name)).toBe(false);
  server.no = 5;
  await act(async () => finish(reply(201, { topicId: TOPIC_ID, researchRevision: 5 })));
  await screen.findByRole('heading', { name: '조사 회차 5 최근' });
  await press(APPROVE);
  expect(await result()).toBe('');
});

test('다른 회차에서 담은 검토가 남아 있으면 둘 다 막는다', async () => {
  writeDraft('user-1', `research-review-${TOPIC_ID}`, JSON.stringify({
    base: 3, origins: {}, asked: [],
    entries: [{ claimId: uuid(101), sourceVersionId: uuid(11), locator: '위치 1', before: null, values: { finding: 'PARTIAL', locatorConfirmed: true, rightsConfirmed: true, expiresAt: null } }],
  }));
  open();
  (await area()).getByText(/지금은 승인하거나 반려할 수 없습니다. 화면 위쪽의 알림부터/);
  for (const name of [APPROVE, REJECT]) expect(has(name)).toBe(false);
});

test('보내기 직전에 다시 읽는 사이 검토를 쓰기 시작하면 승인을 보내지 않고, 까닭이 풀리면 말도 거두고 확인을 저절로 열지 않는다', async () => {
  const { user, api, sent } = open();
  await user.click(await press(APPROVE));
  await user.type(screen.getByLabelText('승인 메모 (선택)'), '메모');
  const finish = hold(api, PATH);
  await user.click(submit(APPROVE));
  await waitFor(() => expect(api.callsTo(PATH)).toHaveLength(2));
  await user.click(slot().getByRole('button', { name: '다시 검토' }));
  await finish();
  await waitFor(async () => expect(await result()).toBe('저장하지 않은 검토가 생겨 결정을 보내지 않았습니다. '));
  await user.click(slot().getByRole('button', { name: '취소' }));
  await press(APPROVE);
  expect(await result()).toBe('');
  expect(screen.queryByRole('group', { name: `${APPROVE} 확인` })).toBeNull();
  // 다시 쓰기 시작해도 지난 이야기를 되살리지 않는다
  await user.click(slot().getByRole('button', { name: '다시 검토' }));
  expect(await result()).toBe('');
  await user.click(slot().getByRole('button', { name: '취소' }));
  await user.click(await press(APPROVE));
  expect(screen.getByLabelText<HTMLTextAreaElement>('승인 메모 (선택)').value).toBe('메모');
  expect(sent()).toHaveLength(0);
});

test('막는 이유가 있거나 보류한 주제여도 반려하고, 유효한 승인은 거둔다고 적는다', async () => {
  const { user, server, sent } = open({}, { last: decided() });
  server.problems = [TOPIC];
  await comeBack();
  (await area()).getByText(/^유효한 승인이 있지만, 지금 이 근거를 새로 승인할 수는 없습니다/);
  (await area()).getByText('조사 회차 4번의 근거 승인이 지금 유효합니다.');
  (await area()).getByText(TOPIC.reason);
  expect(has(APPROVE)).toBe(false);
  await user.click(await press(WITHDRAW));
  group(WITHDRAW).getByText(/지금 유효한 승인이 무효가 됩니다/);
  group(WITHDRAW).getByText(/연결한 대본의 승인도 함께 무효가 됩니다. 대본을 근거에 연결하는 기능은 아직 없어/);
  group(WITHDRAW).getByText(/이 승인으로 1차 확인을 한 제작이 있으면, 완성본을 만드는 중인 합성은 실패로 끝납니다/);
  await user.click(submit(WITHDRAW));
  await waitFor(async () => expect(await result()).toBe('조사 회차 4번의 근거를 반려했습니다.'));
  expect(sent()[0]!.body).toStrictEqual({ decision: 'REJECT', subjectVersion: 4, subjectHash: hashOf(4), lastDecisionId: uuid(400) });
  await press(REJECT);
});

test.each([
  ['승인', { last: decided({ researchRevision: 3 }) }, /조사 회차 3번의 근거를 승인했습니다.*지금은 그 승인이 유효하지 않습니다.*바뀌었을 수 있습니다/],
  ['같은 회차의 승인', { last: decided(), valid: false }, /조사 회차 4번의 근거를 승인했습니다.*지금은 그 승인이 유효하지 않습니다/],
  ['반려', { last: decided({ decision: 'REJECT', researchRevision: 2 }) }, /조사 회차 2번의 근거를 반려했습니다/],
] as [string, Parameters<typeof open>[1], RegExp][])('마지막 결정이 유효하지 않으면 사실만 적는다 (%s)', async (_, start, text) => {
  open({}, start);
  (await area()).getByText(text);
  expect(screen.queryByText(/지금 유효합니다/)).toBeNull();
  await press(APPROVE);
});

test('저장한 뒤 다시 읽기 전에는 같은 것을 다시 누르게 하지 않고, 읽지 못하면 다시 읽게 한다', async () => {
  const { user, api } = open();
  const read = api.routes[PATH]!;
  const save = api.routes[DECIDE]!;
  await user.click(await press(APPROVE));
  api.routes[DECIDE] = (init) => {
    api.routes[PATH] = () => failure(400, 'VALIDATION_FAILED');
    return save(init);
  };
  await user.click(submit(APPROVE));
  await waitFor(async () => expect(await result()).toBe('결정을 저장했습니다. 지금 상태는 읽지 못했습니다.'));
  for (const name of [APPROVE, REJECT]) expect(has(name)).toBe(false);
  api.routes[PATH] = read;
  await user.click(await press('다시 읽기'));
  await waitFor(async () => expect(await result()).toBe('조사 회차 4번의 근거를 승인했습니다.'));
});

test('결정한 뒤 다른 결정이 생기면 앞의 결과를 거두고 바뀌었다고 알린다', async () => {
  const { user, save } = open();
  await decide(user, APPROVE);
  await waitFor(async () => expect(await result()).toBe('조사 회차 4번의 근거를 승인했습니다.'));
  save('REJECT');
  await comeBack();
  await waitFor(async () => expect(await result()).toBe('회차, 근거의 상태나 마지막 결정이 앞에서 본 것과 다릅니다. 아래를 다시 확인한 뒤 결정하세요.'));
});

test('응답을 잃었는데 저장되지 않았으면 같은 내용은 같은 키로, 바뀐 내용은 새 키로 보낸다', async () => {
  const { user, api, sent } = open();
  const save = api.routes[DECIDE]!;
  api.routes[DECIDE] = () => failure(500, 'INTERNAL_ERROR');
  await decide(user, APPROVE);
  await screen.findByText(/같은 내용으로 다시 누르면 같은 요청으로 보냅니다/);
  await waitFor(async () => expect(await result()).toBe('응답을 받지 못했습니다. 다시 읽어 보니 새로 저장된 결정은 아직 없습니다.'));
  // 사람이 누르기 전에는 다시 보내지 않는다
  expect(sent()).toHaveLength(1);
  await decide(user, APPROVE);
  await waitFor(() => expect(sent()).toHaveLength(2));
  await user.type(screen.getByLabelText('승인 메모 (선택)'), '고침');
  await decide(user, APPROVE);
  await waitFor(() => expect(sent()).toHaveLength(3));
  await user.clear(screen.getByLabelText('승인 메모 (선택)'));
  api.routes[DECIDE] = save;
  await decide(user, APPROVE);
  await waitFor(async () => expect(await result()).toMatch(/승인했습니다/));
  const [first, second, third, fourth] = sent();
  expect(second).toEqual(first);
  expect(third!.key).not.toBe(first!.key);
  expect(fourth).toEqual(first);
});

test.each([
  ['같은 결정', 'APPROVE', /^응답을 받지 못했지만 다시 읽어 보니 같은 결정\(회차 4번 승인\)이 저장돼 있습니다. 보낸 결정인지, 적은 메모가 남았는지는 알 수 없습니다.$/],
  ['다른 결정', 'REJECT', /^응답을 받지 못했습니다. 다시 읽어 보니 다른 결정\(회차 4번 반려\)이 마지막입니다. 보낸 결정이 그 앞에 저장됐는지는 알 수 없습니다.$/],
] as const)('응답을 잃은 뒤 %s 이 있으면 단정하지 않고 알린다', async (_, decision, text) => {
  const { user, api, save, sent } = open();
  api.routes[DECIDE] = () => {
    save(decision);
    return networkError();
  };
  await decide(user, APPROVE);
  await waitFor(async () => expect(await result()).toMatch(text));
  expect(screen.queryByRole('alert')).toBeNull();
  expect(sent()).toHaveLength(1);
});

test('새 회차에 있는 같은 종류의 결정은 보낸 결정과 같다고 하지 않는다', async () => {
  const { user, api, server, save } = open();
  api.routes[DECIDE] = () => {
    server.no = 5;
    save('APPROVE');
    return networkError();
  };
  await decide(user, APPROVE);
  await waitFor(async () => expect(await result()).toMatch(/다른 결정\(회차 5번 승인\)이 마지막입니다/));
});

test('응답도 잃고 다시 읽지도 못하면 저장됐는지 모른다고 하고 다시 읽게 한다', async () => {
  const { user, api, save } = open();
  const read = api.routes[PATH]!;
  api.routes[DECIDE] = () => {
    save('REJECT');
    api.routes[PATH] = () => failure(400, 'VALIDATION_FAILED');
    return networkError();
  };
  await decide(user, REJECT);
  await waitFor(async () => expect(await result()).toMatch(/지금 상태도 읽지 못해, 보낸 결정이 저장됐는지 알 수 없습니다/));
  api.routes[PATH] = read;
  await user.click(await press('다시 읽기'));
  await waitFor(async () => expect(await result()).toMatch(/같은 결정\(회차 4번 반려\)이 저장돼 있습니다/));
});

test.each([
  ['APPROVAL_STALE', /결정을 저장하지 않았습니다. 확인한 뒤 새 회차나 다른 결정이 생겼거나/],
  ['CONTENT_STATE_CONFLICT', /보관한 채널에는 결정을 새로 저장할 수 없습니다/],
  ['IDEMPOTENCY_CONFLICT', /같은 요청 번호로 다른 내용이 이미 저장돼 있어/],
] as const)('%s 면 다시 읽고 이유를 남긴 채 처음부터 확인받는다', async (code, text) => {
  const { user, api, sent } = open();
  await press(APPROVE);
  await user.click(slot().getByRole('button', { name: '다시 검토' }));
  const save = api.routes[DECIDE]!;
  api.routes[DECIDE] = () => failure(409, code);
  await user.click(await press(REJECT));
  await user.type(screen.getByLabelText('반려 메모 (선택)'), '메모');
  await user.click(submit(REJECT));
  await screen.findByText(text);
  await waitFor(() => expect(screen.queryByRole('group', { name: `${REJECT} 확인` })).toBeNull());
  expect(api.callsTo(PATH)).toHaveLength(3);
  expect(screen.getAllByRole('alert')).toHaveLength(1);
  expect(document.activeElement).toBe(await region());
  // 쓰던 검토와 메모는 남는다
  slot().getByRole('button', { name: '검토 담기' });
  api.routes[DECIDE] = save;
  await user.click(await press(REJECT));
  expect(screen.getByLabelText<HTMLTextAreaElement>('반려 메모 (선택)').value).toBe('메모');
  await user.click(submit(REJECT));
  await waitFor(async () => expect(await result()).toMatch(/반려했습니다/));
  expect(screen.queryByText(text)).toBeNull();
  const [first, second] = sent();
  expect(second!.key === first!.key).toBe(code !== 'IDEMPOTENCY_CONFLICT');
});

test('번호로 연 회차가 409 로 앞선 회차가 돼도 이유가 남는다', async () => {
  params = { id: TOPIC_ID, revision: '4' };
  const { user, api, server } = open();
  api.routes[DECIDE] = () => {
    server.no = 5;
    return failure(409, 'APPROVAL_STALE');
  };
  await decide(user, APPROVE);
  await screen.findByText(/그사이 회차 5번이 생겨 이 회차에는 결정할 수 없습니다/);
  (await area()).getByText(/· APPROVAL_STALE$/);
});

test('422 면 다시 읽은 이유를 보이고 응답의 이유를 겹쳐 적지 않는다', async () => {
  const { user, api, server } = open();
  const problems = [CLAIM];
  api.routes[DECIDE] = () => {
    server.problems = problems;
    return failure(422, 'UNPROCESSABLE_REQUEST', problems);
  };
  await decide(user, APPROVE);
  await screen.findByText(/아래의 승인할 수 없는 이유를 확인하세요/);
  expect(screen.getAllByText(new RegExp(CLAIM.reason.slice(0, 20)))).toHaveLength(1);
  await press('주장 1');
  expect(has(APPROVE)).toBe(false);
  await press(REJECT);
});

test('422 뒤에 이유가 사라졌으면 응답의 이유를 보인다', async () => {
  const { user, api } = open();
  api.routes[DECIDE] = () => failure(422, 'UNPROCESSABLE_REQUEST', [CLAIM]);
  await decide(user, APPROVE);
  await screen.findByText(new RegExp(CLAIM.reason.slice(0, 20)));
  await press(APPROVE);
});

test('REVIEWER 가 아니면 둘 다 거두고, 다시 읽거나 새 회차가 생겨도 이유가 남는다', async () => {
  const { user, api, server } = open();
  api.routes[DECIDE] = () => failure(403, 'CHANNEL_ACCESS_DENIED');
  await decide(user, APPROVE);
  await screen.findByText(/REVIEWER 이상만 할 수 있습니다. 채널 관리자/);
  await user.click(await press('상태 다시 확인'));
  server.no = 5;
  await comeBack();
  await screen.findByRole('heading', { name: '조사 회차 5 최근' });
  screen.getByText(/REVIEWER 이상만 할 수 있습니다. 채널 관리자/);
  for (const name of [APPROVE, REJECT]) expect(has(name)).toBe(false);
});

test('승인만 404 면 같은 키로 다시 보낼 수 있고, 조회도 404 면 내용을 가린다', async () => {
  const { user, api, sent } = open();
  api.routes[DECIDE] = () => failure(404, 'RESOURCE_NOT_FOUND');
  await decide(user, APPROVE);
  await screen.findByText(/서버를 새 버전으로 바꾸는 중일 수 있습니다/);
  const read = api.routes[PATH]!;
  api.routes[PATH] = (init) => (sent().length > 1 ? failure(404, 'RESOURCE_NOT_FOUND') : read(init));
  await decide(user, APPROVE);
  await screen.findByText('찾을 수 없습니다');
  await waitFor(() => expect(screen.queryByRole('region', { name: APPROVE })).toBeNull());
  expect(sent()[1]).toEqual(sent()[0]);
});

test('승인을 보내는 동안 반려를 감추고 메모를 고치지 못하게 한다', async () => {
  const { user, api } = open();
  let finish: (response: Response) => void = () => {};
  api.routes[DECIDE] = () => new Promise((done) => (finish = done));
  await user.click(await press(APPROVE));
  expect(has(REJECT)).toBe(true);
  await user.click(submit(APPROVE));
  await waitFor(() => expect(api.callsTo(DECIDE)).toHaveLength(1));
  expect(has(REJECT)).toBe(false);
  expect(screen.getByLabelText<HTMLTextAreaElement>('승인 메모 (선택)').readOnly).toBe(true);
  await act(async () => finish(failure(400, 'VALIDATION_FAILED', [{ path: 'notes', reason: '쓸 수 없는 문자가 있습니다' }])));
  await screen.findByText(/쓸 수 없는 문자가 있습니다/);
  await press(REJECT);
});

test('응답을 잃은 뒤 같은 요청이 409 로 거절되면 앞의 요청도 저장되지 않은 것이라 결과를 거둔다', async () => {
  const { user, api } = open();
  api.routes[DECIDE] = networkError;
  await decide(user, APPROVE);
  await waitFor(async () => expect(await result()).toMatch(/새로 저장된 결정은 아직 없습니다/));
  api.routes[DECIDE] = () => failure(409, 'CONTENT_STATE_CONFLICT');
  await decide(user, APPROVE);
  await screen.findByText(/보관한 채널에는/);
  expect(await result()).toBe('');
});

/** 서버에는 저장됐고 응답은 오지 않은 동안 화면이 다시 읽었다. */
async function decideSlowly(view: View, name: string) {
  const save = view.api.routes[DECIDE]!;
  let answer: () => void = () => {};
  view.api.routes[DECIDE] = async (init) => {
    const saved = await save(init);
    return new Promise((done) => (answer = () => done(saved)));
  };
  await decide(view.user, name);
  await waitFor(() => expect(view.sent()).toHaveLength(1));
  await comeBack();
  await screen.findByText(/앞서 누른 결정의 응답을 기다리고 있습니다/);
  view.api.routes[DECIDE] = save;
  return () => act(async () => answer());
}

test('응답을 기다리는 동안 다시 읽어도 내 결정을 남의 것이라 하지 않고 다른 결정을 막는다', async () => {
  const view = open();
  const { user } = view;
  await user.click(await press(REJECT));
  await user.type(screen.getByLabelText('반려 메모 (선택)'), '쓰던 반려');
  await user.click(group(REJECT).getByRole('button', { name: '취소' }));
  const answer = await decideSlowly(view, APPROVE);
  (await area()).getByText('조사 회차 4번의 근거 승인이 지금 유효합니다.');
  expect(await result()).toBe('');
  for (const name of [APPROVE, REJECT, WITHDRAW]) expect(has(name)).toBe(false);
  await answer();
  await waitFor(async () => expect(await result()).toBe('조사 회차 4번의 근거를 승인했습니다.'));
  await user.click(await press(WITHDRAW));
  expect(screen.getByLabelText<HTMLTextAreaElement>('반려 메모 (선택)').value).toBe('쓰던 반려');
});

test('응답을 기다리는 동안 새 회차까지 읽었으면 응답이 온 뒤 바뀌었다고 알린다', async () => {
  const view = open();
  const answer = await decideSlowly(view, APPROVE);
  view.server.no = 5;
  await comeBack();
  await screen.findByRole('heading', { name: '조사 회차 5 최근' });
  expect(await result()).toBe('');
  await answer();
  await waitFor(async () => expect(await result()).toBe(`조사 회차 4번의 근거를 승인했습니다.${CHANGED}`));
});

test('보낸 메모는 비워서 다음 결정에 붙지 않고, 다른 결정의 메모는 남는다', async () => {
  const { user, sent } = open();
  await user.click(await press(REJECT));
  await user.type(screen.getByLabelText('반려 메모 (선택)'), '반려 메모');
  await user.click(group(REJECT).getByRole('button', { name: '취소' }));
  await user.click(await press(APPROVE));
  await user.type(screen.getByLabelText('승인 메모 (선택)'), '승인 메모');
  await user.click(submit(APPROVE));
  await decide(user, WITHDRAW);
  await decide(user, APPROVE);
  await press(WITHDRAW);
  expect(sent().map(({ body }) => body.notes)).toEqual(['승인 메모', '반려 메모', undefined]);
});

test('거절된 뒤 이 화면에서 검토를 저장해 새 회차가 되면 앞 회차의 거절을 거둔다', async () => {
  const { user, api, server } = open();
  api.routes[DECIDE] = () => {
    server.problems = [CLAIM];
    return failure(422, 'UNPROCESSABLE_REQUEST', [CLAIM]);
  };
  await decide(user, APPROVE);
  await screen.findByText(/아래의 승인할 수 없는 이유를 확인하세요/);
  await gather(user);
  api.routes[REVIEW] = () => {
    Object.assign(server, { no: 5, problems: [] });
    return reply(201, { topicId: TOPIC_ID, researchRevision: 5 });
  };
  await user.click(await press('담은 검토 저장'));
  await user.click(await press('검토 저장'));
  await screen.findByRole('heading', { name: '조사 회차 5 최근' });
  await press(APPROVE);
  expect(screen.queryByText(/· UNPROCESSABLE_REQUEST$/)).toBeNull();
});

test('거절된 뒤 다른 사람이 만든 회차를 읽으면 이유는 남기고 앞 회차의 위치는 뺀다', async () => {
  const { user, api, server } = open();
  api.routes[DECIDE] = () => {
    server.no = 5;
    return failure(422, 'UNPROCESSABLE_REQUEST', [CLAIM]);
  };
  await decide(user, APPROVE);
  await screen.findByRole('heading', { name: '조사 회차 5 최근' });
  screen.getByText(/· UNPROCESSABLE_REQUEST$/);
  expect(screen.queryByText(CLAIM.path)).toBeNull();
});

test('내 결정과 다른 사람이 만든 새 회차가 한 번에 읽히면 바뀌었다고 알린다', async () => {
  const { user, api, server } = open();
  const save = api.routes[DECIDE]!;
  api.routes[DECIDE] = async (init) => {
    const saved = await save(init);
    server.no = 5;
    return saved;
  };
  await decide(user, APPROVE);
  await waitFor(async () => expect(await result()).toBe(`조사 회차 4번의 근거를 승인했습니다.${CHANGED}`));
});

test('바뀌었다는 말은 확인을 다시 열거나 처음과 같아지면 거두고, 그 뒤에 또 바뀌면 다시 알린다', async () => {
  const { user, server } = open();
  await press(APPROVE);
  server.problems = [CLAIM];
  await comeBack();
  await waitFor(async () => expect(await result()).toBe(CHANGED));
  server.problems = [];
  await comeBack();
  await waitFor(async () => expect(await result()).toBe(''));
  server.no = 5;
  await comeBack();
  await waitFor(async () => expect(await result()).toBe(CHANGED));
  await user.click(await press(APPROVE));
  expect(await result()).toBe('');
  server.hash = 'f'.repeat(64);
  await comeBack();
  await waitFor(async () => expect(await result()).toBe(CHANGED));
});

test('보내지 않았다는 말도 확인을 다시 열면 거둔다', async () => {
  const { user, server } = open();
  await user.click(await press(APPROVE));
  server.hash = 'f'.repeat(64);
  await user.click(submit(APPROVE));
  await waitFor(async () => expect(await result()).toMatch(/^확인하는 사이 상태가 바뀌어/));
  await user.click(await press(APPROVE));
  expect(await result()).toBe('');
});

test.each([[409, 'APPROVAL_STALE'], [422, 'UNPROCESSABLE_REQUEST']] as const)('%i 뒤에 다시 읽지 못하면 읽었다고 하지 않고 다시 읽게 한다', async (status, code) => {
  const { user, api } = open();
  const read = api.routes[PATH]!;
  api.routes[DECIDE] = () => {
    api.routes[PATH] = () => failure(400, 'VALIDATION_FAILED');
    return failure(status, code);
  };
  await decide(user, APPROVE);
  await screen.findByText(/지금 상태는 읽지 못했습니다. 다시 읽은 뒤 결정하세요/);
  expect(screen.queryByText(/다시 읽은 내용을 확인하세요/)).toBeNull();
  api.routes[PATH] = read;
  await user.click(await press('다시 읽기'));
  await screen.findByText(/다시 읽은 내용을 확인하세요/);
  expect(has('다시 읽기')).toBe(false);
});

test('승인을 보내는 동안 검토를 쓰기 시작해도 응답이 오면 이어서 결정할 수 있다', async () => {
  const { user, api } = open();
  const finish = hold(api, DECIDE);
  await decide(user, APPROVE);
  await waitFor(() => expect(api.callsTo(DECIDE)).toHaveLength(1));
  await user.click(slot().getByRole('button', { name: '다시 검토' }));
  await screen.findByText(/앞서 누른 결정의 응답을 기다리고 있습니다/);
  expect(has(REJECT)).toBe(false);
  await finish();
  await press(WITHDRAW);
  expect(screen.queryByText(/앞서 누른 결정의 응답/)).toBeNull();
});

test('응답을 잃은 반려가 늦게 저장될 수 있으면 승인할 때 알린다', async () => {
  const { user, api, save } = open();
  const LATE = /응답을 받지 못한 앞의 반려가 늦게 저장되면 이 승인이 무효가 될 수 있습니다/;
  api.routes[DECIDE] = networkError;
  await decide(user, REJECT);
  await waitFor(async () => expect(await result()).toBe(NONE));
  await user.click(await press(APPROVE));
  group(APPROVE).getByText(LATE);
  // 반려가 보이면 그 뒤의 승인은 무효가 되지 않는다
  save('REJECT');
  await comeBack();
  await waitFor(async () => expect(await result()).toMatch(/같은 결정/));
  await user.click(await press(APPROVE));
  expect(screen.queryByText(LATE)).toBeNull();
});

test('응답을 잃은 승인은 늦게 저장된다고 알릴 것이 없다', async () => {
  const { user, api } = open();
  api.routes[DECIDE] = networkError;
  await decide(user, APPROVE);
  await waitFor(async () => expect(await result()).toBe(NONE));
  expect(screen.queryByText(/늦게 저장되면/)).toBeNull();
});

test('응답을 잃은 뒤 한 번 답이 나면 다시 읽는 동안 말을 바꾸지 않는다', async () => {
  const { user, api } = open();
  let finish = hold(api, PATH);
  await finish();
  await user.click(await press(APPROVE));
  api.routes[DECIDE] = () => {
    finish = hold(api, PATH);
    return networkError();
  };
  await user.click(submit(APPROVE));
  await waitFor(async () => expect(await result()).toBe('응답을 받지 못했습니다. 저장됐는지 다시 읽고 있습니다.'));
  await finish();
  await waitFor(async () => expect(await result()).toBe(NONE));
  finish = hold(api, PATH);
  await comeBack();
  expect(await result()).toBe(NONE);
  await finish();
});

test('앞의 요청이 어떻게 됐는지 말해 주지 않는 거절이면 잃은 응답의 안내를 거두지 않는다', async () => {
  const { user, api } = open();
  const refuse = async (name: string, status: number, code: 'CSRF_TOKEN_INVALID' | 'IDEMPOTENCY_CONFLICT' | 'CONTENT_STATE_CONFLICT') => {
    api.routes[DECIDE] = () => failure(status, code);
    await decide(user, name);
    await screen.findByText(new RegExp(`· ${code}$`));
    await waitFor(async () => expect(await result()).toBe(NONE));
  };
  api.routes[DECIDE] = networkError;
  await decide(user, APPROVE);
  await waitFor(async () => expect(await result()).toBe(NONE));
  await refuse(APPROVE, 403, 'CSRF_TOKEN_INVALID');
  await refuse(APPROVE, 409, 'IDEMPOTENCY_CONFLICT');
  // 다른 내용의 거절이다
  await user.click(await press(REJECT));
  await user.type(screen.getByLabelText('반려 메모 (선택)'), '다름');
  await refuse(REJECT, 409, 'CONTENT_STATE_CONFLICT');
});

test('최근 회차를 본 뒤 앞선 회차로 가도 그사이 생긴 회차라고 하지 않는다', async () => {
  open();
  await press(APPROVE);
  await go({ revision: '3' });
  await screen.findByText(/검토와 근거 승인은 최근 회차에서만/);
  expect(screen.queryByRole('region', { name: APPROVE })).toBeNull();
});

test('번호로 연 회차에서 검토를 저장하면 최근 주소로 옮기기 전에도 그사이 생긴 회차라고 하지 않는다', async () => {
  params = { id: TOPIC_ID, revision: '4' };
  push.mockImplementation(() => {});
  const { user, api, server } = open();
  await press(APPROVE);
  await gather(user);
  api.routes[REVIEW] = () => {
    server.no = 5;
    return reply(201, { topicId: TOPIC_ID, researchRevision: 5 });
  };
  await user.click(await press('담은 검토 저장'));
  await user.click(await press('검토 저장'));
  await screen.findByText(/앞선 회차입니다. 최근 회차는 5번입니다/);
  expect(screen.queryByRole('region', { name: APPROVE })).toBeNull();
});

test('방금 저장한 회차를 아직 읽지 못했으면 담은 검토가 없어도 둘 다 막는다', async () => {
  const { user, api } = open();
  await press(APPROVE);
  await gather(user);
  // 앞선 회차를 답하는 서버다
  api.routes[REVIEW] = () => reply(201, { topicId: TOPIC_ID, researchRevision: 5 });
  await user.click(await press('담은 검토 저장'));
  await user.click(await press('검토 저장'));
  await screen.findByText(/저장한 회차 5번을 읽고 있습니다/);
  (await area()).getByText(/지금은 승인하거나 반려할 수 없습니다. 화면 위쪽의 알림부터/);
  for (const name of [APPROVE, REJECT]) expect(has(name)).toBe(false);
});

test('이미 읽고 있던 것을 쓰지 않고 누른 뒤에 새로 읽는다', async () => {
  const { user, api, sent } = open();
  await user.click(await press(APPROVE));
  const finish = hold(api, PATH);
  await comeBack();
  expect(api.callsTo(PATH)).toHaveLength(2);
  await user.click(submit(APPROVE));
  await waitFor(() => expect(api.callsTo(PATH)).toHaveLength(3));
  await finish();
  await waitFor(() => expect(sent()).toHaveLength(1));
});

test('앞의 결정이 어떻게 됐는지 모른 채 다른 결정을 보내는 동안, 그 결정을 남의 것이라 하지 않는다', async () => {
  const view = open();
  const save = view.api.routes[DECIDE]!;
  view.api.routes[DECIDE] = networkError;
  await decide(view.user, REJECT);
  await waitFor(async () => expect(await result()).toBe(NONE));
  view.api.routes[DECIDE] = save;
  await view.user.click(await press(APPROVE));
  let answer = () => {};
  view.api.routes[DECIDE] = async (init) => {
    const saved = await save(init);
    return new Promise((done) => (answer = () => done(saved)));
  };
  await view.user.click(submit(APPROVE));
  await waitFor(() => expect(view.sent()).toHaveLength(2));
  await comeBack();
  await screen.findByText(/앞서 누른 결정의 응답을 기다리고 있습니다/);
  expect(await result()).toBe('');
  await act(async () => answer());
  await waitFor(async () => expect(await result()).toBe('조사 회차 4번의 근거를 승인했습니다.'));
});

test('응답을 잃은 반려가 앞 회차의 것이면 새 회차의 승인을 무효로 만들지 않으므로 알리지 않는다', async () => {
  const { user, api, server } = open();
  api.routes[DECIDE] = networkError;
  await decide(user, REJECT);
  await waitFor(async () => expect(await result()).toBe(NONE));
  server.no = 5;
  await comeBack();
  await screen.findByRole('heading', { name: '조사 회차 5 최근' });
  await user.click(await press(APPROVE));
  expect(screen.queryByText(/늦게 저장되면/)).toBeNull();
});

test('검토를 저장하는 동안 닫힌 반려 확인은 저장이 실패해도 저절로 열리지 않는다', async () => {
  const { user, api } = open();
  await press(APPROVE);
  await gather(user);
  await user.click(await press(REJECT));
  api.routes[REVIEW] = () => reply(201, {});
  const finish = hold(api, REVIEW);
  await user.click(await press('담은 검토 저장'));
  await user.click(await press('검토 저장'));
  await waitFor(() => expect(has(REJECT)).toBe(false));
  api.routes[REVIEW] = () => failure(409, 'CONTENT_STATE_CONFLICT');
  await finish();
  await press(REJECT);
  expect(screen.queryByRole('group', { name: `${REJECT} 확인` })).toBeNull();
});
