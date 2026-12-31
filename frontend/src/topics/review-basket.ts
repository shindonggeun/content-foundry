import type { ApiError } from '@/api/client';
import type { Evidence, ResearchReviewCreate, ResearchRevision } from '@/api/research';
import { safeLink } from '@/components/external-link';

export type Finding = NonNullable<Evidence['review']>['finding'];
export type Values = Pick<NonNullable<Evidence['review']>, 'finding' | 'locatorConfirmed' | 'rightsConfirmed' | 'expiresAt'>;
type EvidenceId = { claimId: string; sourceVersionId: string; locator: string };
/** before 는 담을 때 이미 있던 검토다. */
export type Entry = EvidenceId & { values: Values; before: Values | null };
/**
 * origins 의 null 은 따로 된 원자료, KEEP 은 새로 정하지 않음, 나머지 글은 같은 원자료인 원문이다. '' 는 같은 원자료라고만 하고
 * 원문을 아직 고르지 않은 것이다. asked 는 서버가 원천을 물은 원문이다.
 */
export type Basket = { base: number; entries: Entry[]; origins: Record<string, string | null>; asked: string[] };

export type Spot = { claimNo: number; index: number; evidence: Evidence };
/** known 은 이 회차의 검토로 아는 원천이고, 모르면 null 이다. 주소가 같은 버전은 언제나 한 원천이라 함께 안다. */
export type Source = { name: string; url: string; places: string[]; known: string | null; direct: boolean };
/** 이 회차에서 검토할 수 있는 근거와 원문. 가짜 원문은 없다. */
export type Facts = { research: ResearchRevision; spots: Map<string, Spot>; sources: Map<string, Source> };

export const KEEP = 'keep';
export const MAX_BODY_BYTES = 64 * 1024;
const FINDINGS: Finding[] = ['UNCHECKED', 'DIRECT', 'AUTHORITATIVE', 'PARTIAL', 'REFUTES', 'CONTEXT'];
const UTC_INSTANT = /^\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d(\.\d{1,9})?Z$/;
const UUIDS = /[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}/g;

/** 한 주장이 같은 원문의 같은 위치를 여러 번 인용했으면 서버가 하나로 본다. */
export const keyOf = ({ claimId, sourceVersionId, locator }: EvidenceId) => JSON.stringify([claimId, sourceVersionId, locator]);
export const placeOf = ({ claimNo, index }: Pick<Spot, 'claimNo' | 'index'>) => `주장 ${claimNo} · 근거 ${index + 1}`;

export function factsOf(research: ResearchRevision): Facts {
  const spots: Facts['spots'] = new Map();
  const sources: Facts['sources'] = new Map();
  const origins = new Map<string, string>();
  research.claims.forEach(({ claimId, evidence: items }, claimIndex) => items.forEach((evidence, index) => {
    const { sourceVersionId, locator, provider, url, versionNo, review } = evidence;
    if (provider === 'FAKE') return;
    const spot = { claimNo: claimIndex + 1, index, evidence };
    const key = keyOf({ claimId, sourceVersionId, locator });
    if (!spots.has(key)) spots.set(key, spot);
    const source = sources.get(sourceVersionId) ??
      { name: `${safeLink(url)?.host ?? '열 수 없는 주소'} 버전 ${versionNo}`, url, places: [], known: null, direct: false };
    source.places.push(placeOf(spot));
    source.direct ||= review?.finding === 'DIRECT';
    sources.set(sourceVersionId, source);
    if (review) origins.set(url, review.originId);
  }));
  const names = new Map<string, number>();
  for (const { name } of sources.values()) names.set(name, (names.get(name) ?? 0) + 1);
  for (const source of sources.values()) {
    source.known = origins.get(source.url) ?? null;
    // 경로에는 접근 값이 들어 있을 수 있어 적지 않고, 호스트와 버전이 같으면 쓰인 곳으로 구분한다
    if (names.get(source.name)! > 1) source.name += `(${source.places[0]})`;
  }
  return { research, spots, sources };
}

export const valuesOf = (review: Evidence['review']): Values | null => review && {
  finding: review.finding,
  locatorConfirmed: review.locatorConfirmed,
  rightsConfirmed: review.rightsConfirmed,
  expiresAt: review.expiresAt,
};

// 서버는 같은 시각을 초 아래 자릿수가 다르게 적을 수 있다
const time = ({ expiresAt }: Values) => expiresAt && Date.parse(expiresAt);
export const same = (a: Values | null, b: Values | null) => a === b || (a !== null && b !== null && a.finding === b.finding &&
  a.locatorConfirmed === b.locatorConfirmed && a.rightsConfirmed === b.rightsConfirmed && time(a) === time(b));

const spotOf = (facts: Facts, entry: Entry) => facts.spots.get(keyOf(entry));
export const reviewOf = (facts: Facts, entry: Entry) => valuesOf(spotOf(facts, entry)?.evidence.review ?? null);
export const reviewChanged = (facts: Facts, entry: Entry) => !same(entry.before, reviewOf(facts, entry));

/** 서버가 거절할 검토와 그 이유. current 는 이 회차에 이미 있는 검토다. */
export function valueProblems(values: Values, current: Values | null, now: number) {
  const problems: Partial<Record<keyof Values, string>> = {};
  if (current?.finding === 'REFUTES' && values.finding !== 'REFUTES') {
    if (values.finding === 'UNCHECKED') problems.finding = '반증으로 검토한 근거는 검토를 마치지 않은 상태로 되돌릴 수 없습니다.';
    else if (!values.locatorConfirmed) problems.locatorConfirmed = '반증으로 검토한 근거입니다. 원문에서 위치를 확인해야 다른 결과로 바꿀 수 있습니다.';
  }
  if (values.expiresAt !== null && !(UTC_INSTANT.test(values.expiresAt) && Date.parse(values.expiresAt) > now)) {
    problems.expiresAt = '기한은 지금보다 뒤여야 합니다.';
  }
  return problems;
}

export function entryProblems(facts: Facts, entry: Entry, now: number) {
  const current = reviewOf(facts, entry);
  const problems = Object.values(valueProblems(entry.values, current, now));
  // 담은 사람이 보지 못한 반증이다
  if (overturns(facts, entry) && entry.before?.finding !== 'REFUTES') problems.push('담은 뒤에 반증으로 검토된 근거입니다. 다시 담아야 다른 결과로 바꿀 수 있습니다.');
  return problems;
}

/** 저장하면 찾아 둔 반증이 다른 결과로 바뀐다. */
export const overturns = (facts: Facts, entry: Entry) => reviewOf(facts, entry)?.finding === 'REFUTES' && entry.values.finding !== 'REFUTES';

// ---- 원천

/** problem 의 missing 은 아직 고르지 않은 것이다. */
export type Question = { id: string; mayKeep: boolean; pointed: boolean; problem: { missing: boolean; reason: string } | null };

/** 다른 원문과 같은 원자료라고 답했다. */
const points = (origin: string | null | undefined) => typeof origin === 'string' && origin !== KEEP;

/**
 * 원천을 물을 원문과 답의 문제. 독립 원천으로 새로 세거나, 이 화면이 원천을 모르거나, 서버가 물은 원문을 묻는다. 그 뒤에 답이
 * 가리켰지만 원천을 모르는 원문을 잇는다. 원천은 이 회차 밖에서 정해졌을 수 있어, 모르는 것은 막지 않고 서버의 422 에 맡긴다.
 */
export function questionsOf({ sources }: Facts, { entries, origins, asked }: Basket): Question[] {
  const used = new Set(entries.map(({ sourceVersionId }) => sourceVersionId));
  const direct = new Set(entries.filter(({ values }) => values.finding === 'DIRECT').map(({ sourceVersionId }) => sourceVersionId));
  const counted = (id: string) => direct.has(id) && !sources.get(id)!.direct;
  const ids = new Set([...sources].filter(([id, { known }]) => used.has(id) && (known === null || counted(id) || asked.includes(id))).map(([id]) => id));
  const pointed = new Set<string>();
  // 도는 동안 늘어난 원문도 본다
  for (const id of ids) {
    const target = sources.has(origins[id] ?? '') ? origins[id]! : null;
    if (target === null) continue;
    pointed.add(target);
    if (sources.get(target)!.known === null) ids.add(target);
  }
  const mayKeep = (id: string) => sources.get(id)!.known === null && !counted(id) && !asked.includes(id);
  const answered = (id: string) => origins[id] === null || (origins[id] === KEEP ? mayKeep(id) : sources.has(origins[id] ?? ''));
  /** 이 답대로면 어느 원천인가. 아직 원천이 없는 원문은 주소로 대신하고, 알 수 없으면 null 이다. */
  const stated = (id: string) => {
    if (!answered(id) || origins[id] === KEEP) return null;
    const from = origins[id] ?? id;
    return sources.get(from)!.known ?? (origins[from] === null ? sources.get(from)!.url : null);
  };

  function problemOf(id: string): Question['problem'] {
    const { url, known } = sources.get(id)!;
    const origin = origins[id];
    const wrong = (reason: string) => ({ missing: false, reason });
    if (!answered(id)) return { missing: true, reason: origin === '' ? '같은 원자료인 원문을 고르세요.' : '이 원문의 원천을 고르세요.' };
    if (origin === KEEP) return null;
    if (origin && ids.has(origin) && points(origins[origin])) return wrong('고른 원문도 다른 원문을 가리킵니다. 따로 된 원자료로 답한 원문을 고르세요.');
    if (known === null) {
      const other = [...ids].some((id2) => sources.get(id2)!.url === url && stated(id2) !== null && stated(id) !== null && stated(id2) !== stated(id));
      return other ? wrong('주소가 같은 다른 버전과 원천을 다르게 골랐습니다.') : null;
    }
    if (origin) {
      const target = sources.get(origin)!.known;
      return target !== null && target !== known ? wrong('이 원문은 이미 다른 원천으로 정해져 있어 고른 원문과 묶을 수 없습니다.') : null;
    }
    const joined = (address: string) => [...ids].some((from) => sources.get(from)!.url === address && origins[from] && sources.get(origins[from])?.url === url);
    const shared = [...sources.values()].find((source) => source.url !== url && source.known === known && !joined(source.url));
    return shared ? wrong(`이미 ${shared.name} 원문과 같은 원자료로 정해져 있습니다. 그 원문을 고르세요.`) : null;
  }
  return [...ids].map((id) => ({ id, mayKeep: mayKeep(id), pointed: pointed.has(id), problem: problemOf(id) }));
}

/** 같은 원자료로 고를 수 있는 원문. 다른 원문을 가리키는 원문과, 이미 다른 원천으로 정한 원문은 뺀다. */
export function targetsOf({ sources }: Facts, { origins }: Basket, id: string): string[] {
  const { known } = sources.get(id)!;
  return [...sources].filter(([other, source]) => other !== id && !points(origins[other]) &&
    (known === null || source.known === null || known === source.known)).map(([other]) => other);
}

export const sourceName = ({ sources }: Facts, id: string) => sources.get(id)?.name ?? '이 회차에 없는 원문';

const PLACES_SHOWN = 3;
export function sourceUse({ sources }: Facts, id: string): string {
  const { places } = sources.get(id)!;
  const more = places.length - PLACES_SHOWN;
  return `${places.slice(0, PLACES_SHOWN).join(', ')}${more > 0 ? ` 외 ${more}곳` : ''}`;
}

// ---- 담기와 보내기

export function put(basket: Basket, entry: Entry): Basket {
  const at = basket.entries.findIndex((other) => keyOf(other) === keyOf(entry));
  return { ...basket, entries: at < 0 ? [...basket.entries, entry] : basket.entries.map((other, index) => (index === at ? entry : other)) };
}

/** 더 묻지 않는 답을 지우고 순서를 맞춘다. 같은 내용은 같은 글이 되어 같은 멱등 키를 쓴다. */
export function tidy(facts: Facts, basket: Basket): Basket {
  const { base, entries, origins, asked } = basket;
  const answers = questionsOf(facts, basket).filter(({ id, mayKeep }) => id in origins && (origins[id] !== KEEP || mayKeep));
  return {
    base,
    entries,
    origins: Object.fromEntries(answers.map(({ id }) => [id, origins[id]!])),
    asked: asked.filter((id) => entries.some(({ sourceVersionId }) => sourceVersionId === id)),
  };
}

/** 담은 것을 새 회차로 옮긴다. 원천은 이 회차의 다른 원문과 견준 답이라 다시 묻는다. */
export function carry(basket: Basket, facts: Facts) {
  const found = basket.entries.filter((entry) => spotOf(facts, entry));
  // 응답을 잃은 저장이 이 회차를 만들었으면 담은 검토가 그대로 들어 있다
  const entries = found.filter((entry) => !(reviewChanged(facts, entry) && same(entry.values, reviewOf(facts, entry))));
  return {
    basket: { base: facts.research.researchRevision, entries, origins: {}, asked: [] } satisfies Basket,
    moved: entries.length,
    saved: found.length - entries.length,
    missing: basket.entries.length - found.length,
  };
}

export function bodyOf(facts: Facts, basket: Basket): ResearchReviewCreate {
  return {
    researchRevision: basket.base,
    sources: questionsOf(facts, basket).filter(({ id }) => basket.origins[id] !== KEEP)
      .map(({ id }) => ({ sourceVersionId: id, sameOriginAs: basket.origins[id] ?? null })),
    reviews: basket.entries.map((entry) => {
      const { finding, locatorConfirmed, rightsConfirmed, expiresAt } = entry.values;
      return { claimId: entry.claimId, evidenceIndex: spotOf(facts, entry)!.index, finding, locatorConfirmed, rightsConfirmed, expiresAt };
    }),
  };
}

export const bytesOf = (body: ResearchReviewCreate) => new TextEncoder().encode(JSON.stringify(body)).length;

// ---- 저장해 둔 글

/** 깨졌거나 모양이 다르면 null 이다. 이 회차에서 담은 것인데 회차에 없는 근거가 있어도 깨진 것이다. */
export function parseBasket(text: string, facts: Facts): Basket | null {
  let value: unknown;
  try {
    value = JSON.parse(text);
  } catch {
    return null;
  }
  if (!isRecord(value)) return null;
  const { base, entries, origins, asked } = value;
  if (!Number.isInteger(base) || !Array.isArray(entries) || entries.length === 0 || !entries.every(isEntry)) return null;
  if (!isRecord(origins) || !Object.values(origins).every(isText) || !Array.isArray(asked) || !asked.every((id) => typeof id === 'string')) return null;
  if (base === facts.research.researchRevision && !entries.every((entry) => spotOf(facts, entry))) return null;
  return { base, entries, origins, asked } as Basket;
}

const isRecord = (value: unknown): value is Record<string, unknown> => typeof value === 'object' && value !== null && !Array.isArray(value);
const isText = (value: unknown) => value === null || typeof value === 'string';

function isEntry(value: unknown): value is Entry {
  if (!isRecord(value)) return false;
  const { claimId, sourceVersionId, locator, values, before } = value;
  return [claimId, sourceVersionId, locator].every((text) => typeof text === 'string') && isValues(values) && (before === null || isValues(before));
}

function isValues(value: unknown): value is Values {
  if (!isRecord(value)) return false;
  const { finding, locatorConfirmed, rightsConfirmed, expiresAt } = value;
  return FINDINGS.includes(finding as Finding) && typeof locatorConfirmed === 'boolean' && typeof rightsConfirmed === 'boolean' &&
    (expiresAt === null || (typeof expiresAt === 'string' && UTC_INSTANT.test(expiresAt)));
}

// ---- 거절한 위치

const FIELDS = new Map([
  ['claimId', '주장'], ['evidenceIndex', '근거'], ['finding', '검토 결과'], ['locatorConfirmed', '위치 확인'],
  ['rightsConfirmed', '이용 권리 확인'], ['expiresAt', '기한'], ['sourceVersionId', '원문'], ['sameOriginAs', '원천'],
]);

/** 서버가 보낸 본문의 위치로 답한 이유를 화면의 번호와 원문 이름으로 바꾼다. body 는 그때 보낸 본문이다. */
export function readableDetails(details: ApiError['details'], body: ResearchReviewCreate, facts: Facts): ApiError['details'] {
  const nameOf = (path: string) => {
    if (/^\/?topicId$/.test(path)) return '주제';
    if (path === '/researchRevision') return '조사 회차';
    if (path === '/sources') return '원문의 원천';
    const [, list, at, field] = /^\/(reviews|sources)\/(\d+)(?:\/(.+))?$/.exec(path) ?? [];
    const review = list === 'reviews' && body.reviews[Number(at)];
    const source = list === 'sources' && body.sources[Number(at)];
    const label = field && (FIELDS.get(field) ?? field);
    if (review) {
      const claimNo = facts.research.claims.findIndex(({ claimId }) => claimId === review.claimId) + 1;
      return [placeOf({ claimNo, index: review.evidenceIndex }), label].filter(Boolean).join(' · ');
    }
    return source ? [`원문 ${sourceName(facts, source.sourceVersionId)}`, label].filter(Boolean).join(' · ') : path;
  };
  return details.map(({ path, reason }) => ({ path: nameOf(path), reason: reason.replace(UUIDS, (id) => sourceName(facts, id)) }));
}

/** 서버가 원천을 적으라고 한 원문. */
export const askedBy = (details: ApiError['details'], { sources }: Facts): string[] =>
  details.filter(({ path }) => path === '/sources').flatMap(({ reason }) => reason.match(UUIDS) ?? []).filter((id) => sources.has(id));
