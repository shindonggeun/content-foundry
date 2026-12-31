import { expect, it } from 'vitest';
import type { Budgets, QuotaPool } from '@/api/budgets';
import {
  amount, availability, decimal, exceeds, latestOf, localInput, newest, observedAtProblem, refusal, siblingsOf, usedUp,
} from '@/quotas/pool';

// UTC 에서 돌면 이 기기의 시각을 UTC 로 바꾸지 않아도 통과한다
process.env.TZ = 'Asia/Seoul';

const at = Date.parse;
const pool = (values: Partial<QuotaPool> = {}): QuotaPool => ({
  id: 'now', poolKind: 'PER_MONTH', unit: 'CHARACTERS', periodKey: '2026-12-01',
  startsAt: '2026-12-01T00:00:00Z', endsAt: '2027-01-01T00:00:00Z',
  appLimit: '1000', reservedEstimate: '0', unknownEstimate: '0', settledActual: '0', available: '700',
  observation: { providerRemaining: '700', observedAt: '2026-12-20T10:00:00.5Z' },
  blockedReason: null, alertedPercent: 0, version: 1, ...values,
});

it('쉼표만 붙이고 큰 수와 소수를 문자열 그대로 보인다', () => {
  expect(amount('123456789012345678901.123456789', 'CREDITS')).toBe('123,456,789,012,345,678,901.123456789 크레딧');
  expect(amount('0', 'USD')).toBe('0 USD');
  expect(amount('999.1234', 'NEW_UNIT' as QuotaPool['unit'])).toBe('999.1234 NEW_UNIT');
});

it.each([
  ['0', '0'], ['0.0', '0'], ['10.50', '10.5'], ['100', '100'], ['100.00', '100'], [' 7 ', '7'],
  ['999999999999.123456789', '999999999999.123456789'], ['1.1234567890', '1.123456789'],
  ['', null], ['.5', null], ['5.', null], ['007', null], ['-1', null], ['+1', null], ['1e3', null], ['1,000', null],
  ['1000000000000', null], ['0.1234567891', null], ['١', null],
  ['1.234.000', null], ['1.5.0', null], ['1.50.', null], ['0'.repeat(50), null], ['1.' + '0'.repeat(50), null],
])('남은 양 %j 는 %j 로 보낸다', (text, sent) => expect(decimal(text)).toBe(sent));

it('부동소수로는 같아 보이는 값도 견준다', () => {
  expect(exceeds('999999999999.000000001', '999999999999')).toBe(true);
  expect(exceeds('500000', '500000')).toBe(false);
  expect(exceeds('9', '10')).toBe(false);
});

it('모르는 양은 이유를 말하고 시간이 지나면 받은 숫자를 버린다', () => {
  const seen = at('2026-12-20T10:00:00.5Z');
  const day = 24 * 3_600_000;
  expect(availability('OFFICIAL_API', pool(), seen + day)).toEqual({ known: '700' });
  expect(availability('OFFICIAL_API', pool(), seen + day + 1)).toEqual({ unknown: '확인한 지 24시간 지남' });
  expect(availability('MANUAL_IMPORT', pool({ observation: null, available: null }), seen)).toEqual({ unknown: '확인한 값 없음' });
  expect(availability('OFFICIAL_API', pool({ available: '0' }), seen)).toEqual({ known: '0' });
  for (const mode of ['MOCK', 'LOCAL'] as const) {
    expect(availability(mode, pool({ observation: null }), seen + 2 * day)).toEqual({ known: '700' });
    expect(availability(mode, pool(), at('2027-01-01T00:00:00Z'))).toEqual({ unknown: '기간 끝남' });
  }
  expect(availability('MOCK', pool(), at('2026-11-30T00:00:00Z'))).toEqual({ unknown: '아직 시작하지 않은 기간' });
  // 이유를 모르는 null 도 0 이 되지 않는다
  expect(availability('MOCK', pool({ available: null }), seen)).toHaveProperty('unknown');
});

it('같은 종류와 단위에서 가장 늦은 기간만 지금 한도다', () => {
  const past = pool({ id: 'past', startsAt: '2026-11-01T00:00:00Z', endsAt: '2026-12-01T00:00:00Z' });
  const other = pool({ id: 'other', unit: 'IMAGES', startsAt: '2027-01-01T00:00:00Z' });
  const pools = [pool(), past, other];
  expect(latestOf(pools, past)?.id).toBe('now');
  expect(latestOf(pools, other)?.id).toBe('other');
  expect(latestOf([], past)).toBeUndefined();
});

it('같은 단위의 다른 한도가 예약을 막는 이유를 말한다', () => {
  const now = at('2026-12-20T12:00:00Z');
  const day = pool({ id: 'day', poolKind: 'PER_DAY' });
  const past = pool({ id: 'past', startsAt: '2026-11-01T00:00:00Z' });
  expect(siblingsOf([day, past, pool(), pool({ id: 'credits', unit: 'CREDITS' })], day).map(({ id }) => id)).toEqual(['now']);
  const because = (values: Partial<QuotaPool>, mode: 'MOCK' | 'OFFICIAL_API' = 'OFFICIAL_API', when = now) => refusal(mode, pool(values), when);
  expect(because({})).toBeUndefined();
  expect(because({ available: '0.000000001' })).toBeUndefined();
  expect(because({ available: '0' })).toBe('남은 양 없음');
  expect(because({ blockedReason: 'MANUAL' })).toBe('막힘');
  expect(because({ observation: null, available: null })).toBe('알 수 없음(확인한 값 없음)');
  const later = at('2027-01-02T00:00:00Z');
  expect(because({}, 'OFFICIAL_API', later)).toBe('알 수 없음(기간 끝남)');
  // 관측이 필요 없으면 다음 예약이 새 기간을 연다. 한 번 쓰는 한도는 열리지 않는다
  expect(because({}, 'MOCK', later)).toBeUndefined();
  expect(because({ poolKind: 'PER_NONE' }, 'MOCK', later)).toBe('알 수 없음(기간 끝남)');
});

it('쓴 양에는 결과를 기다리는 요청과 모르는 요청이 모두 들어간다', () => {
  const used = pool({ settledActual: '10.5', reservedEstimate: '20', unknownEstimate: '0.000000001' });
  expect(usedUp('30.500000001', used)).toBe(true);
  expect(usedUp('30.500000002', used)).toBe(false);
});

it('늦게 온 조회는 더 새로운 조회와 버전을 덮지 않는다', () => {
  const budgets = (asOf: string, version: number): Budgets => ({
    asOf, unresolvedRequests: [], unresolvedRequestsTruncated: false,
    accounts: [{ id: 'a', provider: 'P', label: 'L', sourceMode: 'MOCK', enabled: true, cash: [], cashUnknownSettlements: 0, pools: [pool({ version })] }],
  });
  const versionOf = (value: Budgets) => [value.asOf, value.accounts[0].pools[0].version];
  const [early, late] = ['2026-12-20T00:00:00Z', '2026-12-20T00:00:01Z'];
  expect(versionOf(newest(undefined, budgets(early, 1)))).toEqual([early, 1]);
  expect(versionOf(newest(budgets(late, 2), budgets(early, 1)))).toEqual([late, 2]);
  expect(versionOf(newest(budgets(early, 3), budgets(late, 2)))).toEqual([late, 3]);
  expect(versionOf(newest(budgets(early, 1), budgets(late, 2)))).toEqual([late, 2]);
});

it('서버가 거절할 시각은 보내기 전에 이유를 말한다', () => {
  const now = at('2026-12-21T00:00:00Z');
  const problem = (seenAt: string, over: Partial<QuotaPool> = {}, when = now) => observedAtProblem(pool(over), at(seenAt), when);
  expect(problem('2026-12-21T00:00:00Z')).toBeUndefined();
  expect(problem('2026-12-21T00:00:01Z')).toMatch('아직 오지 않은');
  expect(problem('2026-12-20T10:00:00.5Z')).toMatch('보다 늦어야');
  expect(problem('2026-12-20T10:00:01Z')).toBeUndefined();
  expect(problem('2026-11-30T23:59:59Z', { observation: null })).toMatch('시작한');
  expect(problem('2026-12-01T00:00:00Z', { observation: null })).toBeUndefined();
  // 끝난 기간에 적으면 새 기간이 열린다. 앞 기간의 시각은 받지 않는다
  const later = at('2027-01-03T00:00:00Z');
  expect(problem('2026-12-31T23:59:59Z', {}, later)).toMatch(/앞의 기간이 끝난.+새로 시작한 기간 안에서 본 값/);
  expect(problem('2027-01-02T00:00:00Z', {}, later)).toBeUndefined();
});

it('입력칸의 시각은 이 기기의 시각이고 초까지 돌아온다', () => {
  expect(new Date(0).getTimezoneOffset()).toBe(-540);
  const now = at('2026-12-21T01:02:03.987Z');
  expect(localInput(now)).toBe('2026-12-21T10:02:03');
  expect(at(localInput(now))).toBe(at('2026-12-21T01:02:03Z'));
});
