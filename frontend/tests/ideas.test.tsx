import { act, screen, waitFor, within } from '@testing-library/react';
import { expect, it, vi } from 'vitest';
import { IdeaWorkspace } from '@/components/idea-workspace';
import { CHANNEL_ID, channel, failure, networkError, renderApp, reply, session, stubApi } from './helpers';

const push = vi.fn();
vi.mock('next/navigation', () => ({
  usePathname: () => '/ideas',
  useSearchParams: () => new URLSearchParams({ id: CHANNEL_ID }),
  useRouter: () => ({ push }),
}));

const id = '356df6d2-7670-40ec-a00e-0756c7b252ba';
const list = `/api/v1/channels/${CHANNEL_ID}/topic-candidates`;
const detail = '/api/v1/topic-candidates/' + id;
const candidate = {
  channelId: CHANNEL_ID, candidateId: id, question: '밤하늘의 별', memo: '기존 설명', status: 'OPEN', topicId: null,
  score: { knownMaximum: 25, points: 0, components: [
    { item: 'INTEREST', points: 0, maximum: 25, reason: '직접 평가' },
    { item: 'VISUAL_POTENTIAL', points: null, maximum: 15, reason: '평가 전' },
  ] },
};
function setup() {
  const api = stubApi({
    'GET /api/v1/auth/session': () => reply(200, session()),
    'GET /api/v1/channels': () => reply(200, { items: [{ ...channel('stars'), channelId: CHANNEL_ID }], nextCursor: null }),
    ['GET ' + list]: () => reply(200, { items: [candidate], nextCursor: null }),
    ['GET ' + detail]: () => reply(200, { candidate, signals: [] }),
  });
  return { ...api, ...renderApp(<IdeaWorkspace />) };
}

it('응답 유실 뒤 같은 키로 다시 저장하고 기존 메모에 묶이면 새 설명을 보존한다', async () => {
  const { user, routes, callsTo } = setup();
  const path = 'POST ' + list;
  routes[path] = networkError;
  const note = await screen.findByLabelText('아이디어 메모');
  await user.type(note, '밤하늘의 별{Enter}새 설명');
  const save = screen.getByRole('button', { name: '후보로 저장' });
  await user.click(save);
  await screen.findByRole('alert');
  routes[path] = () => reply(200, { merged: true, candidate });
  await user.click(save);
  await screen.findByText(/새 설명은 저장되지 않았습니다/);
  expect((note as HTMLTextAreaElement).value).toBe('밤하늘의 별\n새 설명');
  const keys = callsTo(path).map(call => new Headers(call.init.headers).get('Idempotency-Key'));
  expect(keys).toHaveLength(2);
  expect(keys[0]).toBeTruthy();
  expect(keys[1]).toBe(keys[0]);
});

it('실제 0점과 미확인을 구별하고 외부 HTML과 잘못된 주소는 실행하지 않는다', async () => {
  const { user, routes } = setup();
  const title = '<script>alert(1)</script>';
  routes['GET ' + detail] = () => reply(200, {
    candidate, signals: [{ signalId: id, title, kind: 'CSV', link: 'javascript:alert(1)', observedAt: '2026-12-26' }],
  });
  await user.click(await screen.findByRole('button', { name: /밤하늘의 별/ }));
  await screen.findByText(title);
  const review = screen.getByRole('region', { name: '후보 상세' });
  expect(within(review).getByText('0 / 25점')).toBeTruthy();
  expect(within(review).getByText('미확인')).toBeTruthy();
  expect(review.querySelector('script, a')).toBeNull();
});

it('주제가 만들어진 후보에서만 근거 확인으로 간다', async () => {
  const { user, routes } = setup();
  await user.click(await screen.findByRole('button', { name: /밤하늘의 별/ }));
  await screen.findByRole('button', { name: '선택' });
  expect(screen.queryByRole('link', { name: '근거 확인' })).toBeNull();
  routes[`POST ${detail}/select`] = () => reply(200, { ...candidate, status: 'SELECTED', topicId: CHANNEL_ID });
  routes['GET ' + detail] = () => reply(200, { candidate: { ...candidate, status: 'SELECTED', topicId: CHANNEL_ID }, signals: [] });
  await user.click(screen.getByRole('button', { name: '선택' }));
  expect((await screen.findByRole('link', { name: '근거 확인' })).getAttribute('href'))
    .toBe(`/topics/research?id=${CHANNEL_ID}&candidate=${id}`);
});

it('다른 채널 후보와 상세 응답은 표시하지 않고 변경도 허용하지 않는다', async () => {
  const { user, routes } = setup();
  const foreign = { ...candidate, channelId: id, question: '다른 채널의 글' };
  routes['GET ' + list] = () => reply(200, { items: [candidate, foreign], nextCursor: null });
  routes['GET ' + detail] = () => reply(200, { candidate: foreign, signals: [] });
  await user.click(await screen.findByRole('button', { name: /밤하늘의 별/ }));
  await screen.findByText('이 채널의 후보를 확인할 수 없습니다.');
  expect(screen.queryByText(foreign.question)).toBeNull();
  expect(screen.queryByRole('button', { name: '선택' })).toBeNull();
});

it('다른 채널의 대화에 메모를 쓰지 않는다', async () => {
  const { user, routes } = setup();
  routes[`POST /api/v1/channels/${CHANNEL_ID}/conversations`] = () => reply(201, {
    conversationId: id, channelId: id, createdBy: session().user.userId, contentId: null,
  });
  await user.type(await screen.findByLabelText('아이디어 메모'), '비공개');
  await user.click(screen.getByRole('button', { name: 'GPT 초안 열기' }));
  await screen.findByText(/이 채널의 응답을 확인할 수 없습니다/);
  expect(push).not.toHaveBeenCalled();
});

it('확인 중에 주제가 만들어지면 제외를 중단한다', async () => {
  const { user, routes, callsTo } = setup();
  const path = 'POST ' + detail + '/reject';
  routes[path] = () => failure(409, 'TOPIC_CANDIDATE_STATE_CONFLICT');
  await user.click(await screen.findByRole('button', { name: /밤하늘의 별/ }));
  await user.click(await screen.findByRole('button', { name: '제외' }));
  expect(callsTo(path)).toHaveLength(0);
  routes['GET ' + detail] = () => reply(200, { candidate: { ...candidate, status: 'SELECTED', topicId: id }, signals: [] });
  await user.click(screen.getByRole('button', { name: '제외 확정' }));
  await screen.findByText(/후보 상태가 바뀌어/);
  expect(callsTo(path)).toHaveLength(0);
});

it('제외 요청과 상태 변경이 겹치면 충돌을 표시하고 다시 읽는다', async () => {
  const { user, routes, callsTo } = setup();
  const path = 'POST ' + detail + '/reject';
  routes[path] = () => {
    routes['GET ' + detail] = () => reply(200, { candidate: { ...candidate, status: 'REJECTED' }, signals: [] });
    return failure(409, 'TOPIC_CANDIDATE_STATE_CONFLICT');
  };
  await user.click(await screen.findByRole('button', { name: /밤하늘의 별/ }));
  await user.click(await screen.findByRole('button', { name: '제외' }));
  await user.click(screen.getByRole('button', { name: '제외 확정' }));
  await screen.findByRole('button', { name: '보류로 복원' });
  await screen.findByText('소재 상태가 맞지 않습니다');
  expect(callsTo(path)).toHaveLength(1);
});

const sources = list.replace('topic-candidates', 'topic-sources');
it('현재 채널의 유효한 출처만 보이고 보관 확인 뒤 CSRF만 붙인다', async () => {
  const { user, routes, callsTo } = setup();
  const source = { name: '별 소식', channelId: CHANNEL_ID, sourceId: id, url: 'https://example.org/rss', archivedAt: null };
  routes['GET ' + sources] = () => reply(200, { items: [
    source, { ...source, channelId: id, name: '타 채널' }, { ...source, sourceId: '../', name: '잘못된 ID' },
  ] });
  const path = 'PUT /api/v1/topic-sources/' + id + '/archive';
  routes[path] = () => failure(403, 'CHANNEL_ACCESS_DENIED');
  await user.click(await screen.findByText('RSS 출처'));
  await screen.findByText(source.name);
  expect(screen.queryByText('타 채널')).toBeNull();
  expect(screen.queryByText('잘못된 ID')).toBeNull();
  const confirm = vi.spyOn(window, 'confirm').mockReturnValueOnce(false).mockReturnValueOnce(true);
  const archive = screen.getByText('출처 보관');
  await user.click(archive);
  expect(callsTo(path)).toHaveLength(0);
  await user.click(archive);
  confirm.mockRestore();
  await screen.findByText('권한이 없습니다');
  const { init } = callsTo(path)[0];
  expect(init.body).toBeUndefined();
  expect(new Headers(init.headers).get('X-CSRF-Token')).toBe('csrf-1');
  expect(new Headers(init.headers).has('Idempotency-Key')).toBe(false);
});

it('CSV 오류는 원문을 유지하고 같은 요청만 같은 키로 재시도한다', async () => {
  const { user, routes, callsTo } = setup();
  const path = 'POST ' + list + '/import';
  routes[path] = networkError;
  await user.click(await screen.findByText('CSV 가져오기'));
  const csv = screen.getByLabelText('CSV 내용');
  const submit = screen.getByText('후보 가져오기');
  await user.click(csv);
  await user.paste('question,memo,link\n"별, 달",,');
  await user.click(submit);
  await screen.findByRole('alert');
  routes[path] = () => failure(422, 'UNPROCESSABLE_REQUEST');
  await user.click(submit);
  await screen.findByText('쓸 수 없는 값이 있습니다');
  expect((csv as HTMLTextAreaElement).value).toBe('question,memo,link\n"별, 달",,');
  await user.type(csv, 'https://example.org');
  routes[path] = () => reply(200, { created: 0, merged: 1 });
  await user.click(submit);
  await screen.findByText('새 후보 0건 · 기존 후보에 묶음 1건');
  const keys = callsTo(path).map(call => new Headers(call.init.headers).get('Idempotency-Key'));
  expect(keys[0]).toBeTruthy();
  expect(keys[0]).toBe(keys[1]);
  expect(keys[2]).not.toBe(keys[1]);
  expect(callsTo('GET ' + list)).toHaveLength(2);
});

it('CSV는 한글과 JSON 이스케이프를 포함한 바이트 크기를 제한한다', async () => {
  const { user } = setup();
  await user.click(await screen.findByText('CSV 가져오기'));
  await user.click(screen.getByLabelText('CSV 내용'));
  await user.paste('별"'.repeat(14000));
  await screen.findByRole('alert');
  expect((screen.getByText('후보 가져오기') as HTMLButtonElement).disabled).toBe(true);
});

it('HTTPS가 아니거나 계정 정보 또는 포트가 있는 주소는 등록하지 않는다', async () => {
  const { user, routes } = setup();
  routes['GET ' + sources] = () => reply(200, { items: [] });
  await user.click(await screen.findByText('RSS 출처'));
  await user.type(screen.getByLabelText('출처 이름'), '과학');
  const url = screen.getByLabelText('피드 주소');
  const submit = screen.getByText('출처 등록') as HTMLButtonElement;
  for (const address of ['http://example.org', 'https://user@example.org', 'https://example.org:443']) {
    await user.clear(url);
    await user.click(url);
    await user.paste(address);
    expect(submit.disabled).toBe(true);
  }
  await user.clear(url);
  await user.paste('https://example.org/feed');
  expect(submit.disabled).toBe(false);
});

const otherId = '17565fc9-bc73-48bd-940b-3ad571fd5d50';
const jobId = 'cce24d2a-b871-4262-9532-c3f035ac133d';
const topic = `/api/v1/topics/${id}`;
const runs = `GET ${topic}/research-runs`;
const start = `POST ${topic}/research-jobs`;
const accepted = (jobId: string) => reply(202, { jobId, status: 'READY', statusUrl: '/api/v1/jobs/' + jobId });
const selected = { ...candidate, status: 'SELECTED', topicId: id };
const running = { runId: jobId, status: 'RUNNING', stage: 'VERIFY', outcome: null, researchRevision: null };
const complete = { ...running, status: 'SUCCEEDED', stage: 'DONE', outcome: 'COMPLETED', researchRevision: 3 };
const begin = () => screen.findByRole('button', { name: '조사 시작' });

function researchSetup() {
  const api = setup();
  api.routes['GET ' + detail] = () => reply(200, { candidate: selected, signals: [] });
  api.routes[`GET ${topic}/research`] = () => reply(200, { topicId: id, latestRevision: 2 });
  api.routes[start] = () => accepted(jobId);
  return api;
}

it('접수한 실행을 다음 쪽에서 찾고 자동으로 완료까지 갱신한다', async () => {
  const { user, routes, callsTo } = researchSetup();
  routes[runs] = () => reply(200, { items: [{ ...complete, runId: otherId }], nextCursor: 'a+b' });
  routes[runs + '?cursor=a%2Bb'] = () => reply(200, { items: [running], nextCursor: null });
  await user.click(await screen.findByRole('button', { name: /밤하늘의 별/ }));
  await user.click(await begin());
  await screen.findByText('조사 실행 중 · 주장 검증');
  const { init } = callsTo(start)[0];
  expect(JSON.parse(String(init.body))).toEqual({ subjectVersion: 2 });
  expect(new Headers(init.headers).get('X-CSRF-Token')).toBe(session().csrfToken);
  expect(new Headers(init.headers).get('Idempotency-Key')).toBeTruthy();
  routes[runs] = () => reply(200, { items: [complete], nextCursor: null });
  await screen.findByText('조사 완료 · 3회차 저장', {}, { timeout: 6000 });
  expect(callsTo(start)).toHaveLength(1);
  expect(screen.queryByText('조사 상태 새로고침')).toBeNull();
}, 10000);

it('이전 후보의 늦은 완료 응답은 현재 후보의 실패를 덮어쓰지 않는다', async () => {
  const { user, routes, callsTo } = researchSetup();
  const other = { ...selected, candidateId: otherId, topicId: otherId, question: '달의 모양' };
  routes['GET ' + list] = () => reply(200, { items: [selected, other], nextCursor: null });
  routes['GET /api/v1/topic-candidates/' + otherId] = () => reply(200, { candidate: other, signals: [] });
  const otherTopic = '/api/v1/topics/' + otherId;
  routes['GET ' + otherTopic + '/research'] = () => reply(200, { topicId: otherId, latestRevision: null });
  routes['POST ' + otherTopic + '/research-jobs'] = () => accepted(otherId);
  routes['GET ' + otherTopic + '/research-runs'] = () => reply(200, {
    items: [{ ...running, runId: otherId, status: 'FAILED', stage: 'DRAFT', researchRevision: 1 }], nextCursor: null,
  });
  let finish!: (value: Response) => void;
  const late = new Promise<Response>(resolve => { finish = resolve; });
  routes[runs] = () => late;
  await user.click(await screen.findByRole('button', { name: /밤하늘의 별/ }));
  await user.click(await begin());
  await waitFor(() => expect(callsTo(runs)).toHaveLength(1));
  await user.click(screen.getByRole('button', { name: /달의 모양/ }));
  await user.click(await begin());
  const failed = '조사 실패 · 초안 작성 · 1회차 저장';
  await screen.findByText(failed);
  expect(callsTo(runs)[0].init.signal?.aborted).toBe(true);
  await act(async () => { finish(reply(200, { items: [complete], nextCursor: null })); });
  screen.getByText(failed);
  expect(screen.queryByText(/조사 완료/)).toBeNull();
  routes[runs] = () => reply(200, { items: [complete], nextCursor: null });
  await user.click(screen.getByRole('button', { name: /밤하늘의 별/ }));
  await screen.findByText('조사 완료 · 3회차 저장');
  expect(callsTo(start)).toHaveLength(1);
});

it('접수 응답 유실 시 같은 요청으로 확인하고 조회 오류 뒤 보류를 완료와 구별한다', async () => {
  const { user, routes, callsTo } = researchSetup();
  routes[`GET ${topic}/research`] = () => reply(200, { topicId: id, latestRevision: null });
  routes[start] = networkError;
  routes[runs] = networkError;
  await user.click(await screen.findByRole('button', { name: /밤하늘의 별/ }));
  await user.click(await begin());
  await screen.findByRole('alert');
  await user.click(screen.getByRole('button', { name: '닫기' }));
  await user.click(screen.getByRole('button', { name: /밤하늘의 별/ }));
  routes[start] = () => accepted(jobId);
  await user.click(await screen.findByRole('button', { name: '조사 접수 다시 확인' }));
  await screen.findByText('조사 상태를 읽지 못했습니다.');
  const requests = callsTo(start);
  expect(requests.map(({ init }) => JSON.parse(String(init.body)))).toEqual([{ subjectVersion: 0 }, { subjectVersion: 0 }]);
  const keys = requests.map(({ init }) => new Headers(init.headers).get('Idempotency-Key'));
  expect(keys[0]).toBe(keys[1]);
  routes[runs] = () => reply(200, { items: [{ ...complete, outcome: 'HELD', researchRevision: null }], nextCursor: null });
  await user.click(screen.getByRole('button', { name: '조사 상태 새로고침' }));
  await screen.findByText('조사 보류');
  expect(callsTo(start)).toHaveLength(2);
});

it('실행 결과가 보류여도 작업 취소를 숨기지 않는다', async () => {
  const { user, routes } = researchSetup();
  routes[runs] = () => reply(200, {
    items: [{ ...complete, status: 'CANCELLED', outcome: 'HELD', researchRevision: null }], nextCursor: null,
  });
  await user.click(await screen.findByRole('button', { name: /밤하늘의 별/ }));
  await user.click(await begin());
  await screen.findByText('조사 취소됨 · 결과 보류');
});
