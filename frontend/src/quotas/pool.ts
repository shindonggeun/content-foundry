import type { Budgets, QuotaPool, SourceMode, UsageUnit } from '@/api/budgets';

/** 서버도 이보다 오래된 관측으로는 예약하지 않는다. */
const OBSERVATION_TTL_MS = 24 * 3_600_000;
export const MAX_CHARACTERS = '500000';

const UNITS: Record<UsageUnit, string> = {
  USD: 'USD', CREDITS: '크레딧', CHARACTERS: '글자', IMAGES: '이미지', SECONDS: '초', QUOTA_UNITS: '할당 단위',
};
const KINDS: Record<string, string> = { PER_DAY: '하루 한도', PER_MONTH: '한 달 한도', PER_NONE: '한 번 쓰는 한도' };
export const BLOCKS: Record<NonNullable<QuotaPool['blockedReason']>, string> = {
  UNEXPECTED_USAGE: '예상이나 기록보다 많이 써서 자동으로 막음',
  CASH_CHARGED: '현금이 나가서 자동으로 막음',
  MANUAL: '사람이 막음',
};

export const unitName = (unit: UsageUnit) => UNITS[unit] ?? unit;
export const kindName = ({ poolKind }: QuotaPool) => KINDS[poolKind] ?? poolKind;
export const poolName = (pool: QuotaPool) => `${kindName(pool)} · ${unitName(pool.unit)}`;
/** 끝나면 다음 기간이 없는 한도. */
export const usedOnce = ({ poolKind }: QuotaPool) => poolKind === 'PER_NONE';

/** 받은 문자열을 수로 바꾸지 않는다. 부동소수는 소수 9자리까지 담지 못한다. */
export const grouped = (value: string) => value.replace(/^\d+/, (whole) => whole.replace(/\B(?=(\d{3})+$)/g, ','));
export const amount = (value: string, unit: UsageUnit) => `${grouped(value)} ${unit === 'IMAGES' ? '장' : unitName(unit)}`;

/** 계약의 Decimal. 뒤 0 만 정리하고 쓸 수 없는 값은 null 이다. */
export function decimal(text: string): string | null {
  const value = text.trim();
  if (value.length > 40 || !/^(0|[1-9][0-9]{0,11})(\.[0-9]+)?$/.test(value)) return null;
  const [whole, digits = ''] = value.split('.');
  const fraction = digits.replace(/0+$/, '');
  return fraction.length > 9 ? null : fraction ? `${whole}.${fraction}` : whole;
}

const scaled = (value: string) => {
  const [whole, fraction = ''] = value.split('.');
  return BigInt(whole + fraction.padEnd(9, '0'));
};
export const exceeds = (a: string, b: string) => scaled(a) > scaled(b);
/** 결과를 모르는 요청도 한도를 잡고 있고, 예약에는 들어 있지 않다. */
export const usedUp = (limit: string, { settledActual, reservedEstimate, unknownEstimate }: QuotaPool) =>
  scaled(limit) <= scaled(settledActual) + scaled(reservedEstimate) + scaled(unknownEstimate);

/** 이웃한 관측을 구별하도록 초까지 보인다. */
export const exactTime = (instant: string) =>
  new Date(instant).toLocaleString('ko-KR', { dateStyle: 'medium', timeStyle: 'medium' });

/** 모르는 방식은 관측이 필요한 것으로 본다. */
export const needsObservation = (mode: SourceMode) => mode !== 'MOCK' && mode !== 'LOCAL';

export const hasEnded = (pool: QuotaPool, now: number) => now >= Date.parse(pool.endsAt);
export const notStarted = (pool: QuotaPool, now: number) => now < Date.parse(pool.startsAt);

/** 받은 뒤 시간이 지나 서버가 더는 답하지 않을 숫자도 모르는 값으로 바꾼다. */
export function availability(mode: SourceMode, pool: QuotaPool, now: number): { known: string } | { unknown: string } {
  if (hasEnded(pool, now)) return { unknown: '기간 끝남' };
  if (notStarted(pool, now)) return { unknown: '아직 시작하지 않은 기간' };
  if (needsObservation(mode)) {
    if (!pool.observation) return { unknown: '확인한 값 없음' };
    if (Date.parse(pool.observation.observedAt) < now - OBSERVATION_TTL_MS) return { unknown: '확인한 지 24시간 지남' };
  }
  return pool.available === null ? { unknown: '서버가 이유를 알려 주지 않음' } : { known: pool.available };
}

/** 같은 종류와 단위의 가장 늦은 기간. 이것만 값을 적거나 바꿀 수 있다. */
export const latestOf = (pools: QuotaPool[], { poolKind, unit }: Pick<QuotaPool, 'poolKind' | 'unit'>) =>
  pools
    .filter((pool) => pool.poolKind === poolKind && pool.unit === unit)
    .reduce<QuotaPool | undefined>(
      (last, pool) => (last && Date.parse(last.startsAt) >= Date.parse(pool.startsAt) ? last : pool), undefined,
    );

/** 한 요청은 단위가 같은 한도 모두에 들어간다. 하나라도 안 되면 예약하지 않는다. */
export const siblingsOf = (pools: QuotaPool[], { poolKind, unit }: QuotaPool) =>
  pools.filter((pool) => pool.unit === unit && pool.poolKind !== poolKind && latestOf(pools, pool) === pool);

/** 이 한도 때문에 새 예약이 거절되면 그 이유. 요청 크기를 몰라, 남은 양이 있으면 거절된다고 하지 않는다. */
export function refusal(mode: SourceMode, pool: QuotaPool, now: number): string | undefined {
  if (pool.blockedReason) return '막힘';
  const available = availability(mode, pool, now);
  if ('known' in available) return available.known === '0' ? '남은 양 없음' : undefined;
  // 관측이 필요 없으면 다음 예약이 새 기간을 연다
  if (hasEnded(pool, now) && !needsObservation(mode) && !usedOnce(pool)) return;
  return `알 수 없음(${available.unknown})`;
}

/** 늦게 온 조회가 더 새로운 값을 덮지 않게 한다. */
export function newest(known: Budgets | undefined, read: Budgets): Budgets {
  if (!known) return read;
  if (Date.parse(known.asOf) > Date.parse(read.asOf)) return known;
  const pools = new Map(known.accounts.flatMap((account) => account.pools).map((pool) => [pool.id, pool]));
  const newer = (pool: QuotaPool) => {
    const before = pools.get(pool.id);
    return before && before.version > pool.version ? before : pool;
  };
  return { ...read, accounts: read.accounts.map((account) => ({ ...account, pools: account.pools.map(newer) })) };
}

/** 서버가 거절할 시각이면 그 이유. */
export function observedAtProblem(pool: QuotaPool, seenAt: number, now: number): string | undefined {
  if (seenAt > now) return '아직 오지 않은 시각입니다.';
  // 끝난 기간에 적으면 서버가 지금 기간을 연다. 새 기간은 앞 기간이 끝난 뒤에 시작한다
  if (hasEnded(pool, now)) {
    return seenAt < Date.parse(pool.endsAt)
      ? `앞의 기간이 끝난 ${exactTime(pool.endsAt)} 이후에 확인한 시각을 적으세요. 새로 시작한 기간 안에서 본 값이어야 합니다.` : undefined;
  }
  if (seenAt < Date.parse(pool.startsAt)) return `이 기간이 시작한 ${exactTime(pool.startsAt)} 이후에 확인한 시각을 적으세요.`;
  if (pool.observation && seenAt <= Date.parse(pool.observation.observedAt)) {
    return `이미 적은 시각(${exactTime(pool.observation.observedAt)})보다 늦어야 합니다.`;
  }
}

/** datetime-local 은 시간대 없이 이 기기의 시각을 쓴다. */
export const localInput = (at: number) =>
  new Date(at - new Date(at).getTimezoneOffset() * 60_000).toISOString().slice(0, 19);
