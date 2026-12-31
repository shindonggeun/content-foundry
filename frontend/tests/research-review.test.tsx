import { act, cleanup, fireEvent, screen, waitFor, within } from '@testing-library/react';
import type { UserEvent } from '@testing-library/user-event';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import type { Claim, Evidence, Research, ResearchRevision } from '@/api/research';
import { forgetDrafts, readDraft } from '@/conversations/drafts';
import { ResearchView } from '@/topics/research-view';
import { TOPIC_ID } from './content-helpers';
import { failure, networkError, renderApp, reply, session, stubApi } from './helpers';

// UTC 인 CI 에서도 이 기기의 시각과 UTC 를 섞은 것이 드러나야 한다
process.env.TZ = 'Asia/Seoul';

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
});

const PATH = `GET /api/v1/topics/${TOPIC_ID}/research`;
const SAVE = `POST /api/v1/topics/${TOPIC_ID}/research-reviews`;
const DRAFT = `research-review-${TOPIC_ID}`;
const uuid = (n: number) => `00000000-0000-4000-8000-${String(n).padStart(12, '0')}`;

type Review = NonNullable<Evidence['review']>;
const reviewed = (values: Partial<Review> = {}): Review => ({
  finding: 'PARTIAL', locatorConfirmed: true, rightsConfirmed: true, superseded: false, originId: uuid(90), expiresAt: null, ...values,
});
const cite = (n: number, values: Partial<Evidence> = {}): Evidence => ({
  sourceVersionId: uuid(n), locator: `위치 ${n}`, relation: 'SUPPORTS', url: `https://s${n}.example/`, provider: 'HTTP', versionNo: 1,
  fetchedAt: '2026-11-01T00:00:00Z', review: null, ...values,
});
const claim = (n: number, evidence: Evidence[]): Claim => ({
  claimId: uuid(100 + n), version: 1, statement: `주장 글 ${n}`, scope: '범위', type: 'FACT', verificationStatus: 'UNAVAILABLE', evidence,
});
const research = (claims: Claim[], researchRevision = 1, latestRevision = researchRevision): Research => ({
  topicId: TOPIC_ID, latestRevision,
  research: { researchRevision, checkedAt: '2026-12-01T00:00:00Z', claims, omittedRefutationCount: 0, omittedRefutations: [] } satisfies ResearchRevision,
});
const two = (no = 1) => research([claim(1, [cite(1), cite(2)])], no);

function open(body: Research, save?: () => Response | Promise<Response>) {
  const api = stubApi({
    'GET /api/v1/auth/session': () => reply(200, session()), [PATH]: () => reply(200, body), ...(save && { [SAVE]: save }),
  });
  return { ...api, ...renderApp(<ResearchView />) };
}
const saved = (researchRevision: number, topicId = TOPIC_ID) => reply(201, { topicId, researchRevision });
const slot = (claimNo: number, no: number) => within(screen.getByRole('group', { name: `주장 ${claimNo} · 근거 ${no} 검토` }));
const panel = () => within(screen.getByRole('region', { name: /^담은 검토/ }));
const click = (user: UserEvent, name: string | RegExp, scope: ReturnType<typeof within> = screen as never) =>
  user.click(scope.getByRole('button', { name }));

async function gather(user: UserEvent, no: number, finding = /^직접 뒷받침/, claimNo = 1) {
  const at = slot(claimNo, no);
  await click(user, /검토하기|다시 검토|고치기/, at);
  await user.click(at.getByRole('radio', { name: finding }));
  for (const box of at.getAllByRole<HTMLInputElement>('checkbox')) if (!box.checked) await user.click(box);
  await click(user, '검토 담기', at);
}
const origin = (name: string) => within(panel().getByRole('radiogroup', { name: new RegExp(`^${name}`) }));
const separate = (user: UserEvent, name: string) => user.click(origin(name).getByRole('radio', { name: /따로 된 원자료/ }));
const sameAs = async (user: UserEvent, name: string, target: number) => {
  await user.click(origin(name).getByRole('radio', { name: /같은 원자료입니다/ }));
  await user.selectOptions(origin(name).getByRole('combobox'), uuid(target));
};
async function confirmSave(user: UserEvent) {
  await click(user, '담은 검토 저장', panel());
  await click(user, '검토 저장', panel());
}
const sent = (calls: { init: RequestInit }[]) => calls.map(({ init }) => JSON.parse(init.body as string));
const keys = (calls: { init: RequestInit }[]) => calls.map(({ init }) => (init.headers as Record<string, string>)['Idempotency-Key']);

it('검토를 담고 원천을 골라 계약과 같은 본문으로 한 번 보낸 뒤 새 회차를 읽는다', async () => {
  let finish: (response: Response) => void = () => {};
  const api = open(two(), () => new Promise((resolve) => { finish = resolve; }));
  await screen.findByText('담은 검토 0건');
  const at = slot(1, 1);
  await click(api.user, '검토하기', at);
  expect(at.getAllByRole<HTMLInputElement>('radio').some(({ checked }) => checked)).toBe(false);
  expect(at.getAllByRole<HTMLInputElement>('checkbox').some(({ checked }) => checked)).toBe(false);
  await click(api.user, '검토 담기', at);
  at.getByText('검토 결과를 고르세요.');
  expect(document.activeElement).toBe(at.getAllByRole('radio')[0]);
  await api.user.click(at.getByRole('radio', { name: /^직접 뒷받침/ }));
  await api.user.click(at.getByRole('checkbox', { name: /인용 위치/ }));
  await api.user.click(at.getByRole('checkbox', { name: /이용 권리/ }));
  fireEvent.change(at.getByLabelText('기한 (선택)'), { target: { value: '2099-01-02T03:04' } });
  await click(api.user, '검토 담기', at);
  at.getByText('저장 전 검토');
  expect(document.activeElement).toBe(screen.getByRole('group', { name: '주장 1 · 근거 1 검토' }));
  await gather(api.user, 2, /^반증/);

  await click(api.user, '담은 검토 저장', panel());
  expect(panel().getAllByText('이 원문의 원천을 고르세요.')).toHaveLength(2);
  expect(document.activeElement).toBe(origin('s1.example 버전 1').getAllByRole('radio')[0]);
  expect(panel().queryByRole('button', { name: '검토 저장' })).toBeNull();
  await separate(api.user, 's1.example');
  await sameAs(api.user, 's2.example', 1);
  await click(api.user, '담은 검토 저장', panel());
  panel().getByText('2건');
  panel().getByText('원문 2개');
  panel().getByText(/승인이 아니고, 지금 유효한 근거 승인이 있으면 무효가 되어/);
  panel().getByText('s2.example 버전 1: s1.example 버전 1 원문과 같은 원자료');
  expect(api.callsTo(SAVE)).toHaveLength(0);
  const button = panel().getByRole('button', { name: '검토 저장' });
  act(() => { button.click(); button.click(); });
  await waitFor(() => expect(api.callsTo(SAVE)).toHaveLength(1));

  const [call] = api.callsTo(SAVE);
  expect(JSON.parse(call!.init.body as string)).toStrictEqual({
    researchRevision: 1,
    sources: [{ sourceVersionId: uuid(1), sameOriginAs: null }, { sourceVersionId: uuid(2), sameOriginAs: uuid(1) }],
    reviews: [
      { claimId: uuid(101), evidenceIndex: 0, finding: 'DIRECT', locatorConfirmed: true, rightsConfirmed: true, expiresAt: new Date('2099-01-02T03:04').toISOString() },
      { claimId: uuid(101), evidenceIndex: 1, finding: 'REFUTES', locatorConfirmed: true, rightsConfirmed: true, expiresAt: null },
    ],
  });
  expect(call!.init.headers).toMatchObject({ 'X-CSRF-Token': 'csrf-1', 'Idempotency-Key': expect.stringMatching(/^[0-9a-f]{32}$/) });
  api.routes[PATH] = () => reply(200, two(2));
  await act(async () => finish(saved(2)));
  const notice = await screen.findByText(/조사 회차 2에 검토를 저장했습니다/);
  await screen.findByText('조사 회차 2');
  expect(document.activeElement).toBe(notice);
  screen.getByText('담은 검토 0건');
  expect(readDraft('user-1', DRAFT)).toEqual({ text: '', sent: null });
  expect(push).not.toHaveBeenCalled();
});

it('담은 검토를 고치고 빼고, 목록에서 다른 쪽의 접힌 근거로 이동한다', async () => {
  const claims = Array.from({ length: 21 }, (_, i) => claim(i + 1, i < 20 ? [] : [1, 2, 3, 4, 5].map((n) => cite(n))));
  const { user } = open(research(claims));
  await screen.findByText('담은 검토 0건');
  await click(user, '주장 21');
  await user.click(screen.getByText(/근거 2건 더 보기/));
  await gather(user, 5, /^배경/, 21);
  await gather(user, 1, /^배경/, 21);
  await gather(user, 1, /^일부만/, 21);
  slot(21, 1).getByText('일부만 뒷받침');
  screen.getByText('담은 검토 2건');
  await click(user, '이전 주장');
  await click(user, '주장 21 · 근거 5', panel());
  expect(document.activeElement?.textContent).toBe('근거 5');
  expect(document.activeElement!.closest('details')!.open).toBe(true);
  await click(user, '빼기', slot(21, 5));
  slot(21, 5).getByRole('button', { name: '검토하기' });
  await click(user, '주장 21 · 근거 1 빼기', panel());
  expect(document.activeElement).toBe(screen.getByText('담은 검토 0건'));
});

it('모두 비우기는 확인을 거친다', async () => {
  const { user } = open(two());
  await screen.findByText('담은 검토 0건');
  await gather(user, 1);
  await click(user, '모두 비우기');
  await click(user, '취소');
  screen.getByText('담은 검토 1건');
  await click(user, '모두 비우기');
  await click(user, '모두 비우기');
  expect(document.activeElement).toBe(await screen.findByText('담은 검토 0건'));
});

it('원천을 이미 아는 원문은 처음 직접 뒷받침이 될 때만 묻고, 모르는 원문을 가리키면 이어서 묻는다', async () => {
  const body = research([claim(1, [cite(1, { review: reviewed() }), cite(2), cite(3, { review: reviewed({ originId: uuid(91), finding: 'DIRECT' }) })])]);
  const { user } = open(body);
  await screen.findByText('담은 검토 0건');
  await gather(user, 1, /^반증/);
  expect(panel().queryByRole('radiogroup')).toBeNull();
  await click(user, '빼기', slot(1, 1));
  await gather(user, 1);
  // 이미 다른 원천으로 정한 원문 3 은 고를 수 없다
  await user.click(origin('s1.example').getByRole('radio', { name: /같은 원자료입니다/ }));
  expect(origin('s1.example').getAllByRole('option').map((option) => option.textContent)).toEqual(['원문 선택', 's2.example 버전 1 · 주장 1 · 근거 2']);
  await click(user, '빼기', slot(1, 1));
  await gather(user, 3, /^일부만/);
  expect(panel().queryByRole('radiogroup')).toBeNull();
  await click(user, '빼기', slot(1, 3));
  expect(document.body.textContent).not.toMatch(/00000000-0000/);
});

it('가리킨 원문은 다시 다른 원문을 가리킬 수 없고, 가리키지 않으면 질문도 사라진다', async () => {
  const api = open(research([claim(1, [cite(1), cite(2), cite(3)])]), () => saved(2));
  const { user } = api;
  await screen.findByText('담은 검토 0건');
  await gather(user, 1);
  await sameAs(user, 's1.example', 2);
  expect(origin('s2.example').getByRole<HTMLInputElement>('radio', { name: /같은 원자료입니다/ }).disabled).toBe(true);
  await click(user, '담은 검토 저장', panel());
  expect(panel().getAllByText('이 원문의 원천을 고르세요.')).toHaveLength(1);
  await separate(user, 's2.example');
  await separate(user, 's1.example');
  expect(panel().getAllByRole('radiogroup')).toHaveLength(1);
  await sameAs(user, 's1.example', 2);
  // 지워진 답을 미리 고른 것으로 되살리지 않는다
  expect(origin('s2.example').getAllByRole<HTMLInputElement>('radio').some(({ checked }) => checked)).toBe(false);
  await separate(user, 's2.example');
  await confirmSave(user);
  await waitFor(() => expect(api.callsTo(SAVE)).toHaveLength(1));
  expect(sent(api.callsTo(SAVE))[0].sources).toEqual([
    { sourceVersionId: uuid(1), sameOriginAs: uuid(2) }, { sourceVersionId: uuid(2), sameOriginAs: null },
  ]);
});

it('이미 있는 검토로 처음 값을 채우고 고치지 않은 기한은 초까지 그대로 보낸다', async () => {
  const expiresAt = '2099-01-02T03:04:05.123456Z';
  const api = open(research([claim(1, [cite(1, { review: reviewed({ expiresAt, rightsConfirmed: false }) })])]), () => saved(2));
  await screen.findByText('담은 검토 0건');
  await click(api.user, '다시 검토', slot(1, 1));
  expect(slot(1, 1).getByRole<HTMLInputElement>('radio', { name: /^일부만/ }).checked).toBe(true);
  expect(slot(1, 1).getAllByRole<HTMLInputElement>('checkbox').map(({ checked }) => checked)).toEqual([true, false]);
  await click(api.user, '검토 담기', slot(1, 1));
  await confirmSave(api.user);
  await waitFor(() => expect(api.callsTo(SAVE)).toHaveLength(1));
  expect(sent(api.callsTo(SAVE))[0]).toEqual({
    researchRevision: 1, sources: [],
    reviews: [{ claimId: uuid(101), evidenceIndex: 0, finding: 'PARTIAL', locatorConfirmed: true, rightsConfirmed: false, expiresAt }],
  });
});

it('반증은 확인을 미루는 검토로 바꾸지 못하고 지난 기한은 담지 못한다', async () => {
  const { user } = open(research([claim(1, [cite(1, { review: reviewed({ finding: 'REFUTES' }) })])]));
  await screen.findByText('담은 검토 0건');
  const at = slot(1, 1);
  await click(user, '다시 검토', at);
  expect(at.getByRole<HTMLInputElement>('radio', { name: /^검토를 마치지 않음/ }).disabled).toBe(true);
  at.getByText(/지금 반증으로 검토한 근거입니다/);
  await user.click(at.getByRole('radio', { name: /^배경/ }));
  const located = at.getByRole('checkbox', { name: /인용 위치/ });
  await user.click(located);
  await click(user, '검토 담기', at);
  expect(document.activeElement).toBe(located);
  const described = located.getAttribute('aria-describedby')!.split(' ').map((id) => document.getElementById(id)!.textContent).join();
  expect(described).toContain('지금의 웹 페이지를 엽니다');
  expect(described).toContain('위치를 확인해야');
  await user.click(located);
  fireEvent.change(at.getByLabelText('기한 (선택)'), { target: { value: '2020-01-01T00:00' } });
  await click(user, '검토 담기', at);
  at.getByText('기한은 지금보다 뒤여야 합니다.');
  expect(document.activeElement).toBe(at.getByLabelText('기한 (선택)'));
  fireEvent.change(at.getByLabelText('기한 (선택)'), { target: { value: '' } });
  Object.defineProperty(at.getByLabelText('기한 (선택)'), 'validity', { value: { badInput: true } });
  await click(user, '검토 담기', at);
  at.getByText('날짜와 시각을 모두 적거나 지우세요.');
  screen.getByText('담은 검토 0건');
});

it('같은 원문의 같은 위치는 첫 순번에서만 담아 한 번 보낸다', async () => {
  const api = open(research([claim(1, [cite(1), cite(1)])]), () => saved(2));
  await screen.findByText('담은 검토 0건');
  screen.getByText(/근거 1번과 같은 원문의 같은 위치/);
  expect(screen.getAllByRole('button', { name: '검토하기' })).toHaveLength(1);
  await gather(api.user, 1, /^일부만/);
  await separate(api.user, 's1.example');
  await confirmSave(api.user);
  await waitFor(() => expect(api.callsTo(SAVE)).toHaveLength(1));
  expect(sent(api.callsTo(SAVE))[0].reviews).toMatchObject([{ evidenceIndex: 0, finding: 'PARTIAL' }]);
});

it('응답을 잃으면 자동으로 다시 보내지 않고, 새로 열어 다시 눌러도 같은 본문은 같은 키다', async () => {
  const api = open(two(), networkError);
  await screen.findByText('담은 검토 0건');
  await gather(api.user, 1);
  await separate(api.user, 's1.example');
  await confirmSave(api.user);
  await screen.findByText(/다시 눌러도 하나만 저장됩니다/);
  expect(api.callsTo(SAVE)).toHaveLength(1);
  // 바로 다시 누를 수 있게 확인 단계를 둔다
  panel().getByRole('button', { name: '검토 저장' });
  cleanup();
  const { user } = renderApp(<ResearchView />);
  await screen.findByText('담은 검토 1건');
  await confirmSave(user);
  await waitFor(() => expect(api.callsTo(SAVE)).toHaveLength(2));
  expect(new Set(keys(api.callsTo(SAVE))).size).toBe(1);
  await screen.findByText(/다시 눌러도 하나만 저장됩니다/);
  await gather(user, 1, /^일부만/);
  screen.getByText(/고친 내용은 저장되지 않고/);
  await confirmSave(user);
  await waitFor(() => expect(api.callsTo(SAVE)).toHaveLength(3));
  expect(new Set(keys(api.callsTo(SAVE))).size).toBe(2);
});

it('409 로 새 회차가 생긴 것을 알면 잠그고, 다시 확인을 눌러야 같은 근거만 옮긴다', async () => {
  const api = open(research([claim(1, [cite(1), cite(2), cite(3)])]), () => failure(409, 'VERSION_CONFLICT'));
  await screen.findByText('담은 검토 0건');
  for (const no of [1, 2, 3]) await gather(api.user, no);
  for (const no of [1, 2, 3]) await separate(api.user, `s${no}.example`);
  api.routes[PATH] = () => reply(200, research([claim(1, [cite(9), cite(1), cite(2, { review: reviewed({ finding: 'REFUTES' }) })])], 2));
  await confirmSave(api.user);
  const alert = (await screen.findByText('그 사이 회차 2번이 생겼습니다')).closest<HTMLElement>('[role=alert]')!;
  within(alert).getByText(/회차 1번에서 담은 검토 3건/);
  expect(alert.parentElement).toBe(document.activeElement);
  expect(screen.queryByRole('button', { name: '담은 검토 저장' })).toBeNull();
  expect(screen.queryByRole('button', { name: /검토하기|다시 검토$/ })).toBeNull();
  expect(JSON.parse(readDraft('user-1', DRAFT).text).base).toBe(1);

  await click(api.user, '새 회차에서 다시 확인');
  screen.getByText('회차 1번에서 담은 검토 2건을 옮겼습니다.');
  screen.getByText(/1건은 새 회차에 같은 근거가 없어/);
  expect(panel().getAllByText('기존 검토가 바뀜')).toHaveLength(1);
  panel().getByText(/지금 저장된 검토: 반증/);
  // 보지 못한 반증은 그 근거에서 다시 담아야 바꿀 수 있다
  panel().getByText(/담은 뒤에 반증으로 검토된 근거입니다/);
  await gather(api.user, 3);
  expect(panel().queryByText('기존 검토가 바뀜')).toBeNull();
  expect(panel().getAllByRole<HTMLInputElement>('radio').some(({ checked }) => checked)).toBe(false);
  await separate(api.user, 's1.example');
  await separate(api.user, 's2.example');
  api.routes[SAVE] = () => saved(3);
  await confirmSave(api.user);
  await waitFor(() => expect(api.callsTo(SAVE)).toHaveLength(2));
  expect(sent(api.callsTo(SAVE))[1]).toMatchObject({ researchRevision: 2, reviews: [{ evidenceIndex: 1 }, { evidenceIndex: 2 }] });
  expect(new Set(keys(api.callsTo(SAVE))).size).toBe(2);
});

it('재조회로 회차가 바뀌어도 잠그고, 옮긴 뒤 지난 기한과 되돌릴 수 없는 반증은 저장하지 못한다', async () => {
  const { user, routes, callsTo } = open(research([claim(1, [cite(1, { review: reviewed() }), cite(2, { review: reviewed() })])]));
  await screen.findByText('담은 검토 0건');
  await click(user, '다시 검토', slot(1, 1));
  fireEvent.change(slot(1, 1).getByLabelText('기한 (선택)'), { target: { value: '2099-01-01T00:00' } });
  await click(user, '검토 담기', slot(1, 1));
  await gather(user, 2, /^검토를 마치지 않음/);
  routes[PATH] = () => reply(200, research([claim(1, [cite(1, { review: reviewed() }), cite(2, { review: reviewed({ finding: 'REFUTES' }) })])], 2));
  await click(user, '상태 다시 확인');
  await screen.findByText('그 사이 회차 2번이 생겼습니다');
  vi.spyOn(Date, 'now').mockReturnValue(Date.parse('2100-01-01T00:00:00Z'));
  await click(user, '새 회차에서 다시 확인');
  panel().getByText(/기한은 지금보다 뒤여야 합니다/);
  panel().getByText(/검토를 마치지 않은 상태로 되돌릴 수 없습니다/);
  await click(user, '담은 검토 저장', panel());
  expect(document.activeElement).toBe(panel().getByRole('button', { name: '주장 1 · 근거 1' }));
  expect(callsTo(SAVE)).toHaveLength(0);
  vi.restoreAllMocks();
});

it('응답을 잃었지만 저장된 검토는 새 회차로 옮기지 않는다', async () => {
  const api = open(two(), networkError);
  await screen.findByText('담은 검토 0건');
  await gather(api.user, 1);
  await separate(api.user, 's1.example');
  await confirmSave(api.user);
  await screen.findByText(/다시 눌러도 하나만/);
  api.routes[PATH] = () => reply(200, research([claim(1, [cite(1, { review: reviewed({ finding: 'DIRECT' }) }), cite(2)])], 2));
  await click(api.user, '상태 다시 확인');
  await api.user.click(await screen.findByRole('button', { name: '새 회차에서 다시 확인' }));
  screen.getByText(/1건은 새 회차에 이미 같은 검토로 저장돼 있어/);
  screen.getByText('담은 검토 0건');
});

it('422 의 위치와 ID 를 화면의 이름으로 바꾸고 서버가 물은 원천을 이어서 묻는다', async () => {
  const body = research([claim(1, [cite(1, { review: reviewed() })])]);
  const { user, routes, callsTo } = open(body, () => failure(422, 'UNPROCESSABLE_REQUEST', [
    { path: '/reviews/0/expiresAt', reason: '지금보다 뒤여야 합니다' },
    { path: '/sources', reason: `원천을 적어야 하는 원문이 있습니다: ${uuid(1)}` },
  ]));
  await screen.findByText('담은 검토 0건');
  await gather(user, 1, /^배경/);
  await confirmSave(user);
  const alert = within(await panel().findByRole('alert'));
  alert.getByText('주장 1 · 근거 1 · 기한');
  alert.getByText(/원문이 있습니다: s1.example 버전 1/);
  expect(document.body.textContent).not.toContain(uuid(1));
  await separate(user, 's1.example');
  routes[SAVE] = () => failure(422, 'UNPROCESSABLE_REQUEST', [
    { path: '/sources/0/sameOriginAs', reason: '이미 다른 원문과 같은 원천으로 정했습니다' }, { path: 'topicId', reason: '보류한 주제입니다' },
  ]);
  await confirmSave(user);
  await screen.findByText('원문 s1.example 버전 1 · 원천');
  screen.getByText('주제');
  screen.getByText(/이미 정해진 원천과 맞지 않으면/);
  expect(sent(callsTo(SAVE))[1].sources).toEqual([{ sourceVersionId: uuid(1), sameOriginAs: null }]);
});

it.each([
  [403, 'CHANNEL_ACCESS_DENIED', /REVIEWER 이상만/], [409, 'CONTENT_STATE_CONFLICT', /보관한 채널/],
] as const)('%i %s 는 이유를 알리고 담은 것을 남긴다', async (status, code, text) => {
  const { user } = open(two(), () => failure(status, code));
  await screen.findByText('담은 검토 0건');
  await gather(user, 1);
  await separate(user, 's1.example');
  await confirmSave(user);
  await screen.findByText(text);
  screen.getByText('담은 검토 1건');
  panel().getByRole('button', { name: '담은 검토 저장' });
});

it('응답의 주제가 다르면 저장한 것으로 보지 않는다', async () => {
  const { user } = open(two(), () => saved(2, uuid(7)));
  await screen.findByText('담은 검토 0건');
  await gather(user, 1);
  await separate(user, 's1.example');
  await confirmSave(user);
  await screen.findByText(/응답의 주제가 이 주제와 달라/);
  screen.getByText('담은 검토 1건');
});

it('본문이 64KiB 를 넘으면 보내지 않고 나눠 저장하라고 알린다', async () => {
  const many = Array.from({ length: 50 }, (_, i) => cite(i + 1, { review: reviewed() }));
  const body = research(Array.from({ length: 10 }, (_, i) => claim(i + 1, many)));
  const entries = body.research!.claims.flatMap(({ claimId, evidence }) => evidence.map(({ sourceVersionId, locator }) => ({
    claimId, sourceVersionId, locator, before: null, values: { finding: 'CONTEXT', locatorConfirmed: true, rightsConfirmed: true, expiresAt: null },
  })));
  localStorage.setItem(`content-foundry.draft.user-1.${DRAFT}`, JSON.stringify({ text: JSON.stringify({ base: 1, entries, origins: {}, asked: [] }), sent: null }));
  const { user, callsTo } = open(body, () => saved(2));
  await screen.findByText('담은 검토 500건');
  await click(user, '담은 검토 저장', panel());
  expect(document.activeElement).toBe(screen.getByText(/64KiB/));
  expect(panel().queryByRole('button', { name: '검토 저장' })).toBeNull();
  expect(callsTo(SAVE)).toHaveLength(0);
});

it('깨진 저장값은 버리고 새로 담는다', async () => {
  localStorage.setItem(`content-foundry.draft.user-1.${DRAFT}`, JSON.stringify({ text: '{"base":1,"entries":[{}]}', sent: null }));
  const { user } = open(two());
  await screen.findByText('담은 검토 0건');
  await gather(user, 1);
  screen.getByText('담은 검토 1건');
});

it('확인하는 사이 담은 것이 바뀌면 다시 확인받는다', async () => {
  const { user } = open(two(), () => saved(2));
  await screen.findByText('담은 검토 0건');
  await gather(user, 1);
  await separate(user, 's1.example');
  await click(user, '담은 검토 저장', panel());
  expect(panel().queryByRole('button', { name: /빼기$/ })).toBeNull();
  const asked = readDraft('user-1', DRAFT).text;
  await gather(user, 1, /^일부만/);
  expect(panel().queryByRole('button', { name: '검토 저장' })).toBeNull();
  panel().getByRole('button', { name: '담은 검토 저장' });
  // 되돌려도 확인은 다시 눌러야 한다
  store(asked);
  expect(panel().queryByRole('button', { name: '검토 저장' })).toBeNull();
  panel().getByRole('button', { name: /빼기$/ });
});

it('앞선 회차와 시험 자료에는 검토하는 자리가 없고, 최근 회차 번호로 열었으면 저장한 뒤 최근 주소로 옮긴다', async () => {
  params.revision = '1';
  const api = open(two(2), () => saved(3));
  const fake = cite(3, { provider: 'FAKE', url: 'fake:1' });
  api.routes[`${PATH}?researchRevision=1`] = () => reply(200, research([claim(1, [cite(1), fake])], 1));
  await screen.findByText('담은 검토 0건');
  expect(screen.getAllByRole('group', { name: / 검토$/ })).toHaveLength(1);
  await gather(api.user, 1);
  await separate(api.user, 's1.example');
  api.routes[`${PATH}?researchRevision=1`] = () => reply(200, research([claim(1, [cite(1), fake])], 1, 2));
  await click(api.user, '상태 다시 확인');
  await screen.findByText(/검토와 근거 승인은 최근 회차에서만 할 수 있습니다/);
  screen.getByText(/회차 1번에서 담은 검토 1건이 이 기기에 남아 있습니다/);
  expect(screen.queryByRole('group', { name: / 검토$/ })).toBeNull();
  expect(screen.queryByRole('region', { name: /^담은 검토/ })).toBeNull();

  api.routes[`${PATH}?researchRevision=2`] = () => reply(200, two(2));
  act(() => push(`/topics/research?id=${TOPIC_ID}&revision=2`));
  await api.user.click(await screen.findByRole('button', { name: '새 회차에서 다시 확인' }));
  await separate(api.user, 's1.example');
  api.routes[PATH] = () => reply(200, two(3));
  await confirmSave(api.user);
  await screen.findByText('조사 회차 3');
  expect(push).toHaveBeenLastCalledWith(`/topics/research?id=${TOPIC_ID}`);
  expect(document.activeElement).toBe(screen.getByText(/조사 회차 3에 검토를 저장했습니다/));
});

it('찾은 반증은 원천을 새로 정하지 않고 저장하고, 서버가 물으면 그 답을 지우고 다시 묻는다', async () => {
  const api = open(two(), () => failure(422, 'UNPROCESSABLE_REQUEST', [{ path: '/sources', reason: `원천을 적어야 하는 원문이 있습니다: ${uuid(1)}` }]));
  await screen.findByText('담은 검토 0건');
  await gather(api.user, 1, /^반증/);
  const kept = () => origin('s1.example').queryByRole('radio', { name: /이미 정해진 원천이 있으면/ });
  await api.user.click(kept()!);
  await click(api.user, '담은 검토 저장', panel());
  panel().getByText('s1.example 버전 1: 이미 정해진 원천을 그대로 씀');
  panel().getByText('원문 0개');
  await click(api.user, '검토 저장', panel());
  await screen.findByText(/원문이 있습니다: s1.example 버전 1/);
  expect(sent(api.callsTo(SAVE))[0].sources).toEqual([]);
  expect(kept()).toBeNull();
  await click(api.user, '담은 검토 저장', panel());
  origin('s1.example').getByText('이 원문의 원천을 고르세요.');
  await separate(api.user, 's1.example');
  // 직접 뒷받침으로 바꾸면 그대로 쓴다는 답을 고를 수 없다
  await gather(api.user, 2, /^배경/);
  await api.user.click(origin('s2.example').getByRole('radio', { name: /이미 정해진 원천이 있으면/ }));
  await gather(api.user, 2);
  expect(origin('s2.example').getAllByRole<HTMLInputElement>('radio').map(({ checked }) => checked)).toEqual([false, false]);
});

it('원문을 고르지 않은 오류는 선택 칸에 잇고 초점을 보낸다', async () => {
  const { user } = open(two());
  await screen.findByText('담은 검토 0건');
  await gather(user, 1);
  await user.click(origin('s1.example').getByRole('radio', { name: /같은 원자료입니다/ }));
  await click(user, '담은 검토 저장', panel());
  const select = origin('s1.example').getByRole('combobox');
  expect(document.activeElement).toBe(select);
  expect(document.getElementById(select.getAttribute('aria-describedby')!)!.textContent).toBe('같은 원자료인 원문을 고르세요.');
});

it('담지 않고 쓰던 검토는 쪽을 옮겨도 남고, 있으면 저장을 막고 그 자리로 간다', async () => {
  const api = open(research(Array.from({ length: 21 }, (_, i) => claim(i + 1, [cite(1), cite(2)]))), () => saved(2));
  const { user } = api;
  await screen.findByText('담은 검토 0건');
  await gather(user, 1);
  await separate(user, 's1.example');
  await click(user, '담은 검토 저장', panel());
  await click(user, '고치기', slot(1, 1));
  await user.click(slot(1, 1).getByRole('radio', { name: /^반증/ }));
  await click(user, '다음 주장');
  // 확인 단계였어도 보내지 않는다
  await click(user, '검토 저장', panel());
  panel().getByText(/담지 않고 쓰던 검토가 1건 있습니다/);
  expect(document.activeElement).toBe(slot(1, 1).getByRole('radio', { name: /^반증/ }));
  expect(slot(1, 1).getByRole<HTMLInputElement>('radio', { name: /^반증/ }).checked).toBe(true);
  expect(api.callsTo(SAVE)).toHaveLength(0);
  await click(user, '취소', slot(1, 1));
  await confirmSave(user);
  await waitFor(() => expect(api.callsTo(SAVE)).toHaveLength(1));
});

it('쓰던 검토는 회차가 바뀌어도 같은 근거에 남고, 바뀐 기존 검토와 닫힌 입력을 알린다', async () => {
  params.revision = '1';
  const { user, routes } = open(two(2));
  routes[`${PATH}?researchRevision=1`] = () => reply(200, two());
  await screen.findByText('담은 검토 0건');
  for (const no of [1, 2]) {
    await click(user, '검토하기', slot(1, no));
    await user.click(slot(1, no).getByRole('radio', { name: /^배경/ }));
  }
  routes[`${PATH}?researchRevision=1`] = () => reply(200, research([claim(1, [cite(1), cite(2)])], 1, 2));
  await click(user, '상태 다시 확인');
  await screen.findByText(/담지 않고 쓰던 검토 2건은 최근 회차에서/);
  routes[PATH] = () => reply(200, research([claim(1, [cite(9), cite(1, { review: reviewed({ finding: 'REFUTES', expiresAt: '2099-01-01T00:00:00Z' }) })])], 2));
  act(() => push(`/topics/research?id=${TOPIC_ID}`));
  await screen.findByText(/담지 않고 쓰던 검토 1건은 이 회차에 같은 근거가 없어/);
  const form = slot(1, 2);
  expect(form.getByRole<HTMLInputElement>('radio', { name: /^배경/ }).checked).toBe(true);
  form.getByText(/지금 저장된 검토: 반증/);
  form.getByText(/2099/);
  await click(user, '알림 닫기');
  expect(screen.queryByText(/같은 근거가 없어/)).toBeNull();
  form.getByRole('button', { name: '검토 담기' });
});

const basketOf = (base: number, ...sources: number[]) => JSON.stringify({ base, origins: {}, asked: [], entries: sources.map((n) => ({
  claimId: uuid(101), sourceVersionId: uuid(n), locator: `위치 ${n}`, before: null,
  values: { finding: 'DIRECT', locatorConfirmed: true, rightsConfirmed: true, expiresAt: null },
})) });
const store = (text: string) => act(() => {
  localStorage.setItem(`content-foundry.draft.user-1.${DRAFT}`, JSON.stringify({ text, sent: null }));
  window.dispatchEvent(new Event('storage'));
});

it('더 새 회차에서 담은 것은 거꾸로 옮기지 않고 다시 읽게만 한다', async () => {
  const { user, routes } = open(two());
  await screen.findByText('담은 검토 0건');
  store(basketOf(2, 1, 9));
  screen.getByText('이 화면이 앞선 회차를 보고 있습니다');
  expect(screen.queryByRole('button', { name: /새 회차에서 다시 확인|모두 비우기|검토하기/ })).toBeNull();
  routes[PATH] = () => reply(200, research([claim(1, [cite(1), cite(9)])], 2));
  await click(user, '최근 회차 다시 읽기');
  await screen.findByText('담은 검토 2건');
  expect(JSON.parse(readDraft('user-1', DRAFT).text)).toMatchObject({ base: 2, entries: [{}, {}] });
});

it('담을 때 저장소의 최신 값에 더하고, 다른 회차의 것이면 덮지 않는다', async () => {
  const { user } = open(two());
  await screen.findByText('담은 검토 0건');
  await click(user, '검토하기', slot(1, 2));
  await user.click(slot(1, 2).getByRole('radio', { name: /^배경/ }));
  // 다른 탭의 storage 알림이 오기 전이다
  const put = (text: string) => localStorage.setItem(`content-foundry.draft.user-1.${DRAFT}`, JSON.stringify({ text, sent: null }));
  put(basketOf(1, 1));
  await click(user, '검토 담기', slot(1, 2));
  screen.getByText('담은 검토 2건');
  await click(user, '고치기', slot(1, 2));
  put(basketOf(2, 1));
  await click(user, '검토 담기', slot(1, 2));
  expect(JSON.parse(readDraft('user-1', DRAFT).text)).toMatchObject({ base: 2, entries: [{ sourceVersionId: uuid(1) }] });
});

it.each([
  ['다른 주제', { id: uuid(555) }], ['다른 회차', { id: TOPIC_ID, revision: '1' }],
])('기다리는 사이 %s 로 갔으면 저장만 마치고 끌고 오지 않는다', async (_, away) => {
  params.revision = '2';
  let finish: (response: Response) => void = () => {};
  const api = open(two(2), () => new Promise((resolve) => { finish = resolve; }));
  api.routes[`${PATH}?researchRevision=2`] = () => reply(200, two(2));
  api.routes[`${PATH}?researchRevision=1`] = () => reply(200, research([claim(1, [cite(1)])], 1, 2));
  api.routes[`GET /api/v1/topics/${uuid(555)}/research`] = () => reply(200, { topicId: uuid(555), latestRevision: null, research: null });
  await screen.findByText('담은 검토 0건');
  await gather(api.user, 1);
  await separate(api.user, 's1.example');
  await confirmSave(api.user);
  act(() => { params = away as typeof params; listeners.forEach((listener) => listener()); });
  await screen.findByText(/앞선 회차입니다|조사한 적이 없습니다/);
  const invalidate = vi.spyOn(api.client, 'invalidateQueries');
  await act(async () => finish(saved(3)));
  expect(push).not.toHaveBeenCalled();
  expect(params).toEqual(away);
  expect(readDraft('user-1', DRAFT).text).toBe('');
  expect(invalidate).toHaveBeenCalledWith({ queryKey: ['topic-research', 'user-1', TOPIC_ID] });
});

it('보내는 중에는 비우지 못하고, 더 담아도 보내는 것을 보이며 성공해도 더 담은 것은 남긴다', async () => {
  let finish: (response: Response) => void = () => {};
  const api = open(two(), () => new Promise((resolve) => { finish = resolve; }));
  const { user } = api;
  await screen.findByText('담은 검토 0건');
  await gather(user, 1);
  await separate(user, 's1.example');
  await confirmSave(user);
  expect(screen.queryByRole('button', { name: '모두 비우기' })).toBeNull();
  expect(slot(1, 1).getByRole<HTMLButtonElement>('button', { name: '빼기' }).disabled).toBe(true);
  await gather(user, 2, /^배경/);
  panel().getByText('검토 저장하는 중');
  panel().getByText('1건');
  const leave = new Event('beforeunload', { cancelable: true });
  window.dispatchEvent(leave);
  expect(leave.defaultPrevented).toBe(true);
  api.routes[PATH] = () => reply(200, research([claim(1, [cite(1, { review: reviewed({ finding: 'DIRECT' }) }), cite(2)])], 2));
  await act(async () => finish(saved(2)));
  await screen.findByText(/검토 2건이 이 기기에 남아 있습니다\. 그 가운데 이미 저장된 것이/);
  await click(user, '새 회차에서 다시 확인');
  screen.getByText('회차 1번에서 담은 검토 1건을 옮겼습니다.');
  screen.getByText(/1건은 새 회차에 이미 같은 검토로/);
});

it('찾아 둔 반증을 바꾸는 저장은 확인 단계에 적고, 어긋난 결과를 담을 때 알린다', async () => {
  const { user } = open(research([claim(1, [cite(1, { review: reviewed({ finding: 'REFUTES' }) }), cite(2, { relation: 'REFUTES' })])]));
  await screen.findByText('담은 검토 0건');
  await gather(user, 1, /^배경/);
  await click(user, '담은 검토 저장', panel());
  panel().getByText('주장 1 · 근거 1: 반증 → 배경 설명');
  await click(user, '고치기', panel());
  await click(user, '검토하기', slot(1, 2));
  await user.click(slot(1, 2).getByRole('radio', { name: /^공식 규격/ }));
  slot(1, 2).getByText(/‘반박’으로 제출된 근거라/);
  await user.click(slot(1, 2).getByRole('radio', { name: /^반증/ }));
  slot(1, 2).getByText(/‘원문 대조 전’이 됩니다/);
  await click(user, '검토 담기', slot(1, 2));
  panel().getByText(/‘원문 대조 전’이 됩니다/);
});

it('확인하는 사이 기한이 지나면 보내지 않고 이유를 보인다', async () => {
  const { user, callsTo } = open(two(), () => saved(2));
  await screen.findByText('담은 검토 0건');
  await click(user, '검토하기', slot(1, 1));
  await user.click(slot(1, 1).getByRole('radio', { name: /^배경/ }));
  fireEvent.change(slot(1, 1).getByLabelText('기한 (선택)'), { target: { value: '2099-01-01T00:00' } });
  await click(user, '검토 담기', slot(1, 1));
  await separate(user, 's1.example');
  await click(user, '담은 검토 저장', panel());
  const clock = vi.spyOn(Date, 'now').mockReturnValue(Date.parse('2099-01-03T00:00:00Z'));
  await click(user, '검토 저장', panel());
  clock.mockRestore();
  expect(callsTo(SAVE)).toHaveLength(0);
  panel().getByText(/기한은 지금보다 뒤여야 합니다/);
  expect(document.activeElement).toBe(panel().getByRole('button', { name: '주장 1 · 근거 1' }));
});

it('409 뒤에 최근 회차를 읽지 못해도 저장을 잠가 둔다', async () => {
  const { user, routes } = open(two(), () => failure(409, 'VERSION_CONFLICT'));
  await screen.findByText('담은 검토 0건');
  await gather(user, 1);
  await separate(user, 's1.example');
  routes[PATH] = () => failure(400, 'VALIDATION_FAILED');
  await confirmSave(user);
  await screen.findByText('입력 형식을 확인하세요');
  expect(screen.queryByRole('button', { name: /검토 저장$/ })).toBeNull();
  routes[PATH] = () => reply(200, two(2));
  await click(user, '최근 회차 다시 읽기');
  await screen.findByText('그 사이 회차 2번이 생겼습니다');
});

it.each([[401, 'AUTHENTICATION_REQUIRED'], [403, 'CSRF_TOKEN_INVALID']] as const)('%i %s 면 세션을 다시 확인하고 담은 것을 둔다', async (status, code) => {
  const { user, callsTo } = open(two(), () => failure(status, code));
  await screen.findByText('담은 검토 0건');
  await gather(user, 1);
  await separate(user, 's1.example');
  const before = callsTo('GET /api/v1/auth/session').length;
  await confirmSave(user);
  await waitFor(() => expect(callsTo('GET /api/v1/auth/session')).toHaveLength(before + 1));
  screen.getByText('담은 검토 1건');
});

it('저장된 기한을 이 기기의 시각으로 보이고 고친 시각을 UTC 로 담으며, 담을 때의 검토를 함께 적는다', async () => {
  expect(new Date('2099-01-02T00:00:00Z').getTimezoneOffset()).toBe(-540);
  const { user } = open(research([claim(1, [cite(1, { review: reviewed({ expiresAt: '2099-01-02T03:04:05Z' }) })])]));
  await screen.findByText('담은 검토 0건');
  await click(user, '다시 검토', slot(1, 1));
  const expiry = slot(1, 1).getByLabelText<HTMLInputElement>('기한 (선택)');
  expect(expiry.value).toBe('2099-01-02T12:04');
  fireEvent.change(expiry, { target: { value: '2099-01-02T13:00' } });
  await click(user, '검토 담기', slot(1, 1));
  const values = { finding: 'PARTIAL', locatorConfirmed: true, rightsConfirmed: true };
  expect(JSON.parse(readDraft('user-1', DRAFT).text).entries[0]).toMatchObject({
    values: { ...values, expiresAt: '2099-01-02T04:00:00.000Z' }, before: { ...values, expiresAt: '2099-01-02T03:04:05Z' },
  });
});

const go = (to: Record<string, string>) => act(() => {
  params = to;
  listeners.forEach((listener) => listener());
});
const leaving = () => !window.dispatchEvent(new Event('beforeunload', { cancelable: true }));

it('저장한 회차를 읽지 못하면 앞의 회차에 담거나 저장하지 못하고, 다시 읽으면 이어진다', async () => {
  const api = open(two(), () => saved(2));
  await screen.findByText('담은 검토 0건');
  await gather(api.user, 1);
  await separate(api.user, 's1.example');
  api.routes[PATH] = () => failure(400, 'VALIDATION_FAILED');
  await confirmSave(api.user);
  await screen.findByText(/저장한 회차 2번을 읽고 있습니다/);
  expect(screen.queryByRole('group', { name: / 검토$/ })).toBeNull();
  expect(screen.queryByRole('region', { name: /^담은 검토/ })).toBeNull();
  api.routes[PATH] = () => reply(200, two(2));
  await click(api.user, '다시 읽기');
  await screen.findByText('담은 검토 0건');
  expect(screen.queryByText(/읽고 있습니다/)).toBeNull();
});

it('보내는 중 다른 회차에 다녀와도 보내는 중이고, 비우거나 다시 보내지 못한다', async () => {
  let finish: (response: Response) => void = () => {};
  const api = open(two(2), () => new Promise((resolve) => { finish = resolve; }));
  api.routes[`${PATH}?researchRevision=1`] = () => reply(200, research([claim(1, [cite(1)])], 1, 2));
  await screen.findByText('담은 검토 0건');
  await gather(api.user, 1);
  await separate(api.user, 's1.example');
  expect(leaving()).toBe(false);
  await confirmSave(api.user);
  go({ id: TOPIC_ID, revision: '1' });
  await screen.findByText(/앞선 회차입니다/);
  expect(leaving()).toBe(true);
  go({ id: TOPIC_ID });
  await screen.findByText('담은 검토 1건');
  panel().getByText(/앞서 누른 저장이 끝나기를/);
  expect(panel().queryByRole('button', { name: /저장$/ })).toBeNull();
  expect(screen.queryByRole('button', { name: '모두 비우기' })).toBeNull();
  await act(async () => finish(failure(503, 'STORAGE_UNAVAILABLE')));
  panel().getByRole('button', { name: '담은 검토 저장' });
  expect(leaving()).toBe(false);
  expect(api.callsTo(SAVE)).toHaveLength(1);
});

it('보내는 중 새 회차로 옮긴 것은 앞의 저장이 끝난 뒤에 저장한다', async () => {
  let finish: (response: Response) => void = () => {};
  const api = open(two(), () => new Promise((resolve) => { finish = resolve; }));
  await screen.findByText('담은 검토 0건');
  await gather(api.user, 1);
  await separate(api.user, 's1.example');
  await confirmSave(api.user);
  api.routes[PATH] = () => reply(200, two(2));
  await click(api.user, '상태 다시 확인');
  const carry = await screen.findByRole('button', { name: '새 회차에서 다시 확인' });
  expect(screen.queryByRole('button', { name: '모두 비우기' })).toBeNull();
  await api.user.click(carry);
  await separate(api.user, 's1.example');
  expect(panel().queryByRole('button', { name: /저장$/ })).toBeNull();
  await act(async () => finish(failure(409, 'VERSION_CONFLICT')));
  await click(api.user, '담은 검토 저장', panel());
  panel().getByRole('button', { name: '검토 저장' });
});

it('새 회차에 없는 근거의 입력은 저장을 막지 않는다', async () => {
  const api = open(two(), () => saved(3));
  await screen.findByText('담은 검토 0건');
  await click(api.user, '검토하기', slot(1, 2));
  expect(leaving()).toBe(true);
  api.routes[PATH] = () => reply(200, research([claim(1, [cite(1)])], 2));
  await click(api.user, '상태 다시 확인');
  await screen.findByText(/같은 근거가 없어 닫혔습니다/);
  await gather(api.user, 1);
  await separate(api.user, 's1.example');
  await confirmSave(api.user);
  await waitFor(() => expect(api.callsTo(SAVE)).toHaveLength(1));
});

it('다시 읽어도 앞선 회차면 담은 것을 비울 수 있다', async () => {
  const { user } = open(two());
  await screen.findByText('담은 검토 0건');
  store(basketOf(9, 1));
  expect(screen.queryByRole('button', { name: '모두 비우기' })).toBeNull();
  await click(user, '최근 회차 다시 읽기');
  await user.click(await screen.findByRole('button', { name: '모두 비우기' }));
  await user.click(screen.getAllByRole('button', { name: '모두 비우기' }).at(-1)!);
  await screen.findByText('담은 검토 0건');
  slot(1, 1).getByRole('button', { name: '검토하기' });
});

it('담은 뒤에 찾은 반증은 위치부터 다시 확인받아야 다른 결과로 바꾼다', async () => {
  const { user, routes } = open(two());
  await screen.findByText('담은 검토 0건');
  await gather(user, 1, /^배경/);
  routes[PATH] = () => reply(200, research([claim(1, [cite(1, { review: reviewed({ finding: 'REFUTES' }) }), cite(2)])], 2));
  await click(user, '상태 다시 확인');
  await user.click(await screen.findByRole('button', { name: '새 회차에서 다시 확인' }));
  await click(user, '고치기', slot(1, 1));
  slot(1, 1).getByText(/지금 저장된 검토: 반증/);
  expect(slot(1, 1).getByRole<HTMLInputElement>('checkbox', { name: /인용 위치/ }).checked).toBe(false);
  await click(user, '검토 담기', slot(1, 1));
  slot(1, 1).getByText(/원문에서 위치를 확인해야 다른 결과로 바꿀 수 있습니다/);
  await user.click(slot(1, 1).getByRole('checkbox', { name: /인용 위치/ }));
  await click(user, '검토 담기', slot(1, 1));
  slot(1, 1).getByText('저장 전 검토');
  // 보고 다시 담았으면 고칠 때 확인을 지우지 않는다
  await click(user, '고치기', slot(1, 1));
  expect(slot(1, 1).getByRole<HTMLInputElement>('checkbox', { name: /인용 위치/ }).checked).toBe(true);
});

it('가리킨 원문의 원천이 거절되면 정해진 원천을 그대로 써서 저장한다', async () => {
  const api = open(two(), () => failure(422, 'UNPROCESSABLE_REQUEST', [{ path: '/sources/1/sameOriginAs', reason: '이미 다른 원문과 같은 원천으로 정했습니다' }]));
  await screen.findByText('담은 검토 0건');
  await gather(api.user, 1);
  await sameAs(api.user, 's1.example', 2);
  await separate(api.user, 's2.example');
  await confirmSave(api.user);
  await panel().findByText(/그 원문에서 ‘이미 정해진 원천이 있으면 그대로 씁니다’를 고르세요/);
  await api.user.click(origin('s2.example').getByRole('radio', { name: /이미 정해진 원천이 있으면/ }));
  await confirmSave(api.user);
  await waitFor(() => expect(api.callsTo(SAVE)).toHaveLength(2));
  expect(sent(api.callsTo(SAVE))[1].sources).toEqual([{ sourceVersionId: uuid(1), sameOriginAs: uuid(2) }]);
});
