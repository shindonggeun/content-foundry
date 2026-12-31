import { act, fireEvent, screen, waitFor, within } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import type { AccountBudget, Budgets, OpenRequest, ProviderAccount, QuotaPool } from '@/api/budgets';
import type { Session } from '@/api/client';
import { localInput } from '@/quotas/pool';
import { QuotaScreen } from '@/quotas/quota-screen';
import { failure, networkError, renderApp, reply, session, stubApi } from './helpers';

// UTC 에서 돌면 이 기기의 시각을 UTC 로 바꾸지 않아도 통과한다
process.env.TZ = 'Asia/Seoul';

const HOUR = 3_600_000;
const ago = (ms: number) => new Date(Date.now() - ms).toISOString();
const SESSION = 'GET /api/v1/auth/session';
const BUDGETS = 'GET /api/v1/budgets';
const ACCOUNTS = 'GET /api/v1/provider-accounts';
const OBSERVE = 'POST /api/v1/provider-accounts/account-1/quota-observations';
const POLICY = 'PUT /api/v1/quota-pools/pool-1/policy';
const VERIFY = 'POST /api/v1/auth/mfa/verify';

const pool = (values: Partial<QuotaPool> = {}): QuotaPool => ({
  id: 'pool-1', poolKind: 'PER_MONTH', unit: 'CHARACTERS', periodKey: 'this', startsAt: ago(240 * HOUR), endsAt: ago(-240 * HOUR),
  appLimit: '100000', reservedEstimate: '1000', unknownEstimate: '2000', settledActual: '3000', available: '64000',
  observation: { providerRemaining: '70000', observedAt: ago(2 * HOUR) }, blockedReason: null, alertedPercent: 0, version: 3, ...values,
});
const account = (values: Partial<AccountBudget> = {}): AccountBudget => ({
  id: 'account-1', provider: 'ELEVENLABS', label: '음성 계정', sourceMode: 'OFFICIAL_API', enabled: true,
  cash: [], cashUnknownSettlements: 0, pools: [pool()], ...values,
});
const budgets = (accounts: AccountBudget[] = [account()], values: Partial<Budgets> = {}): Budgets => ({
  asOf: new Date().toISOString(), accounts, unresolvedRequests: [], unresolvedRequestsTruncated: false, ...values,
});
const priced = (prices: ProviderAccount['prices'] = []) => ({
  items: [{ id: 'account-1', provider: 'ELEVENLABS', label: '음성 계정', sourceMode: 'OFFICIAL_API', enabled: true, prices }],
});
const openRequest = (values: Partial<OpenRequest> = {}): OpenRequest => ({
  id: 'request-1', requestKey: 'key-1', jobId: 'job-1', accountId: 'account-1', provider: 'ELEVENLABS', sourceMode: 'OFFICIAL_API',
  model: 'voice-v3', capability: 'SPEECH', unit: 'CHARACTERS', estimatedMax: '1200', state: 'UNKNOWN', accepted: false,
  createdAt: ago(HOUR), ...values,
});
const enrolled = (csrfToken = 'csrf-1'): Session => ({
  ...session(), csrfToken, mfa: { enrolled: true, pending: false, verifiedAt: null },
});
const headersOf = ({ init }: { init: RequestInit }) => init.headers as Record<string, string>;
const bodyOf = ({ init }: { init: RequestInit }) => JSON.parse(String(init.body));

async function open(first: Budgets = budgets(), routes: Parameters<typeof stubApi>[0] = {}) {
  const api = stubApi({
    [SESSION]: () => reply(200, enrolled()), [BUDGETS]: () => reply(200, first), [ACCOUNTS]: () => reply(200, priced()), ...routes,
  });
  const app = renderApp(<QuotaScreen />);
  await screen.findByRole('heading', { name: '한도' });
  const press = async (name: string) => app.user.click(await screen.findByRole('button', { name }));
  const confirm = async (name: string) => {
    await press(name);
    await app.user.click(within(screen.getByRole('group', { name: `${name} 확인` })).getByRole('button', { name }));
  };
  const serve = (next: Budgets) => (api.routes[BUDGETS] = () => reply(200, next));
  return { ...app, api, press, confirm, serve };
}
const value = (card: HTMLElement, name: string) => within(card).getByText(name, { selector: 'dt' }).nextElementSibling!.textContent;
const card = () => screen.findByRole('article');
const settle = () => act(() => new Promise((done) => setTimeout(done, 20)));
const refused = () => failure(400, 'VALIDATION_FAILED');

afterEach(() => vi.useRealTimers());

describe('조회', () => {
  it('관리자가 아니면 요청하지 않고 안내하며 메뉴에도 없다', async () => {
    const api = stubApi({ [SESSION]: () => reply(200, session({ admin: false })) });
    renderApp(<QuotaScreen />);
    await screen.findByText('관리자만 한도를 볼 수 있습니다');
    expect(screen.queryByRole('link', { name: '한도' })).toBeNull();
    expect([...api.callsTo(BUDGETS), ...api.callsTo(ACCOUNTS)]).toHaveLength(0);
  });

  it('관리자에게는 연결 다음에 한도 메뉴를 보인다', async () => {
    stubApi({ [SESSION]: () => reply(200, session()) });
    renderApp(<p>본문</p>);
    await screen.findByText('본문');
    const links = screen.getAllByRole('link').map((link) => [link.textContent, link.getAttribute('href')]);
    expect(links[links.findIndex(([name]) => name === '연결') + 1]).toEqual(['한도', '/quotas']);
  });

  it('한도의 값과 출처를 나눠 보인다', async () => {
    await open();
    const shown = await card();
    within(shown).getByRole('heading', { name: '한 달 한도 · 글자' });
    expect(value(shown, '쓸 수 있는 양')).toBe('64,000 글자');
    expect(value(shown, '앱 상한')).toBe('100,000 글자');
    expect(value(shown, '예약')).toMatch(/^1,000 글자/);
    expect(value(shown, '결과 모름')).toMatch(/^2,000 글자/);
    expect(value(shown, '실사용')).toBe('3,000 글자');
    expect(value(shown, '마지막 확인')).toMatch(/70,000 글자.+공급사 화면에서 사람이 보고 입력/);
    screen.getByText(/에 읽은 값$/);
    screen.getByText('닫히지 않은 요청이 없습니다.');
  });

  it.each([
    ['확인한 값 없음', { available: null, observation: null }],
    ['확인한 지 24시간 지남', { available: null, observation: { providerRemaining: '70000', observedAt: ago(25 * HOUR) } }],
    ['기간 끝남', { available: null, startsAt: ago(48 * HOUR), endsAt: ago(HOUR) }],
  ])('모르는 양은 숫자 대신 이유를 보인다: %s', async (reason, values) => {
    await open(budgets([account({ pools: [pool(values)] })]));
    expect(value(await card(), '쓸 수 있는 양')).toBe(`알 수 없음 · ${reason}`);
  });

  it('켜 둔 사이 관측이 24시간을 넘으면 받은 숫자를 지운다. 이 기기의 시계가 틀려도 같다', async () => {
    vi.useFakeTimers({ now: Date.now(), toFake: ['Date', 'setInterval', 'clearInterval'] });
    // 서버의 시각은 이 기기보다 10시간 늦다
    const server = Date.now() - 10 * HOUR;
    const seen = { providerRemaining: '70000', observedAt: new Date(server - 24 * HOUR + 60_000).toISOString() };
    await open(budgets([account({ pools: [pool({ observation: seen })] })], { asOf: new Date(server).toISOString() }));
    const shown = await card();
    act(() => vi.advanceTimersByTime(50_000));
    expect(value(shown, '쓸 수 있는 양')).toBe('64,000 글자');
    act(() => vi.advanceTimersByTime(21_000));
    expect(value(shown, '쓸 수 있는 양')).toBe('알 수 없음 · 확인한 지 24시간 지남');
  });

  it('막힌 한도와 꺼진 계정은 계산한 양이 있어도 지금은 쓸 수 없다', async () => {
    await open(budgets([account({ enabled: false, pools: [pool({ blockedReason: 'CASH_CHARGED' })] })]));
    const shown = await card();
    expect(value(shown, '쓸 수 있는 양')).toMatch(/^지금은 쓸 수 없음 · 꺼진 계정, 막힌 한도/);
    expect(value(shown, '막힌 이유')).toBe('현금이 나가서 자동으로 막음');
    screen.getByText('꺼진 계정 · 새로 예약하지 않음');
  });

  it('모의 계정은 실제 한도가 아니라고 하고 관측을 받지 않는다. 모르는 종류는 값을 그대로 보인다', async () => {
    await open(budgets([account({ sourceMode: 'MOCK', pools: [pool({ poolKind: 'TRIAL', observation: null })] })]));
    const shown = await card();
    expect(value(shown, '쓸 수 있는 양')).toBe('64,000 글자 (모의 값)');
    screen.getByText('모의 · 실제 한도가 아님');
    within(shown).getByRole('heading', { name: 'TRIAL · 글자' });
    expect(screen.queryByRole('button', { name: '남은 양 적기' })).toBeNull();
  });

  it('현금은 통화마다 따로 적고 모르는 정산과 USD 한도를 현금에 섞지 않는다', async () => {
    await open(budgets([account({
      cash: [{ currency: 'USD', settled: '12.5' }, { currency: 'KRW', settled: '1000' }], cashUnknownSettlements: 2,
      pools: [pool({ unit: 'USD' })],
    })]));
    await screen.findByText('정산한 현금 · 12.5 USD, 1,000 KRW');
    screen.getByText(/알려 주지 않은 정산 2건/);
    screen.getByText(/현금으로 낸 돈이 아닙니다/);
  });

  it('닫히지 않은 요청은 읽기만 하고 잘렸으면 알린다', async () => {
    await open(budgets(undefined, {
      unresolvedRequests: [openRequest(), openRequest({ id: 'request-2', jobId: null, state: 'SUBMITTED', accepted: true })],
      unresolvedRequestsTruncated: true,
    }));
    const list = within((await screen.findByRole('heading', { name: '닫히지 않은 요청' })).closest('section')!);
    list.getByText('2개까지만 보입니다. 뒤에 더 있습니다.');
    list.getByText('보냈을 수 있음 · 공급사가 접수한 기록 있음');
    expect(list.getAllByRole('link').map((link) => link.getAttribute('href'))).toEqual(['/jobs/view?id=job-1']);
    expect(list.queryByRole('button')).toBeNull();
  });

  it('가격은 확인한 시각과 안전한 출처만 링크로 보인다', async () => {
    const price = {
      model: 'voice-v3', capability: 'SPEECH', unit: 'CHARACTERS' as const, cashFree: true, pricePerUnit: null, currency: null,
      effectiveAt: ago(48 * HOUR), checkedAt: ago(HOUR), sourceUrl: 'https://provider.example/pricing',
    };
    await open(budgets(), { [ACCOUNTS]: () => reply(200, priced([
      price, { ...price, model: 'bad', sourceUrl: 'https://provider.example@evil.example/' },
      { ...price, model: 'paid', cashFree: false, pricePerUnit: '0.0003', currency: 'USD', sourceUrl: null },
    ])) });
    await screen.findByText('가격 3개');
    expect(within(screen.getByRole('main')).getAllByRole('link').map((link) => link.getAttribute('href'))).toEqual(['https://provider.example/pricing']);
    screen.getByText('출처 주소를 안전하게 열 수 없음');
    screen.getByText(/글자 하나에 0\.0003 USD/);
    expect(screen.getAllByText(/공급사 문서에서 확인/)).toHaveLength(3);
  });

  it('계정이나 한도가 없으면 그렇게 말한다', async () => {
    const { serve, press } = await open(budgets([]));
    await screen.findByText(/^공급사 계정이 없습니다/);
    serve(budgets([account({ pools: [] })]));
    await press('다시 읽기');
    await screen.findByText(/^한도가 없습니다/);
  });

  it('한쪽이 실패해도 다른 쪽은 보이고 다시 시도한다', async () => {
    const { api, press } = await open(budgets(), { [BUDGETS]: refused });
    await screen.findByText('적용 중인 가격이 없습니다. 가격이 없는 모델은 예약하지 않습니다.');
    screen.getByText('한도와 사용량을 읽지 못했습니다.');
    api.routes[BUDGETS] = () => reply(200, budgets());
    api.routes[ACCOUNTS] = refused;
    await press('다시 시도');
    await card();
    screen.getByText('가격을 읽지 못했습니다.');
  });

  it('새로 읽지 못하면 앞의 값이라고 알리고, 권한을 잃으면 감춘다', async () => {
    const { api, press } = await open();
    await card();
    api.routes[BUDGETS] = () => failure(400, 'VALIDATION_FAILED');
    await press('다시 읽기');
    await screen.findByText(/새로 읽지 못했습니다. 아래는 위의 시각에 읽은 값/);
    api.routes[BUDGETS] = () => failure(403, 'CHANNEL_ACCESS_DENIED');
    await press('다시 시도');
    await waitFor(() => expect(screen.queryByRole('article')).toBeNull());
    expect(document.body.textContent).not.toContain('64,000');
    // 다음 조회가 다른 이유로 실패해도 앞의 값이 다시 나오지 않는다
    api.routes[BUDGETS] = refused;
    await press('다시 시도');
    await screen.findByText('한도와 사용량을 읽지 못했습니다.');
    expect(screen.queryByRole('article')).toBeNull();
    api.routes[BUDGETS] = () => reply(200, budgets());
    await press('다시 시도');
    await card();
    screen.getByRole('button', { name: '다시 읽기' });
  });

  it('다시 읽기가 실패하거나 성공해도 누른 버튼에 초점이 남는다', async () => {
    const { serve, api, press } = await open();
    await card();
    api.routes[BUDGETS] = refused;
    await press('다시 읽기');
    expect(document.activeElement).toBe(await screen.findByRole('button', { name: '다시 시도' }));
    serve(budgets());
    await press('다시 시도');
    expect(document.activeElement).toBe(await screen.findByRole('button', { name: '다시 읽기' }));
  });

  it('켜 둔 동안 다시 읽고 적던 값은 그대로 둔다', async () => {
    vi.useFakeTimers({ now: Date.now(), toFake: ['Date', 'setInterval', 'clearInterval'] });
    const { api, serve, press, user } = await open();
    await press('남은 양 적기');
    await user.type(screen.getByLabelText(/^남은 양 \(/), '12');
    const reads = api.callsTo(BUDGETS).length;
    serve(budgets([account({ pools: [pool({ available: '8' })] })]));
    act(() => vi.advanceTimersByTime(3 * 60_000 + 1000));
    await waitFor(async () => expect(value(await card(), '쓸 수 있는 양')).toBe('8 글자'));
    expect(api.callsTo(BUDGETS)).toHaveLength(reads + 1);
    expect(screen.getByLabelText<HTMLInputElement>(/^남은 양 \(/).value).toBe('12');
  });

  it('하루 한도가 남아도 같은 단위의 한 달 한도가 막혔으면 지금은 쓸 수 없다', async () => {
    await open(budgets([account({ pools: [
      pool({ id: 'day', poolKind: 'PER_DAY', available: '500' }), pool({ blockedReason: 'MANUAL' }),
      pool({ id: 'credits', unit: 'CREDITS', available: '3' }),
    ] })]));
    const shown = await screen.findByRole('article', { name: '하루 한도 · 글자' });
    expect(value(shown, '쓸 수 있는 양')).toBe('지금은 쓸 수 없음 · 같은 단위의 한 달 한도 막힘그 이유를 빼고 계산한 값 · 500 글자');
    expect(value(screen.getByRole('article', { name: '한 달 한도 · 크레딧' }), '쓸 수 있는 양')).toBe('3 크레딧');
    expect(value(screen.getByRole('article', { name: '한 달 한도 · 글자' }), '쓸 수 있는 양')).toMatch(/^지금은 쓸 수 없음 · 막힌 한도그/);
  });

  it('끝난 한 번 쓰는 한도에는 적거나 바꾸는 것을 두지 않고 새 기간을 말하지 않는다', async () => {
    const ended = { startsAt: ago(48 * HOUR), endsAt: ago(HOUR), available: null };
    const { serve, press } = await open(budgets([account({ pools: [pool({ poolKind: 'PER_NONE', ...ended })] })]));
    const shown = await card();
    within(shown).getByText('기간이 끝났습니다. 한 번 쓰는 한도라 다시 열리지 않습니다.');
    expect(within(shown).queryByRole('button')).toBeNull();
    expect(shown.textContent).not.toMatch(/새 기간|다음 기간/);
    serve(budgets([account({ pools: [pool({ poolKind: 'TRIAL', ...ended })] })]));
    await press('다시 읽기');
    await screen.findByText(/지금 남은 양을 적으면 새 기간이 열립니다. 새로 시작한 기간 안에서 본 값/);
    screen.getByRole('button', { name: '남은 양 적기' });
  });

  it('더 늦은 기간이 있는 지난 한도에는 입력과 변경을 두지 않는다', async () => {
    const past = pool({ id: 'past', startsAt: ago(960 * HOUR), endsAt: ago(240 * HOUR), available: null });
    await open(budgets([account({ pools: [past, pool()] })]));
    const [second, first] = await screen.findAllByRole('article');
    within(first).getByRole('heading', { name: '한 달 한도 · 글자 · 지난 기간' });
    expect(within(first).queryAllByRole('button')).toHaveLength(0);
    expect(within(first).queryByRole('textbox')).toBeNull();
    within(second).getByRole('button', { name: '남은 양 적기' });
  });
});

describe('남은 양 입력', () => {
  const fields = () => ({
    remaining: screen.getByLabelText<HTMLInputElement>(/^남은 양 \(/), seenAt: screen.getByLabelText<HTMLInputElement>('확인한 시각'),
  });
  const recorded = (init: RequestInit, poolId?: string) => {
    const body = JSON.parse(String(init.body));
    return reply(201, { id: 'seen-1', ...body, poolId: poolId ?? body.poolId, available: '64000' });
  };
  const sentAt = ago(HOUR);

  async function write(app: Awaited<ReturnType<typeof open>>, remaining: string, seenAt: string | null = localInput(Date.parse(sentAt))) {
    if (!screen.queryByLabelText('확인한 시각')) await app.press('남은 양 적기');
    const { remaining: input, seenAt: time } = fields();
    await app.user.clear(input);
    if (remaining) await app.user.type(input, remaining);
    if (seenAt !== null) fireEvent.change(time, { target: { value: seenAt } });
    await app.press('적기');
  }

  it('시각을 미리 채우지 않고, 빈칸과 0 을 구별하며, UTC 로 한 번 보내고 다시 조회한다', async () => {
    const app = await open(budgets(), { [OBSERVE]: (init) => recorded(init) });
    await app.press('남은 양 적기');
    expect(document.activeElement).toBe(screen.getByRole('heading', { name: '공급사 화면에서 본 남은 양' }));
    expect(fields().seenAt.value).toBe('');
    await app.press('적기');
    screen.getByText('남은 양을 적으세요. 남은 것이 없으면 0 을 적습니다.');
    screen.getByText('날짜와 시각을 모두 적으세요.');
    expect(document.activeElement).toBe(fields().remaining);
    expect(app.api.callsTo(OBSERVE)).toHaveLength(0);

    const reads = app.api.callsTo(BUDGETS).length;
    await write(app, '0.00');
    await screen.findByText(/^적었습니다. 남은 양 0 글자/);
    const [call] = app.api.callsTo(OBSERVE);
    expect(bodyOf(call)).toEqual({ poolId: 'pool-1', providerRemaining: '0', observedAt: sentAt.replace(/\.\d+Z/, '.000Z') });
    expect(headersOf(call)['X-CSRF-Token']).toBe('csrf-1');
    expect(app.api.callsTo(BUDGETS)).toHaveLength(reads + 1);
    expect(document.activeElement).toBe(screen.getByRole('button', { name: '남은 양 적기' }));
  });

  it('지금 시각은 이 기기의 시계가 아니라 서버의 시각으로 넣는다', async () => {
    const asOf = ago(5 * HOUR);
    const { press } = await open(budgets([account({ pools: [pool({ observation: null, available: null })] })], { asOf }));
    await press('남은 양 적기');
    await press('지금 시각 넣기');
    const gap = Date.parse(fields().seenAt.value) - Date.parse(asOf);
    expect(gap).toBeGreaterThan(-1000);
    expect(gap).toBeLessThan(10_000);
  });

  it.each([
    ['미래', -HOUR, '아직 오지 않은 시각입니다.'],
    ['기간 시작 전', 300 * HOUR, /이 기간이 시작한/],
    ['이미 있는 관측보다 앞', 3 * HOUR, /이미 적은 시각/],
  ])('%s 시각은 보내지 않고 알린다', async (_, before, reason) => {
    const app = await open();
    await write(app, '5', localInput(Date.now() - before));
    screen.getByText(reason);
    expect(document.activeElement).toBe(fields().seenAt);
    expect(app.api.callsTo(OBSERVE)).toHaveLength(0);
  });

  it('서버가 거절한 이유를 그 칸에 붙이고, 고치면 지운다', async () => {
    const app = await open(budgets(), { [OBSERVE]: () => failure(422, 'UNPROCESSABLE_REQUEST', [
      { path: '/observedAt', reason: '더 늦은 관측이 이미 있습니다' }, { path: '/poolId', reason: '끝난 기간입니다' },
    ]) });
    await write(app, '5');
    await screen.findByText(/이 한도에는 더 적을 수 없습니다/);
    const { seenAt } = fields();
    expect(seenAt.getAttribute('aria-invalid')).toBe('true');
    const describing = document.getElementById(seenAt.getAttribute('aria-describedby')!.split(' ')[1])!;
    expect(describing.textContent).toBe('더 늦은 관측이 이미 있습니다');
    fireEvent.change(seenAt, { target: { value: localInput(Date.now() - 30 * 60_000) } });
    expect(seenAt.getAttribute('aria-invalid')).toBe('false');
  });

  it('응답을 잃으면 스스로 다시 보내지 않고, 같은 내용은 같은 키로, 고친 내용은 새 키로 보낸다', async () => {
    const app = await open(budgets(), { [OBSERVE]: networkError });
    await write(app, '5');
    await screen.findByText(/적혔는지 알 수 없습니다/);
    expect(app.api.callsTo(OBSERVE)).toHaveLength(1);
    // 실제로는 적혀서 다시 읽은 관측이 같은 시각이다. 이때도 앞의 결과를 확인할 수 있어야 한다
    app.serve(budgets([account({ pools: [pool({ observation: { providerRemaining: '5', observedAt: sentAt } })] })]));
    fireEvent(window, new Event('visibilitychange'));
    await waitFor(async () => expect(value(await card(), '마지막 확인')).toMatch(/남은 양 5 글자/));
    await write(app, '5.0');
    await waitFor(() => expect(app.api.callsTo(OBSERVE)).toHaveLength(2));
    await screen.findByText(/적혔는지 알 수 없습니다/);
    app.api.routes[OBSERVE] = (init) => recorded(init);
    await write(app, '6', localInput(Date.now() - 60_000));
    await screen.findByText(/^적었습니다/);
    const keys = app.api.callsTo(OBSERVE).map((call) => headersOf(call)['Idempotency-Key']);
    expect(keys[0]).toMatch(/^[0-9a-f]{32}$/);
    expect(keys[1]).toBe(keys[0]);
    expect(keys[2]).not.toBe(keys[0]);
  });

  it('응답을 잃은 뒤 같은 내용이 422 면 앞 요청을 잊고 다시 읽은 관측으로 검사한다', async () => {
    const app = await open(budgets(), { [OBSERVE]: networkError });
    await write(app, '5');
    await screen.findByText(/적혔는지 알 수 없습니다/);
    app.api.routes[OBSERVE] = () => {
      app.serve(budgets([account({ pools: [pool({ observation: { providerRemaining: '9', observedAt: ago(60_000) } })] })]));
      return failure(422, 'UNPROCESSABLE_REQUEST', [{ path: '/observedAt', reason: '더 늦은 관측이 이미 있습니다' }]);
    };
    await app.press('적기');
    await screen.findByText('더 늦은 관측이 이미 있습니다', { selector: 'p' });
    // 거절된 뒤에도 최신 관측을 읽어 온다
    await waitFor(async () => expect(value(await card(), '마지막 확인')).toMatch(/남은 양 9 글자/));
    await app.press('적기');
    await screen.findByText(/^이미 적은 시각/);
    expect(app.api.callsTo(OBSERVE)).toHaveLength(2);
  });

  it('세션 토큰이 바뀌었으면 다시 눌렀을 때 새 토큰과 같은 키로 보낸다', async () => {
    const app = await open(budgets(), { [OBSERVE]: () => {
      app.api.routes[SESSION] = () => reply(200, enrolled('csrf-2'));
      app.api.routes[OBSERVE] = (init) => recorded(init);
      return failure(403, 'CSRF_TOKEN_INVALID');
    } });
    const sessions = app.api.callsTo(SESSION).length;
    await write(app, '5');
    await waitFor(() => expect(app.api.callsTo(SESSION)).toHaveLength(sessions + 1));
    await settle();
    await card();
    await app.press('적기');
    await screen.findByText(/^적었습니다/);
    const sent = app.api.callsTo(OBSERVE).map(headersOf);
    expect(sent.map((headers) => headers['X-CSRF-Token'])).toEqual(['csrf-1', 'csrf-2']);
    expect(sent[1]['Idempotency-Key']).toBe(sent[0]['Idempotency-Key']);
  });

  it('권한을 잃었으면 다시 읽지 못해도 값을 감추고 초점을 옮긴다', async () => {
    const app = await open(budgets(), { [OBSERVE]: () => failure(403, 'CHANNEL_ACCESS_DENIED') });
    await write(app, '5');
    await waitFor(() => expect(screen.queryByRole('article')).toBeNull());
    screen.getByText('관리자 권한을 확인할 때까지 값을 감춥니다.');
    await waitFor(() => expect(document.activeElement).toBe(screen.getByRole('button', { name: '다시 시도' })));
  });

  it('연달아 눌러도 한 번만 보낸다', async () => {
    const app = await open(budgets(), { [OBSERVE]: () => new Promise(() => {}) });
    await app.press('남은 양 적기');
    await app.user.type(fields().remaining, '5');
    fireEvent.change(fields().seenAt, { target: { value: localInput(Date.parse(sentAt)) } });
    const button = screen.getByRole('button', { name: '적기' });
    // 두 번째 누름이 다시 그리기 전에 온다
    act(() => {
      button.click();
      button.click();
    });
    await waitFor(() => expect(button.textContent).toBe('보내는 중'));
    await settle();
    expect(app.api.callsTo(OBSERVE)).toHaveLength(1);
  });

  it('끝난 한도에 적어 새 기간이 열리면 알린다', async () => {
    const ended = pool({ startsAt: ago(480 * HOUR), endsAt: ago(12 * HOUR), available: null, observation: null });
    const app = await open(budgets([account({ pools: [ended] })]), {
      [OBSERVE]: (init) => {
        app.serve(budgets([account({ pools: [pool({ id: 'pool-2', startsAt: ago(12 * HOUR) })] })]));
        return recorded(init, 'pool-2');
      },
    });
    await screen.findByText(/지금 남은 양을 적으면 새 기간이 열립니다/);
    await write(app, '5', localInput(Date.now() - 13 * HOUR));
    screen.getByText(/앞의 기간이 끝난/);
    await write(app, '5');
    await screen.findByText(/^앞의 기간이 끝나 새 기간을 열어 적었습니다/);
    expect(bodyOf(app.api.callsTo(OBSERVE)[0]).poolId).toBe('pool-1');
    expect(document.activeElement).toBe(screen.getByRole('button', { name: '남은 양 적기' }));
  });
});

describe('상한과 막힘', () => {
  const changed = (init: RequestInit) => {
    const body = JSON.parse(String(init.body));
    return pool({ appLimit: body.appLimit, blockedReason: body.blocked ? 'MANUAL' : null, version: 4 });
  };
  const type = async (app: Awaited<ReturnType<typeof open>>, text: string) =>
    app.user.type(await screen.findByLabelText('새 상한 (글자)'), text);
  /** 서버처럼 바꾼 값을 다음 조회에도 준다. */
  const accept = (app: () => Awaited<ReturnType<typeof open>>) => (init: RequestInit) => {
    const next = changed(init);
    app().serve(budgets([account({ pools: [next] })]));
    return reply(200, next);
  };

  it('앞뒤 값과 멈추는 것을 확인받고 확인한 버전으로 보낸다', async () => {
    const app = await open(budgets(), { [POLICY]: accept(() => app) });
    await type(app, '50000.0');
    await app.press('상한 바꾸기');
    const group = screen.getByRole('group', { name: '상한 바꾸기 확인' });
    expect(group.textContent).toContain('100,000 글자 → 50,000 글자');
    expect(group.textContent).toContain('새 예약이 거절되어, 이 한도를 쓰는 작업이 실패하거나 멈춥니다');
    expect(group.textContent).toContain('이미 보낸 요청은 취소되지 않고');
    expect(group.textContent).toContain('다음 기간도 이어받습니다');
    expect(app.api.callsTo(POLICY)).toHaveLength(0);
    await app.user.click(within(group).getByRole('button', { name: '상한 바꾸기' }));
    await screen.findByText('바꿨습니다. 상한 50,000 글자, 열림');
    const [call] = app.api.callsTo(POLICY);
    expect(bodyOf(call)).toEqual({ appLimit: '50000', blocked: false });
    expect(headersOf(call)['If-Match']).toBe('"3"');
    expect(headersOf(call)['Idempotency-Key']).toBeUndefined();
    expect(value(await card(), '앱 상한')).toBe('50,000 글자');
  });

  it('막힌 한도의 상한만 바꿔도 막힌 채로 보낸다', async () => {
    const app = await open(budgets([account({ pools: [pool({ blockedReason: 'UNEXPECTED_USAGE' })] })]), { [POLICY]: accept(() => app) });
    await type(app, '200000');
    await app.press('상한 바꾸기');
    screen.getByText(/상한을 바꿔도 풀리지 않습니다/);
    await app.user.click(within(screen.getByRole('group', { name: '상한 바꾸기 확인' })).getByRole('button', { name: '상한 바꾸기' }));
    await waitFor(() => expect(app.api.callsTo(POLICY).map(bodyOf)).toEqual([{ appLimit: '200000', blocked: true }]));
  });

  it('막고 풀 때 상한은 그대로 보내고, 자동으로 막힌 것을 풀 때는 원인부터 확인하게 한다', async () => {
    const app = await open(budgets(), { [POLICY]: accept(() => app) });
    await app.confirm('한도 막기');
    await screen.findByText('바꿨습니다. 상한 100,000 글자, 막힘');
    await app.press('막은 한도 풀기');
    expect(screen.queryByText('원인을 먼저 확인하세요')).toBeNull();
    app.serve(budgets([account({ pools: [pool({ blockedReason: 'CASH_CHARGED', version: 5 })] })]));
    await app.press('다시 읽기');
    await screen.findByText('현금이 나가서 자동으로 막음');
    await app.press('막은 한도 풀기');
    screen.getByText('원인을 먼저 확인하세요');
    expect(app.api.callsTo(POLICY).map(bodyOf)).toEqual([{ appLimit: '100000', blocked: true }]);
  });

  it.each([['1,000', /쉼표 없이/], ['500001', /500,000 글자까지/], ['100000', '지금 상한과 같습니다.']])(
    '%s 은 바꿀 수 없다', async (text, reason) => {
      const app = await open();
      await type(app, text);
      screen.getByText(reason);
      expect(screen.queryByRole('button', { name: '상한 바꾸기' })).toBeNull();
    });

  it('글자 수가 아닌 한도에는 500,000 의 상한을 두지 않는다', async () => {
    const app = await open(budgets([account({ pools: [pool({ unit: 'CREDITS' })] })]));
    await app.user.type(await screen.findByLabelText('새 상한 (크레딧)'), '500001');
    screen.getByRole('button', { name: '상한 바꾸기' });
  });

  it('보내기 직전에 다시 읽어 바뀌었으면 보내지 않고 새 값을 보인다', async () => {
    const app = await open(budgets(), { [POLICY]: () => reply(200, pool()) });
    await card();
    await app.press('한도 막기');
    app.serve(budgets([account({ pools: [pool({ appLimit: '7', version: 4 })] })]));
    await app.user.click(within(screen.getByRole('group', { name: '한도 막기 확인' })).getByRole('button', { name: '한도 막기' }));
    await screen.findByText(/그사이 상태가 바뀌어 실행하지 않았습니다/);
    expect(value(await card(), '앱 상한')).toBe('7 글자');
    expect(app.api.callsTo(POLICY)).toHaveLength(0);
  });

  it('다음 기간이 시작했으면 앞 기간의 확인으로 보내지 않는다', async () => {
    const app = await open();
    await app.press('한도 막기');
    const past = pool({ endsAt: ago(HOUR), available: null });
    app.serve(budgets([account({ pools: [past, pool({ id: 'pool-2', startsAt: ago(HOUR) })] })]));
    await app.user.click(within(screen.getByRole('group', { name: '한도 막기 확인' })).getByRole('button', { name: '한도 막기' }));
    await screen.findByText(/그사이 상태가 바뀌어 실행하지 않았습니다/);
    expect(app.api.callsTo(POLICY)).toHaveLength(0);
  });

  it('409 는 다시 보내지 않고 최신 값을 읽는다', async () => {
    const app = await open(budgets(), { [POLICY]: () => {
      app.serve(budgets([account({ pools: [pool({ appLimit: '7', version: 4 })] })]));
      return failure(409, 'VERSION_CONFLICT');
    } });
    await app.confirm('한도 막기');
    await screen.findByText(/바꾸지 않았습니다. 다른 곳에서 먼저 바꿨거나/);
    await waitFor(async () => expect(value(await card(), '앱 상한')).toBe('7 글자'));
    expect(app.api.callsTo(POLICY)).toHaveLength(1);
    expect(screen.queryByRole('group', { name: '한도 막기 확인' })).toBeNull();
  });

  it.each([
    ['바뀌었으면', true, /보낸 값과 같습니다/], ['바뀌지 않았으면', false, /보낸 값과 다릅니다/],
  ])('응답을 잃으면 다시 읽어 견준다: %s', async (_, applied, message) => {
    const app = await open(budgets(), { [POLICY]: (init) => {
      if (applied) app.serve(budgets([account({ pools: [changed(init)] })]));
      return networkError();
    } });
    await app.confirm('한도 막기');
    await screen.findByText(message);
    expect(app.api.callsTo(POLICY)).toHaveLength(1);
  });

  it('응답을 잃고 다시 읽지도 못하면 모른다고 한다', async () => {
    const app = await open(budgets(), { [POLICY]: () => {
      app.api.routes[BUDGETS] = refused;
      return networkError();
    } });
    await app.confirm('한도 막기');
    await screen.findByText(/다시 읽지 못했습니다/);
  });

  it('다시 읽지 못하면 보내지 않는다', async () => {
    const app = await open();
    await app.press('한도 막기');
    app.api.routes[BUDGETS] = refused;
    await app.user.click(within(screen.getByRole('group', { name: '한도 막기 확인' })).getByRole('button', { name: '한도 막기' }));
    await screen.findByText(/지금 상태를 읽지 못해 실행하지 않았습니다/);
    expect(app.api.callsTo(POLICY)).toHaveLength(0);
  });

  it('이 기기의 시계가 뒤로 가도 앞에 읽은 값을 새 값으로 쓰지 않는다', async () => {
    vi.useFakeTimers({ now: Date.now(), toFake: ['Date'] });
    const app = await open();
    await app.press('한도 막기');
    app.serve(budgets([account({ pools: [pool({ appLimit: '7', version: 4 })] })]));
    vi.setSystemTime(Date.now() - 2 * HOUR);
    await app.user.click(within(screen.getByRole('group', { name: '한도 막기 확인' })).getByRole('button', { name: '한도 막기' }));
    await screen.findByText(/그사이 상태가 바뀌어 실행하지 않았습니다/);
    expect(app.api.callsTo(POLICY)).toHaveLength(0);
  });

  it.each([['실패해도', refused], ['늦어도', () => new Promise<Response>(() => {})]])(
    '바꾼 뒤의 조회가 %s 바꾼 값을 보인다', async (_, next) => {
      const app = await open(budgets(), { [POLICY]: (init) => {
        app.api.routes[BUDGETS] = next;
        return reply(200, changed(init));
      } });
      await app.confirm('한도 막기');
      await screen.findByText('바꿨습니다. 상한 100,000 글자, 막힘');
      expect(value(await card(), '막힌 이유')).toBe('사람이 막음');
    });

  it('늦게 온 응답이 더 새로운 값을 덮지 않는다', async () => {
    let answer: (response: Response) => void = () => {};
    const app = await open(budgets(), { [POLICY]: () => new Promise((resolve) => (answer = resolve)) });
    await app.confirm('한도 막기');
    await waitFor(() => expect(app.api.callsTo(POLICY)).toHaveLength(1));
    app.serve(budgets([account({ pools: [pool({ appLimit: '7', version: 5 })] })]));
    await app.press('다시 읽기');
    await waitFor(async () => expect(value(await card(), '앱 상한')).toBe('7 글자'));
    app.api.routes[BUDGETS] = refused;
    answer(reply(200, pool({ blockedReason: 'MANUAL', version: 4 })));
    await screen.findByText(/새로 읽지 못했습니다/);
    expect(value(await card(), '앱 상한')).toBe('7 글자');
    expect(screen.queryByText(/^바꿨습니다/)).toBeNull();
  });

  it('권한을 잃었으면 값을 감춘다', async () => {
    const app = await open(budgets(), { [POLICY]: () => failure(403, 'CHANNEL_ACCESS_DENIED') });
    await app.confirm('한도 막기');
    await waitFor(() => expect(screen.queryByRole('article')).toBeNull());
    screen.getByText('관리자 권한을 확인할 때까지 값을 감춥니다.');
  });

  it('인증 코드를 기다리는 동안 새 상한을 고칠 수 없고 취소하면 다시 고친다', async () => {
    const app = await open(budgets(), { [POLICY]: () => failure(403, 'RECENT_MFA_REQUIRED') });
    await type(app, '5');
    await app.press('상한 바꾸기');
    const field = screen.getByLabelText<HTMLInputElement>('새 상한 (글자)');
    expect(field.readOnly).toBe(false);
    await app.user.click(within(screen.getByRole('group', { name: '상한 바꾸기 확인' })).getByRole('button', { name: '상한 바꾸기' }));
    await screen.findByLabelText('인증 코드');
    await app.user.type(field, '0');
    expect(field.value).toBe('5');
    await app.press('취소');
    await app.user.type(field, '0');
    expect(field.value).toBe('50');
  });

  it('보내는 동안 새 상한을 고칠 수 없다', async () => {
    const app = await open(budgets(), { [POLICY]: () => new Promise(() => {}) });
    await type(app, '5');
    await app.confirm('상한 바꾸기');
    expect(screen.getByLabelText<HTMLInputElement>('새 상한 (글자)').readOnly).toBe(true);
  });

  it.each([
    // 실사용 3000, 예약 1000, 결과 모름 2000
    ['6000', pool(), /지금부터 새 예약이 거절/], ['6001', pool(), /새 상한에 닿으면 새 예약이 거절/],
    ['5', pool({ appLimit: '1' }), /앱 상한만 늘어납니다.+계속 거절됩니다/], ['200000', pool(), /공급사에 남은 양이 늘지는 않습니다\.$/],
  ])('새 상한 %s 의 영향을 쓴 양과 견줘 말한다', async (text, now, message) => {
    const app = await open(budgets([account({ pools: [now] })]));
    await type(app, text);
    await app.press('상한 바꾸기');
    within(screen.getByRole('group', { name: '상한 바꾸기 확인' })).getByText(message);
  });

  it('같은 단위의 다른 한도도 막혔으면 그것도 풀어야 한다고 하고, 먼저 남은 양을 적게 한다', async () => {
    const app = await open(budgets([account({ pools: [
      pool({ blockedReason: 'UNEXPECTED_USAGE' }), pool({ id: 'day', poolKind: 'PER_DAY', blockedReason: 'UNEXPECTED_USAGE' }),
    ] })]));
    const month = within(await screen.findByRole('article', { name: '한 달 한도 · 글자' }));
    await app.user.click(month.getByRole('button', { name: '막은 한도 풀기' }));
    month.getByText(/다른 한도\(하루 한도\)도 막혀 있습니다/);
    month.getByText(/풀기 전에 공급사에 남은 양을 새로 적으세요/);
  });

  it('한 번 쓰는 한도를 막을 때는 다음 기간을 말하지 않는다', async () => {
    const app = await open(budgets([account({ pools: [pool({ poolKind: 'PER_NONE' })] })]));
    await app.press('한도 막기');
    expect((await card()).textContent).toContain('이미 보낸 요청은 취소되지 않고');
    expect((await card()).textContent).not.toContain('다음 기간');
  });

  it('2단계 인증이 필요하면 코드를 확인하고 이어서 한 번 보낸다', async () => {
    const app = await open(budgets(), {
      [POLICY]: () => failure(403, 'RECENT_MFA_REQUIRED'),
      [VERIFY]: () => {
        app.api.routes[SESSION] = () => reply(200, enrolled('csrf-2'));
        app.api.routes[POLICY] = accept(() => app);
        return reply(200, enrolled('csrf-2'));
      },
    });
    await app.confirm('한도 막기');
    await app.user.type(await screen.findByLabelText('인증 코드'), '000001');
    await app.press('확인하고 한도 막기');
    await screen.findByText('바꿨습니다. 상한 100,000 글자, 막힘');
    expect(app.api.callsTo(POLICY).map((call) => headersOf(call)['X-CSRF-Token'])).toEqual(['csrf-1', 'csrf-2']);
  });
});
