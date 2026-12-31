import { screen, within } from '@testing-library/react';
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
