import { expect, it } from 'vitest';
import type { Evidence, ResearchRevision } from '@/api/research';
import {
  askedBy, bodyOf, carry, entryProblems, factsOf, KEEP, parseBasket, put, questionsOf, readableDetails, reviewChanged, sourceName,
  targetsOf, tidy, valueProblems, type Basket, type Finding, type Values,
} from '@/topics/review-basket';

const uuid = (n: number) => `00000000-0000-4000-8000-${String(n).padStart(12, '0')}`;
const values = (finding: Finding = 'DIRECT', more: Partial<Values> = {}): Values =>
  ({ finding, locatorConfirmed: true, rightsConfirmed: true, expiresAt: null, ...more });
/** 원문 n 의 근거. origin 을 주면 그 원천으로 이미 검토한 것이다. */
const cite = (n: number, { origin, finding = 'DIRECT', ...more }: Partial<Evidence> & { origin?: number; finding?: Finding } = {}): Evidence => ({
  sourceVersionId: uuid(n), locator: '첫 문단', relation: 'SUPPORTS', url: `https://s${n}.example/`, provider: 'HTTP', versionNo: 1,
  fetchedAt: '2026-11-01T00:00:00Z', review: origin === undefined ? null : { ...values(finding), superseded: false, originId: uuid(origin) }, ...more,
});
const revision = (claims: Evidence[][], researchRevision = 3): ResearchRevision => ({
  researchRevision, checkedAt: '2026-12-01T00:00:00Z', omittedRefutationCount: 0, omittedRefutations: [],
  claims: claims.map((evidence, i) => ({
    claimId: uuid(100 + i), version: 1, statement: '문장', scope: '범위', type: 'FACT', verificationStatus: 'UNAVAILABLE', evidence,
  })),
});
const factsWith = (...claims: Evidence[][]) => factsOf(revision(claims));
const entry = (claim: number, source: number, given = values(), before: Values | null = null) =>
  ({ claimId: uuid(100 + claim), sourceVersionId: uuid(source), locator: '첫 문단', values: given, before });
const basket = (entries: Basket['entries'], origins: Basket['origins'] = {}, asked: string[] = []): Basket => ({ base: 3, entries, origins, asked });
const reasons = (facts: ReturnType<typeof factsWith>, given: Basket) =>
  Object.fromEntries(questionsOf(facts, given).flatMap(({ id, problem }) => (problem ? [[Number(id.slice(-3)), problem.missing ? '미답' : problem.reason]] : [])));
/** 물은 원문의 번호. ? 는 이미 정해진 원천을 그대로 쓸 수 있는 것이다. */
const asks = (facts: ReturnType<typeof factsWith>, given: Basket) =>
  questionsOf(facts, given).map(({ id, mayKeep }) => `${Number(id.slice(-3))}${mayKeep ? '?' : ''}`).join(' ');

/** 서버의 decideOrigins 가 거절하는 이유. origins 는 채널에서 주소마다 이미 정한 원천이다. */
function refusals(facts: ReturnType<typeof factsWith>, given: Basket, origins: Record<number, string>) {
  const url = (id: string) => facts.sources.get(id)!.url;
  const known = (id: string) => origins[Number(/s(\d+)/.exec(url(id))![1])];
  const { sources } = bodyOf(facts, given);
  const separate = new Set(sources.filter(({ sourceVersionId: id, sameOriginAs }) => sameOriginAs === null && !known(id)).map((it) => url(it.sourceVersionId)));
  const reasons = sources.flatMap(({ sourceVersionId: id, sameOriginAs: to }) => {
    if (to === null) {
      const same = [url(id), ...sources.filter((it) => it.sameOriginAs && url(it.sameOriginAs) === url(id)).map((it) => url(it.sourceVersionId))];
      return known(id) && [...facts.sources.keys()].some((other) => !same.includes(url(other)) && known(other) === known(id)) ? ['이미 같은 원천'] : [];
    }
    const origin = known(to) ?? (separate.has(url(to)) ? url(to) : null);
    return origin === null ? ['정하지 않은 원문'] : known(id) && known(id) !== origin ? ['다른 원천'] : [];
  });
  const counted = (id: string) => given.entries.some((it) => it.sourceVersionId === id && it.values.finding === 'DIRECT') && !facts.sources.get(id)!.direct;
  const missing = given.entries.map((it) => it.sourceVersionId).some((id) => !sources.some((it) => it.sourceVersionId === id) && (!known(id) || counted(id)));
  return missing ? [...reasons, '빠진 원문'] : reasons;
}

it('원천은 독립 원천으로 새로 세거나 이 화면이 모르는 원문만 묻는다', () => {
  const facts = factsWith([cite(1), cite(2, { origin: 9, finding: 'PARTIAL' }), cite(3, { origin: 8 }), cite(4)]);
  expect(asks(facts, basket([entry(0, 1, values('REFUTES'))]))).toBe('1?');
  expect(asks(facts, basket([entry(0, 1)]))).toBe('1');
  expect(asks(facts, basket([entry(0, 2, values('REFUTES'))]))).toBe('');
  expect(asks(facts, basket([entry(0, 2)]))).toBe('2');
  expect(asks(facts, basket([entry(0, 3)]))).toBe('');
  // 다른 주장에서라도 그 원문을 직접 뒷받침으로 검토한 적이 있으면 다시 묻지 않는다
  const reused = factsWith([cite(1, { origin: 9 })], [cite(1, { origin: 9, finding: 'CONTEXT' })]);
  expect(asks(reused, basket([entry(1, 1)]))).toBe('');
});

it('서버가 원천 없이 받는 반증은 화면에서도 거짓 답 없이 저장된다', () => {
  const refuting = (n: number) => entry(0, n, values('REFUTES'));
  const passes = (facts: ReturnType<typeof factsWith>, given: Basket, origins: Record<number, string>) => {
    expect(reasons(facts, given)).toEqual({});
    expect(refusals(facts, given, origins)).toEqual([]);
    return bodyOf(facts, given).sources;
  };
  // 같은 주소의 앞 버전을 이미 다른 원문과 묶었다. 새 버전의 반증에는 원천을 묻지 않는다
  const newer = factsWith([cite(1, { origin: 9, finding: 'PARTIAL' }), cite(2, { url: 'https://s1.example/', versionNo: 2 }), cite(3, { origin: 9, finding: 'PARTIAL' })]);
  expect(passes(newer, basket([refuting(2)]), { 1: 'a', 3: 'a' })).toEqual([]);
  // 다른 주제에서 정한 원천은 이 화면이 모른다. 새로 정하지 않는다고 답한다
  const elsewhere = factsWith([cite(1), cite(2, { origin: 9 })]);
  const kept = basket([refuting(1)], { [uuid(1)]: KEEP });
  expect(passes(elsewhere, kept, { 1: 'a', 2: 'a' })).toEqual([]);
  expect(refusals(elsewhere, { ...kept, origins: { [uuid(1)]: null } }, { 1: 'a', 2: 'a' })).toEqual(['이미 같은 원천']);
  // 정해진 원천이 없으면 서버가 거절한다
  expect(refusals(elsewhere, kept, { 2: 'a' })).toEqual(['빠진 원문']);
  // 이미 아는 원문이 이 화면이 모르는 원문과 같은 원천이면 막지 않고 서버에 맡긴다
  const pointing = basket([entry(0, 1)], { [uuid(1)]: uuid(2), [uuid(2)]: KEEP });
  const hidden = factsWith([cite(1, { origin: 9, finding: 'PARTIAL' }), cite(2)]);
  expect(asks(hidden, pointing)).toBe('1 2?');
  expect(passes(hidden, pointing, { 1: 'a', 2: 'a' })).toEqual([{ sourceVersionId: uuid(1), sameOriginAs: uuid(2) }]);
  expect(refusals(hidden, pointing, { 1: 'a', 2: 'b' })).toEqual(['다른 원천']);
  // 가리킨 원문에 원천이 없으면 따로 된 원자료로 바꿔 저장한다
  const fresh = factsWith([cite(1), cite(2)]);
  expect(refusals(fresh, pointing, {})).toEqual(['정하지 않은 원문']);
  expect(passes(fresh, { ...pointing, origins: { ...pointing.origins, [uuid(2)]: null } }, {})).toHaveLength(2);
});

it('그대로 쓴다는 답은 직접 뒷받침으로 바꾸거나 서버가 물으면 지운다', () => {
  const facts = factsWith([cite(1), cite(2)]);
  const kept = basket([entry(0, 1, values('CONTEXT'))], { [uuid(1)]: KEEP });
  expect(tidy(facts, kept).origins).toEqual({ [uuid(1)]: KEEP });
  const direct = put(kept, entry(0, 1));
  expect(reasons(facts, direct)).toEqual({ 1: '미답' });
  expect(tidy(facts, direct).origins).toEqual({});
  const asked = { ...kept, asked: [uuid(1)] };
  expect(asks(facts, asked)).toBe('1');
  expect(tidy(facts, asked).origins).toEqual({});
});

it('가리킨 원문의 원천을 모르면 이어서 묻고 더 묻지 않는 답은 지운다', () => {
  const facts = factsWith([cite(1), cite(2), cite(3, { origin: 9 })]);
  const pointing = basket([entry(0, 1)], { [uuid(1)]: uuid(2), [uuid(2)]: null });
  expect(questionsOf(facts, pointing)).toMatchObject([{ id: uuid(1), pointed: false }, { id: uuid(2), pointed: true, mayKeep: true }]);
  expect(reasons(facts, pointing)).toEqual({});
  expect(bodyOf(facts, pointing).sources).toEqual([
    { sourceVersionId: uuid(1), sameOriginAs: uuid(2) }, { sourceVersionId: uuid(2), sameOriginAs: null },
  ]);
  const known = tidy(facts, { ...pointing, origins: { [uuid(2)]: null, [uuid(1)]: uuid(3) } });
  expect(asks(facts, known)).toBe('1');
  expect(known.origins).toEqual({ [uuid(1)]: uuid(3) });
});

it('답하지 않은 원천, 연쇄와 순환, 자기 자신을 막는다', () => {
  const facts = factsWith([cite(1), cite(2), cite(3)]);
  const all = [entry(0, 1), entry(0, 2), entry(0, 3)];
  expect(reasons(facts, basket(all, { [uuid(1)]: '', [uuid(2)]: uuid(77), [uuid(3)]: null }))).toEqual({ 1: '미답', 2: '미답' });
  const chain = basket(all, { [uuid(1)]: uuid(2), [uuid(2)]: uuid(3), [uuid(3)]: null });
  expect(reasons(facts, chain)).toEqual({ 1: expect.stringContaining('다른 원문을 가리킵니다') });
  expect(Object.keys(reasons(facts, basket(all, { [uuid(1)]: uuid(2), [uuid(2)]: uuid(1), [uuid(3)]: null })))).toEqual(['1', '2']);
  expect(targetsOf(facts, chain, uuid(1))).toEqual([uuid(3)]);
});

it('이미 정한 원천과 맞지 않는 답을 막고 다른 원천은 고를 것에서 뺀다', () => {
  // 2 와 3 은 같은 원천, 4 는 다른 원천이다
  const facts = factsWith([cite(1), cite(2, { origin: 9, finding: 'PARTIAL' }), cite(3, { origin: 9, finding: 'PARTIAL' }), cite(4, { origin: 8 })]);
  const one = (origin: string | null) => reasons(facts, basket([entry(0, 2)], { [uuid(2)]: origin }));
  expect(one(null)).toEqual({ 2: '이미 s3.example 버전 1 원문과 같은 원자료로 정해져 있습니다. 그 원문을 고르세요.' });
  expect(one(uuid(3))).toEqual({});
  expect(one(uuid(4))).toEqual({ 2: expect.stringContaining('이미 다른 원천') });
  expect(targetsOf(facts, basket([entry(0, 2)]), uuid(2))).toEqual([uuid(1), uuid(3)]);
  // 함께 묻는 다른 원문이 이 원문을 가리키면 따로 된 원자료라고 답해도 맞다
  expect(reasons(facts, basket([entry(0, 2), entry(0, 3)], { [uuid(2)]: null, [uuid(3)]: uuid(2) }))).toEqual({});
});

it('주소가 같은 버전은 한 원천이라 서로 다른 답을 막는다', () => {
  const url = 'https://s1.example/';
  const facts = factsWith([cite(1), cite(2, { url, versionNo: 2 }), cite(3)]);
  const two = [entry(0, 1), entry(0, 2)];
  expect(Object.keys(reasons(facts, basket(two, { [uuid(1)]: null, [uuid(2)]: uuid(3), [uuid(3)]: null })))).toEqual(['1', '2']);
  expect(reasons(facts, basket(two, { [uuid(1)]: null, [uuid(2)]: null }))).toEqual({});
  expect(reasons(facts, basket(two, { [uuid(1)]: null, [uuid(2)]: uuid(1) }))).toEqual({});
  // 앞 버전을 검토했으면 새 버전의 원천도 안다
  const known = factsWith([cite(1, { origin: 9 }), cite(2, { url, versionNo: 2 }), cite(3)]);
  expect(asks(known, basket([entry(0, 2)]))).toBe('2');
  expect(asks(known, basket([entry(0, 3)], { [uuid(3)]: uuid(2) }))).toBe('3');
});

it('같은 위치의 근거는 첫 순번 하나로 보내고 가짜 원문은 다루지 않는다', () => {
  const facts = factsWith([cite(5, { provider: 'FAKE' }), cite(1), cite(1), cite(1, { locator: '둘째' })]);
  expect(facts.spots.size).toBe(2);
  expect([...facts.sources.keys()]).toEqual([uuid(1)]);
  const twice = put(put(basket([]), entry(0, 1)), entry(0, 1, values('PARTIAL')));
  expect(bodyOf(facts, { ...twice, origins: { [uuid(1)]: null } })).toEqual({
    researchRevision: 3,
    sources: [{ sourceVersionId: uuid(1), sameOriginAs: null }],
    reviews: [{ claimId: uuid(100), evidenceIndex: 1, finding: 'PARTIAL', locatorConfirmed: true, rightsConfirmed: true, expiresAt: null }],
  });
});

it('호스트와 버전이 같은 원문은 쓰인 곳으로 구분한다', () => {
  const facts = factsWith([cite(1), cite(2, { url: 'https://s1.example/b?key=1' }), cite(3, { url: 'javascript:1' })]);
  expect([1, 2, 3, 4].map((n) => sourceName(facts, uuid(n)))).toEqual([
    's1.example 버전 1(주장 1 · 근거 1)', 's1.example 버전 1(주장 1 · 근거 2)', '열 수 없는 주소 버전 1', '이 회차에 없는 원문',
  ]);
});

it('반증으로 검토한 근거는 위치를 확인한 다른 결과로만 바꾸고 기한은 지금보다 뒤여야 한다', () => {
  const now = Date.parse('2026-12-01T00:00:00Z');
  const refuted = values('REFUTES');
  const keys = (given: Values, current: Values | null = refuted) => Object.keys(valueProblems(given, current, now));
  expect(keys(values('UNCHECKED'))).toEqual(['finding']);
  expect(keys(values('DIRECT', { locatorConfirmed: false }))).toEqual(['locatorConfirmed']);
  expect(keys(values('CONTEXT'))).toEqual([]);
  expect(keys(values('REFUTES', { locatorConfirmed: false }))).toEqual([]);
  expect(keys(values('UNCHECKED', { locatorConfirmed: false }), values('PARTIAL'))).toEqual([]);
  expect(keys(values('DIRECT', { expiresAt: '2026-12-01T00:00:00Z' }))).toEqual(['expiresAt']);
  expect(keys(values('DIRECT', { expiresAt: '+012026-01-01T00:00:00.000Z' }))).toEqual(['expiresAt']);
  expect(keys(values('DIRECT', { expiresAt: '2026-12-01T00:00:01Z' }))).toEqual([]);
});

it('새 회차에는 주장, 원문, 위치가 모두 같은 근거만 옮기고 원천은 비운다', () => {
  const next = factsOf(revision([
    [cite(4), cite(1), cite(2, { origin: 9, finding: 'REFUTES' }), cite(3, { origin: 7, locator: '다른 위치' }),
      cite(5, { origin: 6, review: { ...values('PARTIAL', { expiresAt: '2027-01-01T00:00:00Z' }), superseded: false, originId: uuid(6) } })],
  ], 4));
  const old = basket([
    entry(0, 1), entry(0, 2), entry(0, 3), entry(1, 4), entry(0, 5, values('PARTIAL', { expiresAt: '2027-01-01T00:00:00.000Z' })),
  ], { [uuid(1)]: null });
  const result = carry(old, next);
  expect(result).toMatchObject({ moved: 2, missing: 2, saved: 1, basket: { base: 4, origins: {}, asked: [] } });
  expect(result.basket.entries.map((item) => reviewChanged(next, item))).toEqual([false, true]);
  expect(bodyOf(next, result.basket).reviews.map(({ evidenceIndex }) => evidenceIndex)).toEqual([1, 2]);
});

it('담은 뒤 반증으로 검토된 근거는 다시 담아야 다른 결과로 바꿀 수 있다', () => {
  const facts = factsWith([cite(1, { origin: 9, finding: 'REFUTES' })]);
  const problems = (given: Values, before: Values | null) => entryProblems(facts, entry(0, 1, given, before), 0);
  expect(problems(values('CONTEXT'), values('PARTIAL'))).toHaveLength(1);
  expect(problems(values('CONTEXT'), values('REFUTES'))).toEqual([]);
  expect(problems(values('REFUTES'), values('PARTIAL'))).toEqual([]);
});

it('저장해 둔 글은 모양이 맞고 회차에 있는 근거일 때만 쓴다', () => {
  const facts = factsWith([cite(1)]);
  const good = basket([entry(0, 1)], { [uuid(1)]: null });
  expect(parseBasket(JSON.stringify(good), facts)).toEqual(good);
  expect(parseBasket(JSON.stringify({ ...good, base: 2, entries: [entry(0, 9)] }), facts)?.base).toBe(2);
  const broken: unknown[] = [
    '', '{', 'null', '[]', { ...good, base: '3' }, { ...good, entries: [] }, { ...good, entries: [entry(0, 9)] }, { ...good, entries: [null] },
    { ...good, origins: [] }, { ...good, origins: { [uuid(1)]: 1 } }, { ...good, asked: null },
    { ...good, entries: [entry(0, 1, values('SURE' as Finding))] }, { ...good, entries: [entry(0, 1, values('DIRECT', { expiresAt: '내일' }))] },
    { ...good, entries: [{ ...entry(0, 1), before: undefined }] },
  ];
  for (const value of broken) expect(parseBasket(typeof value === 'string' ? value : JSON.stringify(value), facts), JSON.stringify(value)).toBeNull();
});

it('거절한 위치와 이유의 ID 를 화면의 번호와 원문 이름으로 바꾼다', () => {
  const facts = factsWith([cite(1)], [cite(2), cite(3)]);
  const body = bodyOf(facts, basket([entry(1, 3)], { [uuid(3)]: uuid(2), [uuid(2)]: null }));
  const read = (path: string, reason = '이유') => readableDetails([{ path, reason }], body, facts)[0];
  expect([
    'topicId', '/researchRevision', '/reviews/0', '/reviews/0/finding', '/reviews/0/expiresAt', '/sources/1/sameOriginAs', '/sources/9/x', '/other',
  ].map((path) => read(path)!.path)).toEqual([
    '주제', '조사 회차', '주장 2 · 근거 2', '주장 2 · 근거 2 · 검토 결과', '주장 2 · 근거 2 · 기한', '원문 s2.example 버전 1 · 원천', '/sources/9/x', '/other',
  ]);
  const asked = [{ path: '/sources', reason: `원천을 적어야 하는 원문이 있습니다: ${uuid(1)}, ${uuid(8)}` }];
  expect(readableDetails(asked, body, facts)).toEqual([
    { path: '원문의 원천', reason: '원천을 적어야 하는 원문이 있습니다: s1.example 버전 1, 이 회차에 없는 원문' },
  ]);
  expect(askedBy(asked, facts)).toEqual([uuid(1)]);
});
