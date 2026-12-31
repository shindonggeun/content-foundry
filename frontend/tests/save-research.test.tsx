import { act, cleanup, fireEvent, screen, waitFor, within } from '@testing-library/react';
import { useState } from 'react';
import { afterEach, expect, it, vi } from 'vitest';
import type { Message, ResearchDraftSaved } from '@/api/conversations';
import { ConversationWorkspace } from '@/components/conversation-workspace';
import { forgetDrafts } from '@/conversations/drafts';
import { SaveResearch } from '@/conversations/save-research';
import { PromptExchange } from '@/prompts/exchange';
import { content, CONTENT_ID, TOPIC_ID } from './content-helpers';
import { answer, conversation, CONVERSATION_ID, detailReply, question, streaming } from './conversation-helpers';
import { CHANNEL_ID, channel, failure, networkError, renderApp, reply, session, stubApi } from './helpers';

vi.mock('next/navigation', () => ({
  usePathname: () => '/channels/conversations',
  useSearchParams: () => new URLSearchParams({ id: CHANNEL_ID, draft: '1' }),
  useRouter: () => ({ push: vi.fn() }),
}));

// 응답을 잃은 저장의 키가 남는다
afterEach(() => forgetDrafts());

const OTHER_TOPIC = 'a1b2c3d4-3333-4444-8555-aaaabbbbcccc';
const contentsPath = `GET /api/v1/channels/${CHANNEL_ID}/contents`;
const candidatesPath = `GET /api/v1/channels/${CHANNEL_ID}/topic-candidates?status=SELECTED`;
const savePath = `POST /api/v1/conversations/${CONVERSATION_ID}/research-drafts`;
const first = answer(2, '첫 답변');
const second = answer(4, '둘째 답변');

const saved = (values: Partial<ResearchDraftSaved> = {}): ResearchDraftSaved =>
  ({ topicId: TOPIC_ID, researchRevision: 3, claimCount: 2, evidenceCount: 5, carriedEvidenceCount: 0, ...values });
const candidate = (question: string, topicId: string | null, values = {}) =>
  ({ candidateId: question, channelId: CHANNEL_ID, question, topicId, status: 'SELECTED', ...values });
const list = (...items: unknown[]) => reply(200, { items, nextCursor: null });

function setup({ linked = false, busy = false, message = first, routes = {} }: {
  linked?: boolean; busy?: boolean; message?: Message; routes?: Parameters<typeof stubApi>[0];
} = {}) {
  const api = stubApi({
    'GET /api/v1/auth/session': () => reply(200, session()),
    [`GET /api/v1/contents/${CONTENT_ID}`]: () => reply(200, content('한글의 역사')),
    [contentsPath]: () => list(content('한글의 역사')),
    [candidatesPath]: () => list(candidate('별이 안 보이는 이유', OTHER_TOPIC)),
    [savePath]: () => reply(201, saved()),
    ...routes,
  });
  function Screen() {
    const [selected, select] = useState(message);
    const [picked, pick] = useState(false);
    return <>
      <button onClick={() => { select(first); pick(true); }}>첫 답변 고르기</button>
      <button onClick={() => { select(second); pick(true); }}>둘째 답변 고르기</button>
      <SaveResearch conversation={conversation({ contentId: linked ? CONTENT_ID : null })} answer={selected}
        picked={picked} busy={busy} />
    </>;
  }
  return { ...api, ...renderApp(<Screen />) };
}

const saveButton = () => screen.findByRole<HTMLButtonElement>('button', { name: '조사 회차로 저장' });
const picker = () => screen.findByRole<HTMLSelectElement>('combobox', { name: '저장할 주제' });
const keysOf = (calls: { init: RequestInit }[]) => calls.map(({ init }) => new Headers(init.headers).get('Idempotency-Key'));
const bodiesOf = (calls: { init: RequestInit }[]) => calls.map(({ init }) => JSON.parse(String(init.body)) as unknown);

it('콘텐츠에 연결된 대화는 그 주제로 고정하고 사람이 누를 때만 한 번 저장한다', async () => {
  const { user, client, callsTo } = setup({ linked: true });
  await screen.findByText('한글의 역사');
  expect(screen.queryByRole('combobox')).toBeNull();
  expect([callsTo(contentsPath), callsTo(candidatesPath), callsTo(savePath)].map(calls => calls.length)).toEqual([0, 0, 0]);
  const research = ['topic-research', 'user-1', TOPIC_ID, null];
  client.setQueryData(research, {});
  await user.click(await saveButton());
  await screen.findByText('조사 회차 3 저장 · 주장 2개 · 근거 5개');
  expect(bodiesOf(callsTo(savePath))).toEqual([{ messageId: 'message-2', topicId: TOPIC_ID }]);
  const headers = new Headers(callsTo(savePath)[0].init.headers);
  expect(headers.get('X-CSRF-Token')).toBe('csrf-1');
  expect(headers.get('Idempotency-Key')).toBeTruthy();
  expect(screen.getByRole('link', { name: '근거 확인' }).getAttribute('href'))
    .toBe(`/topics/research?id=${TOPIC_ID}&revision=3&content=${CONTENT_ID}`);
  expect(screen.queryByText(/이전 반박 근거/)).toBeNull();
  expect(client.getQueryState(research)?.isInvalidated).toBe(true);
  expect((await saveButton()).disabled).toBe(true);
});

it('다른 채널의 콘텐츠가 오거나 접근을 잃으면 주제를 쓰지 않는다', async () => {
  setup({ linked: true, routes: {
    [`GET /api/v1/contents/${CONTENT_ID}`]: () => reply(200, content('남의 주제', { channelId: 'other' })),
  } });
  await screen.findByText('연결된 콘텐츠의 주제를 확인할 수 없습니다.');
  expect(screen.queryByText('남의 주제')).toBeNull();
  expect((await saveButton()).disabled).toBe(true);
  cleanup();
  setup({ linked: true, routes: { [`GET /api/v1/contents/${CONTENT_ID}`]: () => failure(404, 'RESOURCE_NOT_FOUND') } });
  await screen.findByText('찾을 수 없습니다');
  expect((await saveButton()).disabled).toBe(true);
});

it('연결되지 않은 대화는 중복 없는 주제에서 고르게 하고 미리 골라 두지 않는다', async () => {
  const { user, callsTo } = setup({ routes: {
    [contentsPath]: () => reply(200, {
      items: [content('한글의 역사'), content('같은 주제의 다른 콘텐츠'),
        content('다른 채널 콘텐츠', { channelId: 'other', topic: { topicId: 'topic-x', title: '다른 채널 콘텐츠' } })],
      nextCursor: 'next',
    }),
    [contentsPath + '?cursor=next']: () => list(content('', { topic: { topicId: 'topic-2', title: '둘째 쪽 주제' } })),
    [candidatesPath]: () => list(
      candidate('이미 콘텐츠가 있는 소재', TOPIC_ID), candidate('별이 안 보이는 이유', OTHER_TOPIC),
      candidate('보류한 소재', 'topic-h', { status: 'HOLD' }), candidate('제외한 소재', 'topic-r', { status: 'REJECTED' }),
      candidate('주제 없는 소재', null), candidate('다른 채널 소재', 'topic-c', { channelId: 'other' }),
    ),
  } });
  const select = await picker();
  const names = () => within(select).getAllByRole('option').map(option => option.textContent);
  await waitFor(() => expect(names()).toEqual(['주제 선택', '한글의 역사', '별이 안 보이는 이유']));
  expect(select.value).toBe('');
  expect((await saveButton()).disabled).toBe(true);
  await user.click(screen.getByRole('button', { name: '콘텐츠 주제 더 보기' }));
  await waitFor(() => expect(names()).toContain('둘째 쪽 주제'));
  await user.selectOptions(select, OTHER_TOPIC);
  await user.click(await saveButton());
  // 응답은 TOPIC_ID 의 것이라 고른 주제와 다르다
  await screen.findByText(/저장 결과를 확인할 수 없습니다/);
  expect(bodiesOf(callsTo(savePath))).toEqual([{ messageId: 'message-2', topicId: OTHER_TOPIC }]);
  expect(screen.queryByText(/조사 회차 3 저장/)).toBeNull();
  expect(screen.queryByRole('link', { name: '근거 확인' })).toBeNull();
});

it('목록 하나를 읽지 못해도 나머지에서 고르고, 주제가 없으면 아이디어 노트로 안내한다', async () => {
  const { user, routes } = setup({ routes: { [candidatesPath]: () => failure(403, 'CHANNEL_ACCESS_DENIED') } });
  await screen.findByRole('option', { name: '한글의 역사' });
  routes[candidatesPath] = () => list(candidate('별이 안 보이는 이유', OTHER_TOPIC));
  await user.click(await screen.findByRole('button', { name: '선택한 소재 다시 불러오기' }));
  await screen.findByRole('option', { name: '별이 안 보이는 이유' });
  cleanup();
  setup({ routes: { [contentsPath]: () => list(), [candidatesPath]: () => list() } });
  expect((await screen.findByRole('link', { name: '아이디어 노트로 이동' })).getAttribute('href')).toBe(`/ideas?id=${CHANNEL_ID}`);
  expect(screen.queryByRole('combobox')).toBeNull();
});

it('응답을 잃으면 같은 키로 다시 확인하고, 답변이나 주제를 바꾸면 새 키로 저장한다', async () => {
  const { user, routes, callsTo } = setup({ routes: { [savePath]: networkError } });
  const select = await picker();
  await user.selectOptions(select, TOPIC_ID);
  await user.click(await saveButton());
  await screen.findByText('다시 눌러도 회차는 하나만 만들어집니다.');
  expect(callsTo(savePath)).toHaveLength(1);

  // 보내지 않고 다녀온 답변에는 앞의 오류가 보이지 않고, 돌아오면 같은 요청이다
  await user.click(screen.getByRole('button', { name: '둘째 답변 고르기' }));
  expect(screen.queryByRole('alert')).toBeNull();
  await user.click(screen.getByRole('button', { name: '첫 답변 고르기' }));
  routes[savePath] = () => reply(201, saved({ carriedEvidenceCount: 2 }));
  await user.click(await saveButton());
  await screen.findByText('답변에 없던 이전 반박 근거 2개를 이어 붙였습니다.');
  expect(screen.getByRole('link', { name: '근거 확인' }).getAttribute('href')).toBe(`/topics/research?id=${TOPIC_ID}&revision=3`);
  expect((await saveButton()).disabled).toBe(true);

  await user.click(screen.getByRole('button', { name: '둘째 답변 고르기' }));
  expect(screen.queryByText(/조사 회차 3 저장|반박 근거/)).toBeNull();
  await user.click(await saveButton());
  await screen.findByText(/조사 회차 3 저장/);
  routes[savePath] = () => reply(201, saved({ topicId: OTHER_TOPIC, researchRevision: 1 }));
  await user.selectOptions(select, OTHER_TOPIC);
  await user.click(await saveButton());
  await screen.findByText(/조사 회차 1 저장/);
  const keys = keysOf(callsTo(savePath));
  expect(keys).toHaveLength(4);
  expect(keys[1]).toBe(keys[0]);
  expect(new Set(keys).size).toBe(3);

  // 다른 것을 저장한 뒤 돌아와도 앞서 저장한 답변은 다시 보내지 않는다
  await user.click(screen.getByRole('button', { name: '첫 답변 고르기' }));
  await user.selectOptions(select, TOPIC_ID);
  await screen.findByText(/조사 회차 3 저장/);
  expect((await saveButton()).disabled).toBe(true);
});

it('응답을 잃은 뒤 다른 답변을 저장하고 돌아와도 처음 키로 확인한다', async () => {
  const { user, routes, callsTo } = setup({ routes: { [savePath]: networkError } });
  await user.selectOptions(await picker(), TOPIC_ID);
  await user.click(await saveButton());
  await screen.findByText('다시 눌러도 회차는 하나만 만들어집니다.');
  routes[savePath] = () => reply(201, saved());
  await user.click(screen.getByRole('button', { name: '둘째 답변 고르기' }));
  await user.click(await saveButton());
  await screen.findByText(/조사 회차 3 저장/);
  await user.click(screen.getByRole('button', { name: '첫 답변 고르기' }));
  await user.click(await saveButton());
  await screen.findByText(/조사 회차 3 저장/);
  const [lost, other, again] = keysOf(callsTo(savePath));
  expect(again).toBe(lost);
  expect(other).not.toBe(lost);
});

it('422 의 위치를 사람이 알아볼 말로 바꾸고 이유는 글자로만 보인다', async () => {
  const reason = '이 대화에서 읽은 원문이 아닙니다 <img src=x>';
  const { user } = setup({ linked: true, routes: { [savePath]: () => failure(422, 'UNPROCESSABLE_REQUEST', [
    '/answer/claims/0/evidence/1/url', '/answer/claims/2/evidence/0/quote', '/answer/claims/0/evidence', '/answer/claims/1/statement',
    '/answer/claims/1/verificationStatus', '/answer/claims/3', '/answer/claims', '/answer', '/topicId', '/messageId', '/answer/x/y/z',
  ].map(path => ({ path, reason }))) } });
  await screen.findByText('한글의 역사');
  await user.click(await saveButton());
  const alert = await screen.findByRole('alert');
  expect(within(alert).getAllByRole('listitem').map(item => item.textContent)).toEqual([
    '주장 1 · 근거 2 · 원문 주소', '주장 3 · 근거 1 · 인용', '주장 1 · 근거 목록', '주장 2 · 문장',
    '주장 2 · verificationStatus', '주장 4', '주장 목록', '답변 전체', '저장할 주제', '저장할 답변', '/answer/x/y/z',
  ].map(place => `${place} ${reason}`));
  expect(alert.querySelector('img')).toBeNull();
  expect(within(alert).queryByText(/다시 눌러도/)).toBeNull();
});

it.each([
  [403, 'CHANNEL_ACCESS_DENIED', /EDITOR 이상만 저장/],
  [404, 'RESOURCE_NOT_FOUND', '찾을 수 없습니다'],
  [409, 'ANSWER_IN_PROGRESS', '답변이 끝난 뒤 다시 저장하세요.'],
  [409, 'CONTENT_STATE_CONFLICT', '지금은 콘텐츠를 바꿀 수 없습니다'],
] as const)('%i %s 는 이유를 보이고 저장했다고 하지 않는다', async (status, code, text) => {
  const { user, callsTo } = setup({ linked: true, routes: { [savePath]: () => failure(status, code) } });
  await screen.findByText('한글의 역사');
  await user.click(await saveButton());
  await screen.findByText(text);
  expect(screen.queryByText(/조사 회차 \d+ 저장/)).toBeNull();
  expect(callsTo(savePath)).toHaveLength(1);
});

it('답변을 받는 중이거나 끝나지 않은 답변이면 누를 수 없다', async () => {
  setup({ linked: true, busy: true });
  await screen.findByText('한글의 역사');
  expect((await saveButton()).disabled).toBe(true);
  cleanup();
  setup({ linked: true, message: streaming(2, '쓰는 중') });
  await screen.findByText('한글의 역사');
  expect((await saveButton()).disabled).toBe(true);
});

const exportOf = (format: string) => `GET /api/v1/conversations/${CONVERSATION_ID}/prompt-export?format=${format}`;
const exported = () => reply(200, { text: '프롬프트\n', question: null, omittedMessages: 0, outputRule: '형식' });

it('GPT 작업실에서 조사 형식으로 가져온 답변을 골라 저장한다', async () => {
  let messages: Message[] = [];
  const imports = `POST /api/v1/conversations/${CONVERSATION_ID}/imports`;
  const { user, callsTo } = setup({ routes: {
    'GET /api/v1/channels': () => list({ ...channel('test'), channelId: CHANNEL_ID }),
    [`GET /api/v1/channels/${CHANNEL_ID}/conversations`]: () => list(conversation()),
    [`GET /api/v1/conversations/${CONVERSATION_ID}`]: () => detailReply(messages),
    [exportOf('SCRIPT_DRAFT')]: exported,
    [exportOf('RESEARCH_DRAFT')]: exported,
    [imports]: () => {
      messages = [question(1), first];
      return reply(201, { userMessage: messages[0], answer: first });
    },
  } });
  cleanup();
  renderApp(<ConversationWorkspace />);
  await screen.findByRole('option', { name: /첫 대화/ });
  await user.selectOptions(screen.getByLabelText('작업할 대화'), CONVERSATION_ID);
  await user.selectOptions(await screen.findByLabelText('답변 형식'), '조사한 주장과 근거');
  screen.getByText('다른 서비스가 찾은 원문은 이 대화에서 GPT가 먼저 읽은 것만 조사 회차에 저장됩니다.');
  await user.type(screen.getByLabelText('직접 쓴 요청'), '조사해 줘');
  await user.type(screen.getByLabelText('외부 답변 붙여넣기'), '첫 답변');
  const bring = screen.getByRole<HTMLButtonElement>('button', { name: '대화에 가져오기' });
  await waitFor(() => expect(bring.disabled).toBe(false));
  await user.click(bring);
  await screen.findByText('대화에 가져왔습니다. 아래에서 조사 회차로 저장하세요. 이 대화에서 GPT가 먼저 읽은 원문의 인용만 저장됩니다.');
  expect(bodiesOf(callsTo(imports))).toMatchObject([{ format: 'RESEARCH_DRAFT' }]);
  await user.selectOptions(await picker(), TOPIC_ID);
  await user.click(await saveButton());
  await screen.findByText(/조사 회차 3 저장/);
  expect(bodiesOf(callsTo(savePath))).toEqual([{ messageId: 'message-2', topicId: TOPIC_ID }]);
});

it('/scripts 의 요청 화면에는 조사 형식을 두지 않는다', async () => {
  const { callsTo } = setup({ routes: { [exportOf('SCRIPT_DRAFT')]: exported } });
  cleanup();
  renderApp(<PromptExchange conversation={conversation()} busy={false} method="external" alreadyImported />);
  await screen.findByText('대화에 가져왔습니다. 아래에서 초안으로 저장하세요.');
  expect(screen.queryByLabelText('답변 형식')).toBeNull();
  expect(screen.queryByText('조사한 주장과 근거')).toBeNull();
  expect(screen.queryByText(/먼저 읽은/)).toBeNull();
  await waitFor(() => expect(callsTo(exportOf('SCRIPT_DRAFT'))).toHaveLength(1));
});

const OTHER_CONVERSATION = '5a4b3c2d-1111-4222-8333-000000000000';

async function openWorkspace(respond: () => Response | Promise<Response>) {
  const thread = { messages: [question(1), first] };
  const api = stubApi({
    'GET /api/v1/auth/session': () => reply(200, session()),
    'GET /api/v1/channels': () => list({ ...channel('test'), channelId: CHANNEL_ID }),
    [`GET /api/v1/channels/${CHANNEL_ID}/conversations`]: () =>
      list(conversation(), conversation({ conversationId: OTHER_CONVERSATION, title: '다른 대화' })),
    [`GET /api/v1/conversations/${CONVERSATION_ID}`]: () => detailReply(thread.messages),
    [`GET /api/v1/conversations/${OTHER_CONVERSATION}`]: () => detailReply([], { conversationId: OTHER_CONVERSATION }),
    [contentsPath]: () => list(content('한글의 역사')),
    [candidatesPath]: () => list(),
    [savePath]: respond,
  });
  const mount = async () => {
    const app = renderApp(<ConversationWorkspace />);
    await screen.findByRole('option', { name: /첫 대화/ });
    return app;
  };
  const app = await mount();
  const go = (id: string) => fireEvent.change(screen.getByLabelText('작업할 대화'), { target: { value: id } });
  const pick = async () => app.user.selectOptions(await picker(), TOPIC_ID);
  const leaveAndReturn = async () => {
    go(OTHER_CONVERSATION);
    await screen.findByText('답변을 받거나 외부 답변을 가져오세요.');
    go(CONVERSATION_ID);
    await picker();
  };
  go(CONVERSATION_ID);
  await pick();
  return { ...api, ...app, thread, mount, go, pick, leaveAndReturn };
}

it('응답을 잃고 대화를 바꾸거나 새로 열어도 처음 키로 확인하고, 저장하면 키를 지운다', async () => {
  const { user, routes, callsTo, leaveAndReturn, pick, mount, go } = await openWorkspace(networkError);
  await user.click(await saveButton());
  await screen.findByText('다시 눌러도 회차는 하나만 만들어집니다.');
  await leaveAndReturn();
  await pick();
  await screen.findByText('다시 눌러도 회차는 하나만 만들어집니다.');
  await user.click(await saveButton());
  await waitFor(() => expect(callsTo(savePath)).toHaveLength(2));

  cleanup();
  await mount();
  go(CONVERSATION_ID);
  await pick();
  routes[savePath] = () => reply(201, saved());
  await user.click(await saveButton());
  await screen.findByText(/조사 회차 3 저장/);
  const keys = keysOf(callsTo(savePath));
  expect(keys).toHaveLength(3);
  expect(keys[0]).toBeTruthy();
  expect(new Set(keys).size).toBe(1);
  expect(localStorage.length).toBe(0);
});

it('떠난 사이에도 진행 중이면 잠그고, 그동안 끝난 저장을 돌아와서 알린다', async () => {
  let finish!: (response: Response) => void;
  const { callsTo, leaveAndReturn, pick, go } = await openWorkspace(() => new Promise(resolve => { finish = resolve; }));
  const button = await saveButton();
  act(() => {
    button.click();
    button.click();
  });
  await screen.findByRole('button', { name: '저장 중…' });
  expect((await picker()).disabled).toBe(true);
  await leaveAndReturn();
  await screen.findByText('앞서 누른 저장이 끝나기를 기다리고 있습니다.');
  expect([(await picker()).disabled, (await saveButton()).disabled]).toEqual([true, true]);

  go(OTHER_CONVERSATION);
  await act(async () => finish(reply(201, saved())));
  go(CONVERSATION_ID);
  expect((await screen.findByRole('link', { name: '조사 회차 3' })).getAttribute('href'))
    .toBe(`/topics/research?id=${TOPIC_ID}&revision=3`);
  await pick();
  await screen.findByText(/조사 회차 3 저장/);
  expect(screen.getByRole('link', { name: '근거 확인' })).toBeTruthy();
  expect((await saveButton()).disabled).toBe(true);
  expect(callsTo(savePath)).toHaveLength(1);
});

it('고르지 않은 사이 새 답변이 대상이 되면 다시 확인받고, 직접 고른 답변은 묻지 않는다', async () => {
  const { user, client, thread, callsTo } = await openWorkspace(() => reply(201, saved()));
  screen.getByText('저장할 답변 · 2번째 메시지 · 첫 답변');
  thread.messages = [question(1), first, question(3), second];
  await act(() => client.invalidateQueries());
  await screen.findByText(/새 답변이 들어와 저장할 답변이 바뀌었습니다/);
  screen.getByText('저장할 답변 · 4번째 메시지 · 둘째 답변');
  expect((await saveButton()).disabled).toBe(true);

  const answers = screen.getByLabelText('저장할 답변');
  await user.selectOptions(answers, first.messageId);
  expect(screen.queryByText(/저장할 답변이 바뀌었습니다/)).toBeNull();
  expect((await saveButton()).disabled).toBe(false);
  await user.selectOptions(answers, second.messageId);
  expect((await saveButton()).disabled).toBe(false);
  await user.click(await saveButton());
  await screen.findByText(/조사 회차 3 저장/);
  expect(bodiesOf(callsTo(savePath))).toEqual([{ messageId: 'message-4', topicId: TOPIC_ID }]);
});

it('바뀐 답변으로 계속한다고 누르면 저장할 수 있고, 받는 중에는 막는다', async () => {
  const { user, client, thread, callsTo } = await openWorkspace(() => reply(201, saved()));
  thread.messages = [question(1), first, question(3), streaming(4)];
  await act(() => client.invalidateQueries());
  await screen.findByText(/답변 받는 중입니다/);
  expect((await saveButton()).disabled).toBe(true);
  thread.messages = [question(1), first, question(3), second];
  await act(() => client.invalidateQueries());
  await user.click(await screen.findByRole('button', { name: '이 답변으로 계속' }));
  await user.click(await saveButton());
  await screen.findByText(/조사 회차 3 저장/);
  expect(bodiesOf(callsTo(savePath))).toEqual([{ messageId: 'message-4', topicId: TOPIC_ID }]);
});

it('저장 중에 다른 답변을 보면 그 답변의 저장처럼 보이지 않고, 실패는 돌아왔을 때 보인다', async () => {
  let finish!: (response: Response) => void;
  const { user } = setup({ linked: true, routes: { [savePath]: () => new Promise(resolve => { finish = resolve; }) } });
  await screen.findByText('한글의 역사');
  await user.click(await saveButton());
  await screen.findByRole('button', { name: '저장 중…' });
  await user.click(screen.getByRole('button', { name: '둘째 답변 고르기' }));
  expect((await saveButton()).disabled).toBe(true);
  await act(async () => finish(failure(409, 'ANSWER_IN_PROGRESS')));
  await waitFor(async () => expect((await saveButton()).disabled).toBe(false));
  expect(screen.queryByRole('alert')).toBeNull();
  await user.click(screen.getByRole('button', { name: '첫 답변 고르기' }));
  await screen.findByText('답변이 끝난 뒤 다시 저장하세요.');
});
