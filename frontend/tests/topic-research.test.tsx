import { act, screen, waitFor, within } from '@testing-library/react';
import { beforeEach, expect, it, vi } from 'vitest';
import type { Claim, Evidence, Research, ResearchRevision } from '@/api/research';
import { ResearchView } from '@/topics/research-view';
import { CONTENT_ID, content, TOPIC_ID } from './content-helpers';
import { CHANNEL_ID, failure, renderApp, reply, session, stubApi } from './helpers';

let params: Record<string, string>;
const listeners = new Set<() => void>();
vi.mock('next/navigation', async () => {
  const { useSyncExternalStore } = await import('react');
  const watch = (listener: () => void) => {
    listeners.add(listener);
    return () => listeners.delete(listener);
  };
  return { usePathname: () => '/topics/research', useRouter: () => ({ push: () => {} }), useSearchParams: () => new URLSearchParams(useSyncExternalStore(watch, () => params)) };
});
const go = (next: Record<string, string>) => act(() => {
  params = next;
  listeners.forEach(listener => listener());
});
beforeEach(() => { params = { id: TOPIC_ID }; });

const PATH = `GET /api/v1/topics/${TOPIC_ID}/research`;
const CONTENT = `GET /api/v1/contents/${CONTENT_ID}`;
const CANDIDATE_ID = '356df6d2-7670-40ec-a00e-0756c7b252ba';
const OTHER = '11111111-2222-4333-8444-555555555555';
const uuid = (n: number) => `00000000-0000-4000-8000-${String(n).padStart(12, '0')}`;
const CHECKED = '2026-12-01T00:00:00Z';

type Review = NonNullable<Evidence['review']>;
const reviewed = (values: Partial<Review> = {}): Review => ({
  finding: 'AUTHORITATIVE', locatorConfirmed: true, rightsConfirmed: true, superseded: false, originId: OTHER, expiresAt: null, ...values,
});
const evidence = (values: Partial<Evidence> = {}): Evidence => ({
  sourceVersionId: OTHER, locator: '첫 문단\n둘째 줄', relation: 'SUPPORTS', url: 'https://source.example/a?token=1',
  provider: 'HTTP', versionNo: 2, fetchedAt: '2026-11-01T00:00:00Z', review: reviewed(), ...values,
});
const claim = (n: number, values: Partial<Claim> = {}): Claim => ({
  claimId: uuid(n), version: 1, statement: `주장 글 ${n}`, scope: '1443년 조선', type: 'FACT',
  verificationStatus: 'SUPPORTED', evidence: [evidence()], ...values,
});
const research = (values: Partial<ResearchRevision> = {}, latest?: number): Research => ({
  topicId: TOPIC_ID,
  latestRevision: latest ?? values.researchRevision ?? 1,
  research: { researchRevision: 1, checkedAt: CHECKED, claims: [claim(1)], omittedRefutationCount: 0, omittedRefutations: [], ...values },
});

function open(body?: unknown) {
  const api = stubApi({
    'GET /api/v1/auth/session': () => reply(200, session()),
    ...(body !== undefined && { [PATH]: () => reply(200, body) }),
  });
  return { ...api, ...renderApp(<ResearchView />) };
}
const itemOf = async (no: number) => (await screen.findByRole('heading', { name: new RegExp(`^주장 ${no} `) })).closest('li')!;
const region = (name: string) => screen.getByRole('region', { name });

it('일곱 상태를 이름과 설명으로 구분하고 뒷받침되지 않은 주장으로 가는 버튼을 준다', async () => {
  const cases: [Claim['verificationStatus'], Evidence[]][] = [
    ['SUPPORTED', [evidence()]],
    ['PARTIAL', [evidence({ review: reviewed({ finding: 'PARTIAL' }) })]],
    ['UNVERIFIED', [evidence({ review: reviewed({ finding: 'UNCHECKED' }) })]],
    ['CONTRADICTED', [evidence({ review: reviewed({ finding: 'REFUTES' }) })]],
    ['INSUFFICIENT', []],
    ['STALE', [evidence({ review: reviewed({ superseded: true }) })]],
    ['UNAVAILABLE', [evidence({ review: null })]],
  ];
  open(research({ claims: cases.map(([verificationStatus, items], i) => claim(i + 1, { verificationStatus, evidence: items })) }));
  const names = ['뒷받침됨', '일부만 뒷받침됨', '확인 전', '반박됨', '근거 부족', '오래된 근거', '원문 대조 전'];
  await screen.findByRole('heading', { name: '주장 1 뒷받침됨' });
  names.forEach((name, i) => expect(screen.getByRole('heading', { name: `주장 ${i + 1} ${name}` })).toBeTruthy());
  const summary = region('상태별 주장 수');
  expect(within(summary).getAllByRole('button').map(b => b.textContent)).toEqual(['주장 4', '주장 5', '주장 6', '주장 7', '주장 3', '주장 2']);
  expect(within(await itemOf(5)).getByText('연결된 근거가 없습니다.')).toBeTruthy();
  expect(screen.getByText(/승인한 것이 아닙니다/)).toBeTruthy();
  expect(screen.queryByRole('region', { name: '빠진 반박' })).toBeNull();
});

it('지지로 제출된 반증도 먼저 펼쳐 보이고 제출과 검토를 둘 다 적는다', async () => {
  const supports = Array.from({ length: 5 }, (_, i) => evidence({ locator: `지지 위치 ${i}`, ...(i === 4 && { review: null }) }));
  open(research({ claims: [claim(1, { verificationStatus: 'CONTRADICTED', evidence: [
    ...supports, evidence({ locator: '반증 위치', review: reviewed({ finding: 'REFUTES' }) }),
  ] })] }));
  const item = await itemOf(1);
  const refuting = within(item).getByText('반증 위치').closest('li')!;
  expect(item.querySelector('ul > li')).toBe(refuting);
  expect(refuting.closest('details')).toBeNull();
  within(refuting).getByText('반박 근거');
  within(refuting).getByText('제출한 관계: 지지');
  within(refuting).getByText('검토 결과: 반증');
  within(refuting).getByText('제출과 검토가 다름');
  expect(item.querySelector('summary')!.textContent).toBe('근거 2건 더 보기 · 지지 2 · 검토 전 1');
});

it('접은 요약에 끝나지 않은 검토, 다른 관계, 일부만 뒷받침, 시험 자료가 드러난다', async () => {
  open(research({ claims: [claim(1, { verificationStatus: 'UNAVAILABLE', evidence: [
    evidence(), evidence(), evidence(),
    evidence({ locator: '못 마친 것', review: reviewed({ finding: 'UNCHECKED', locatorConfirmed: false, rightsConfirmed: false }) }),
    evidence({ relation: 'CONTEXT', review: reviewed({ finding: 'DIRECT' }) }),
    evidence({ review: reviewed({ finding: 'PARTIAL' }) }),
    evidence({ provider: 'FAKE', review: null }),
  ] })] }));
  const item = await itemOf(1);
  expect(item.querySelector('summary')!.textContent).toBe('근거 4건 더 보기 · 지지 3 · 검토를 마치지 않음 1 · 위치 확인 안 됨 1 · ' +
    '이용 권리 확인 안 됨 1 · 배경 1 · 제출과 검토가 다름 1 · 일부만 뒷받침 1 · 시험 자료라 근거가 될 수 없음 1');
  const unfinished = within(within(item).getByText('못 마친 것').closest('li')!);
  expect(unfinished.queryByText('기한 없음')).toBeNull();
  expect(unfinished.queryByText(/^검토 결과/)).toBeNull();
});

it('원자료나 주소가 같은 직접 근거는 하나로 센다고 알리고 ID 는 보이지 않는다', async () => {
  const direct = (originId: string, url: string) => evidence({ url, review: reviewed({ finding: 'DIRECT', originId }) });
  open(research({ claims: [
    claim(1, { verificationStatus: 'INSUFFICIENT', evidence: [direct(uuid(1), 'https://a.example/'), direct(uuid(1), 'https://b.example/')] }),
    claim(2, { verificationStatus: 'INSUFFICIENT', evidence: [direct(uuid(1), 'https://a.example/'), direct(uuid(2), 'https://a.example/')] }),
    claim(3, { evidence: [direct(uuid(1), 'https://a.example/'), direct(uuid(2), 'https://b.example/')] }),
    claim(4, { evidence: [evidence(), evidence(), evidence(), direct(uuid(1), 'https://a.example/'), direct(uuid(1), 'https://b.example/')] }),
  ] }));
  expect(within(await itemOf(1)).getAllByText('같은 원자료, 하나로 셈')).toHaveLength(2);
  expect(within(await itemOf(2)).getAllByText('같은 주소, 하나로 셈')).toHaveLength(2);
  expect((await itemOf(3)).textContent).not.toContain('하나로 셈');
  expect((await itemOf(4)).querySelector('summary')!.textContent).toBe('근거 2건 더 보기 · 지지 2 · 같은 원자료, 하나로 셈 2');
  expect(document.body.textContent).not.toContain(uuid(1));
});

it('위치를 확인하고 다르게 검토한 반박은 풀린 것으로 앞에 두되 반박으로 세지 않는다', async () => {
  const refuting = (values: Partial<Review>) => evidence({ relation: 'REFUTES', review: reviewed(values) });
  open(research({ claims: [
    claim(1, { verificationStatus: 'UNVERIFIED', evidence: [evidence(), refuting({ finding: 'CONTEXT' })] }),
    claim(2, { verificationStatus: 'UNAVAILABLE', evidence: [refuting({ finding: 'CONTEXT', locatorConfirmed: false })] }),
    claim(3, { verificationStatus: 'UNVERIFIED', evidence: [refuting({ finding: 'UNCHECKED' })] }),
  ] }));
  const item = await itemOf(1);
  expect(item.querySelector('ul > li')!.textContent).toContain('반박으로 제출됨, 검토 결과 다름');
  expect(within(item).queryByText(/^반박 근거/)).toBeNull();
  expect(within(item).queryByText('제출과 검토가 다름')).toBeNull();
  const row = within(region('상태별 주장 수')).getByText('반박 근거가 있는 다른 주장').closest('li')!;
  expect(within(row).getAllByRole('button').map(b => b.textContent)).toEqual(['주장 2', '주장 3']);
});

it('반박으로 제출하고 검토하지 않은 근거는 대조 전 상태여도 요약에 드러난다', async () => {
  open(research({ claims: [claim(1), claim(2, { verificationStatus: 'UNAVAILABLE', evidence: [evidence({ relation: 'REFUTES', review: null })] })] }));
  const item = await itemOf(2);
  within(item).getByText('검토 전');
  expect(within(item).queryByText(/^검토 결과:/)).toBeNull();
  const summary = region('상태별 주장 수');
  within(summary).getByText('반박 근거가 있는 다른 주장');
  expect(within(summary).getAllByRole('button', { name: '주장 2' })).toHaveLength(2);
});

it('교체, 기한, 위치와 권리 확인을 근거마다 표시하고 기한은 계산한 시각과 견준다', async () => {
  open(research({ claims: [claim(1, { verificationStatus: 'UNAVAILABLE', evidence: [
    evidence({ locator: '교체', review: reviewed({ superseded: true, locatorConfirmed: false, rightsConfirmed: false }) }),
    evidence({ locator: '같은 시각', review: reviewed({ expiresAt: CHECKED }) }),
    evidence({ locator: '아직', review: reviewed({ expiresAt: '2026-12-01T00:00:01Z' }) }),
  ] })] }));
  await itemOf(1);
  const at = (text: string) => within(screen.getByText(text).closest('li')!);
  ['원문이 교체됨', '위치 확인 안 됨', '이용 권리 확인 안 됨', '기한 없음', '원문 버전 2'].forEach(text => at('교체').getByText(text));
  at('같은 시각').getByText('기한 지남');
  at('같은 시각').getByText('위치 확인됨');
  expect(at('아직').queryByText('기한 지남')).toBeNull();
  at('아직').getByText(/^기한/);
});

it('빠진 반박은 확인 여부, 잘린 개수, 마지막 회차 링크와 함께 보인다', async () => {
  params.content = CONTENT_ID;
  const omitted = { version: 1, scope: '전체', refutingEvidenceCount: 2 };
  const { routes } = open(research({ researchRevision: 5, omittedRefutationCount: 201, omittedRefutations: [
    { ...omitted, claimId: uuid(8), researchRevision: 3, statement: '확인된 것', confirmed: true },
    { ...omitted, claimId: uuid(9), researchRevision: 4, statement: '제출된 것', confirmed: false },
  ] }));
  routes[CONTENT] = () => reply(200, content('제목'));
  await screen.findByText('조사 회차 5');
  const box = within(region('빠진 반박'));
  box.getByRole('heading', { name: '반박이 풀리지 않은 채 빠진 주장 201개' });
  box.getByText('201개 중 2개만 보입니다.');
  within(box.getByText('확인된 것').closest('li')!).getByText('사람이 반증으로 확인함');
  within(box.getByText('제출된 것').closest('li')!).getByText('반박으로 제출됨, 확인 전');
  expect(box.getByRole('link', { name: '마지막으로 있던 회차 3 보기' }).getAttribute('href'))
    .toBe(`/topics/research?id=${TOPIC_ID}&revision=3&content=${CONTENT_ID}`);
});

it('빠진 주장은 확인된 것을 모두 펼치고 확인 전인 것은 다섯 개 뒤를 접는다', async () => {
  const items = Array.from({ length: 13 }, (_, i) => ({
    claimId: uuid(i + 1), version: 1, researchRevision: 1, scope: '전체', refutingEvidenceCount: 1, statement: `빠진 글 ${i + 1}.`, confirmed: i < 6,
  }));
  open(research({ researchRevision: 2, omittedRefutationCount: 13, omittedRefutations: items }));
  const folded = (await screen.findByText('확인 전인 주장 2개 더 보기')).closest('details')!;
  expect(items.filter(({ statement }) => folded.contains(screen.getByText(statement))).map(i => i.statement)).toEqual(['빠진 글 12.', '빠진 글 13.']);
});

it('조사한 적이 없는 주제를 빈 결과와 구분한다', async () => {
  open({ topicId: TOPIC_ID, latestRevision: null, research: null });
  await screen.findByText('아직 이 주제를 조사한 적이 없습니다.');
  expect(screen.queryByRole('region')).toBeNull();
});

it('없는 회차는 최근 회차로 안내하고 볼 수 없는 주제와 구별한다', async () => {
  params.revision = '9';
  const { routes, client } = open(research({ researchRevision: 2 }));
  routes[`${PATH}?researchRevision=9`] = () => failure(404, 'RESOURCE_NOT_FOUND');
  expect((await screen.findByText(/없는 회차입니다/)).textContent).toBe('조사 회차 9번은 없는 회차입니다.');
  expect(screen.getByRole('link', { name: '최근 회차 2 보기' }).getAttribute('href')).toBe(`/topics/research?id=${TOPIC_ID}`);
  expect(screen.queryByText('주장 글 1')).toBeNull();
  routes[PATH] = () => failure(404, 'RESOURCE_NOT_FOUND');
  await act(() => client.refetchQueries({ queryKey: ['topic-research', 'user-1', TOPIC_ID, null] }));
  await screen.findByText('찾을 수 없습니다');
  expect(screen.queryByText(/없는 회차입니다/)).toBeNull();
});

it.each([null, '1'])('내용을 본 뒤 다시 읽어 404 면 내용과 제목을 숨긴다 (회차 %s)', async (revision) => {
  params = { id: TOPIC_ID, content: CONTENT_ID, ...(revision && { revision }) };
  const { routes, user } = open(research());
  routes[`${PATH}?researchRevision=1`] = () => reply(200, research());
  routes[CONTENT] = () => reply(200, content('한글의 역사'));
  await screen.findByText('주장 글 1');
  await screen.findByText('한글의 역사');
  routes[PATH] = routes[`${PATH}?researchRevision=1`] = () => failure(404, 'RESOURCE_NOT_FOUND');
  await user.click(screen.getByRole('button', { name: '상태 다시 확인' }));
  await screen.findByText('찾을 수 없습니다');
  expect(screen.queryByText('주장 글 1')).toBeNull();
  expect(screen.queryByText('한글의 역사')).toBeNull();
  screen.getByRole('link', { name: '채널 목록' });
});

it('조사 결과를 읽기 전에는 제목과 돌아갈 길을 보이지 않는다', async () => {
  params.content = CONTENT_ID;
  let answer: (response: Response) => void = () => {};
  const { routes, callsTo } = open();
  routes[PATH] = () => new Promise(resolve => { answer = resolve; });
  routes[CONTENT] = () => reply(200, content('한글의 역사'));
  await waitFor(() => expect(callsTo(CONTENT)).toHaveLength(1));
  await act(async () => {});
  expect(screen.queryByText('한글의 역사')).toBeNull();
  screen.getByRole('link', { name: '채널 목록' });
  await act(async () => answer(reply(200, research())));
  await screen.findByText('한글의 역사');
});

it('회차를 옮기면 늦은 응답을 기다리는 동안 앞 회차를 지우고 새 회차 제목으로 초점을 옮긴다', async () => {
  let answer: (response: Response) => void = () => {};
  const { routes } = open(research({ researchRevision: 2, claims: [claim(1, { statement: '둘째 회차 글' })] }));
  routes[`${PATH}?researchRevision=1`] = () => new Promise(resolve => { answer = resolve; });
  await screen.findByText('둘째 회차 글');
  expect(document.activeElement).toBe(document.body);
  screen.getByRole('link', { name: '이전 회차 1' }).focus();
  go({ id: TOPIC_ID, revision: '1' });
  expect(screen.queryByText('둘째 회차 글')).toBeNull();
  screen.getByText('조사 결과를 불러오는 중입니다');
  await act(async () => answer(reply(200, research({ claims: [claim(1, { statement: '첫 회차 글' })] }, 2))));
  await screen.findByText('첫 회차 글');
  expect(document.activeElement).toBe(screen.getByRole('heading', { name: '조사 회차 1' }));
});

it('상태를 다시 확인하는 동안 초점을 지키고 새 계산 시각을 알린다', async () => {
  let answer: (response: Response) => void = () => {};
  const { routes, user, callsTo } = open(research());
  await screen.findByText('주장 글 1');
  const checked = () => screen.getByText(/^검증 상태를 계산한 시각/).textContent;
  const before = checked();
  routes[PATH] = () => new Promise(resolve => { answer = resolve; });
  const refresh = screen.getByRole('button', { name: '상태 다시 확인' });
  await user.click(refresh);
  await user.click(refresh);
  expect(refresh.getAttribute('aria-disabled')).toBe('true');
  expect(document.activeElement).toBe(refresh);
  expect(callsTo(PATH)).toHaveLength(2);
  await act(async () => answer(reply(200, research({ checkedAt: '2026-12-01T00:00:07Z' }))));
  await waitFor(() => expect(checked()).not.toBe(before));
  expect(document.activeElement).toBe(refresh);
});

it('접근이 거부되면 이미 읽은 내용과 제목을 숨기고, 일시 오류는 내용을 두고 다시 시도한다', async () => {
  params.content = CONTENT_ID;
  const { routes, user } = open(research());
  routes[CONTENT] = () => reply(200, content('한글의 역사'));
  await screen.findByText('한글의 역사');
  await screen.findByText('주장 글 1');
  routes[PATH] = () => failure(429, 'TOO_MANY_ATTEMPTS');
  await user.click(screen.getByRole('button', { name: '상태 다시 확인' }));
  await screen.findByRole('alert');
  expect(screen.getByText('주장 글 1')).toBeTruthy();
  routes[PATH] = () => failure(403, 'CHANNEL_ACCESS_DENIED');
  await user.click(screen.getByRole('button', { name: '다시 시도' }));
  await screen.findByText('권한이 없습니다');
  expect(screen.queryByText('주장 글 1')).toBeNull();
  expect(screen.queryByText('한글의 역사')).toBeNull();
  expect(screen.queryByRole('button', { name: '다시 시도' })).toBeNull();
});

it('외부 문자열은 글자로만 그리고 위험한 주소와 시험 자료는 링크로 만들지 않는다', async () => {
  const html = '<script>alert(1)</script><img src=x onerror=alert(1)>';
  open(research({
    claims: [claim(1, { statement: html, scope: html, verificationStatus: 'UNAVAILABLE', evidence: [
      evidence({ locator: `${html}1`, review: null, url: 'javascript:alert(1)' }),
      evidence({ locator: `${html}2`, review: null, url: 'https://bank.example@evil.example/' }),
      evidence({ locator: `${html}3`, review: null, provider: 'FAKE' }),
      evidence({ locator: '[글](https://evil.example)' }),
    ] })],
    omittedRefutationCount: 1,
    omittedRefutations: [{ researchRevision: 1, claimId: uuid(7), version: 1, statement: html, scope: html, refutingEvidenceCount: 1, confirmed: true }],
  }));
  const item = await itemOf(1);
  expect(document.querySelector('script, img, iframe')).toBeNull();
  expect(within(item).getAllByText('열 수 없는 주소')).toHaveLength(2);
  within(screen.getByText(`${html}3`).closest('li')!).getByText('시험 자료라 근거가 될 수 없음');
  const links = within(item).getAllByRole('link');
  expect(links.map(link => [link.textContent, link.getAttribute('href'), link.getAttribute('target'), link.getAttribute('rel')]))
    .toEqual([['source.example ↗', 'https://source.example/a?token=1', '_blank', 'noopener noreferrer']]);
});

it('20개가 넘으면 쪽을 나누고 뒤쪽에 있는 반박으로 바로 간다', async () => {
  const { user } = open(research({ claims: Array.from({ length: 45 }, (_, i) =>
    claim(i + 1, i === 43 ? { verificationStatus: 'CONTRADICTED', evidence: [evidence({ review: reviewed({ finding: 'REFUTES' }) })] } : {})) }));
  await screen.findByText('주장 글 1');
  expect(screen.queryByText('주장 글 44')).toBeNull();
  await user.click(screen.getByRole('button', { name: '주장 44' }));
  screen.getByText('주장 글 44');
  expect(document.activeElement).toBe(screen.getByRole('heading', { name: '주장 44 반박됨' }));
  screen.getByText('3 / 3쪽');
  await user.click(screen.getByRole('button', { name: '이전 주장' }));
  screen.getByText('21~40번을 보고 있습니다.');
  expect(document.activeElement).toBe(screen.getByRole('heading', { name: /^주장 21 / }));
});

it.each([
  ['주제', { ...research(), topicId: OTHER }],
  ['최근 회차', research({ researchRevision: 1 }, 2)],
  ['회차', research({ researchRevision: 1 }, 2), '2'],
])('응답의 %s가 요청과 다르면 내용을 보이지 않는다', async (_, body, revision?: string) => {
  if (revision) params.revision = revision;
  const { routes } = open(body);
  routes[`${PATH}?researchRevision=2`] = () => reply(200, body);
  await screen.findByText(/요청한 주제나 회차의 조사 결과가 아니라서/);
  expect(screen.queryByText('주장 글 1')).toBeNull();
});

it('앞선 회차는 최근이 아니라고 알리고 이웃 회차로 가는 주소를 준다', async () => {
  params.revision = '2';
  const { routes } = open();
  routes[`${PATH}?researchRevision=2`] = () => reply(200, research({ researchRevision: 2 }, 3));
  await screen.findByText(/최근 회차는 3번입니다/);
  expect(screen.queryByText('최근')).toBeNull();
  const href = (name: string) => screen.getByRole('link', { name }).getAttribute('href');
  expect(href('이전 회차 1')).toBe(`/topics/research?id=${TOPIC_ID}&revision=1`);
  expect(href('다음 회차 3')).toBe(`/topics/research?id=${TOPIC_ID}&revision=3`);
  expect(href('최근 회차 보기')).toBe(`/topics/research?id=${TOPIC_ID}`);
});

it('주소에 적힌 콘텐츠와 후보는 이 주제의 것일 때만 제목과 돌아갈 길로 쓴다', async () => {
  params = { id: TOPIC_ID, content: CONTENT_ID, candidate: CANDIDATE_ID };
  const { routes, callsTo } = open(research());
  routes[CONTENT] = () => reply(200, content('다른 주제의 제목', { topic: { topicId: OTHER, title: '다른 주제의 제목' } }));
  const detail = `GET /api/v1/topic-candidates/${CANDIDATE_ID}`;
  routes[detail] = () => reply(200, {
    candidate: { candidateId: CANDIDATE_ID, channelId: CHANNEL_ID, topicId: TOPIC_ID, question: '한글은 누가 만들었나' }, signals: [],
  });
  await screen.findByText('한글은 누가 만들었나');
  await waitFor(() => expect(callsTo(CONTENT)).toHaveLength(1));
  expect(screen.getByRole('link', { name: '아이디어로 돌아가기' }).getAttribute('href')).toBe(`/ideas?id=${CHANNEL_ID}`);
  expect(screen.queryByText('다른 주제의 제목')).toBeNull();
  expect(screen.queryByRole('link', { name: '콘텐츠로 돌아가기' })).toBeNull();
});

it.each([[{ id: 'x' }], [{ id: TOPIC_ID, revision: '0' }], [{ id: TOPIC_ID, revision: '1e3' }], [{ id: TOPIC_ID, revision: '2147483648' }], [{ id: TOPIC_ID, revision: '' }]])(
  '잘못된 주소 %j 는 요청하지 않고 안내한다', async (address) => {
    params = address;
    const { callsTo } = open(research());
    await screen.findByText(/주소를 확인하세요/);
    expect(callsTo(PATH)).toHaveLength(0);
  });
