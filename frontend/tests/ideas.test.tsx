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
