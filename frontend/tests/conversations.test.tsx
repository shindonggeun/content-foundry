import { act, fireEvent, screen, waitFor, within } from '@testing-library/react';
import { StrictMode, useState } from 'react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { ConversationList } from '@/components/conversation-list';
import { ConversationView } from '@/components/conversation-view';
import { DeviceList } from '@/components/device-list';
import { forgetDrafts } from '@/conversations/drafts';
import {
  answer,
  answerStream,
  CONTENT_ID,
  conversation,
  CONVERSATION_ID,
  detailReply,
  question,
  streaming,
} from './conversation-helpers';
import { CHANNEL_ID, failure, loginScreen, networkError, renderApp, reply, session, stubApi } from './helpers';

let search = '';
const push = vi.fn();
vi.mock('next/navigation', () => ({ usePathname: () => '/', useSearchParams: () => new URLSearchParams(search), useRouter: () => ({ push }) }));
beforeEach(() => {
  search = `id=${CONVERSATION_ID}`;
  push.mockClear();
});
afterEach(() => {
  forgetDrafts();
  vi.useRealTimers();
});

const SESSION = 'GET /api/v1/auth/session';
const LOGOUT = 'POST /api/v1/auth/logout';
const PUSH = 'GET /api/v1/push-subscriptions';
const CHATGPT = 'GET /api/v1/provider-connections/chatgpt';
const READ = `GET /api/v1/conversations/${CONVERSATION_ID}`;
const SEND = `POST /api/v1/conversations/${CONVERSATION_ID}/messages`;
const STOP = `PUT /api/v1/conversations/${CONVERSATION_ID}/messages/message-2/stop`;
const CONTENTS = `GET /api/v1/channels/${CHANNEL_ID}/contents`;
const LIST = `GET /api/v1/channels/${CHANNEL_ID}/conversations`;
const CREATE = `POST /api/v1/channels/${CHANNEL_ID}/conversations`;
const DRAFT = `content-foundry.draft.user-1.${CONVERSATION_ID}`;

type Routes = Parameters<typeof stubApi>[0];
const member = () => reply(200, session({ admin: false }));
const box = () => screen.findByLabelText<HTMLTextAreaElement>('메시지');
const sendButton = () => screen.getByRole<HTMLButtonElement>('button', { name: '보내기' });
const keyOf = ({ init }: { init: RequestInit }) => (init.headers as Record<string, string>)['Idempotency-Key'];
const pause = (ms = 30) => act(() => new Promise((done) => setTimeout(done, ms)));
const announced = () => screen.getAllByRole('status').map(({ textContent }) => textContent);

async function open(routes: Routes = {}, children = <ConversationView />) {
  const api = stubApi({ [SESSION]: member, [READ]: () => detailReply([]), ...routes });
  const { user, client } = renderApp(children);
  await screen.findByRole('heading', { name: '첫 대화' });
  const write = async (text: string) => {
    fireEvent.change(await box(), { target: { value: text } });
    await user.click(sendButton());
  };
  return { api, user, client, write };
}

/** 화면을 옮겼다 돌아온다. */
function Moving() {
  const [shown, setShown] = useState(true);
  return (
    <>
      <button type="button" onClick={() => setShown(!shown)}>
        옮기기
      </button>
      {shown && <ConversationView />}
    </>
  );
}

describe('보내고 받기', () => {
  it('조각을 이어 보이고 finished 를 받아야 완료로 표시한다', async () => {
    const stream = answerStream();
    const { api, write } = await open({ [SEND]: stream.respond });
    await write('질문 1');
    expect((await box()).readOnly).toBe(true);
    expect(JSON.parse(localStorage.getItem(DRAFT)!)).toEqual({ text: '질문 1', sent: { text: '질문 1', key: keyOf(api.callsTo(SEND)[0]) } });

    api.routes[READ] = () => detailReply([question(1), streaming(2)]);
    stream.accepted(question(1), streaming(2));
    stream.delta('안녕');
    stream.delta('하세요');
    await screen.findByText('안녕하세요');
    expect(screen.getByText('답변을 받는 중입니다', { selector: 'li p' })).not.toBeNull();
    expect(screen.queryByText('답변 완료')).toBeNull();
    expect([(await box()).value, (await box()).readOnly, localStorage.length]).toEqual(['', false, 0]);

    // 받는 중에도 다음 글을 쓸 수 있지만 보낼 수는 없다
    fireEvent.change(await box(), { target: { value: '다음 질문' } });
    expect(sendButton().disabled).toBe(true);

    api.routes[READ] = () => detailReply([question(1), answer(2, '안녕하세요!')]);
    stream.finished(answer(2, '안녕하세요!'));
    await screen.findByText('안녕하세요!');
    expect(announced()).toContain('답변 완료');
    expect(sendButton().disabled).toBe(false);
    expect((await box()).value).toBe('다음 질문');
    expect(api.callsTo(SEND)).toHaveLength(1);
  });

  it('연달아 두 번 눌러도, StrictMode 여도 한 번만 보낸다', async () => {
    const stream = answerStream();
    const { api } = await open({ [SEND]: stream.respond }, <StrictMode><ConversationView /></StrictMode>);
    fireEvent.change(await box(), { target: { value: '질문' } });
    const [button, area] = [sendButton(), await box()];
    act(() => {
      button.click();
      button.click();
      area.dispatchEvent(new KeyboardEvent('keydown', { key: 'Enter', ctrlKey: true, bubbles: true }));
    });
    await pause();
    expect(api.callsTo(SEND)).toHaveLength(1);
  });

  it('Enter 는 보내지 않고, 조합 중이 아닌 Ctrl+Enter 와 Cmd+Enter 는 보낸다', async () => {
    const { api } = await open({ [SEND]: () => answerStream().respond({}) });
    const area = await box();
    fireEvent.change(area, { target: { value: '질문' } });
    fireEvent.keyDown(area, { key: 'Enter' });
    fireEvent.keyDown(area, { key: 'Enter', ctrlKey: true, isComposing: true });
    expect(api.callsTo(SEND)).toHaveLength(0);
    fireEvent.keyDown(area, { key: 'Enter', metaKey: true });
    await waitFor(() => expect(api.callsTo(SEND)).toHaveLength(1));
  });

  it('글자 수는 이모지도 하나로 세고, 넘거나 공백뿐이면 보내지 못한다', async () => {
    await open();
    const type = async (value: string) => fireEvent.change(await box(), { target: { value } });
    await type(' \n ');
    expect(sendButton().disabled).toBe(true);
    await type('👋'.repeat(8_999));
    expect(screen.queryByText(/더 쓸 수 있습니다/)).toBeNull();
    await type('👋'.repeat(10_000));
    expect(screen.getByText('0자 더 쓸 수 있습니다')).not.toBeNull();
    expect(sendButton().disabled).toBe(false);
    await type('👋'.repeat(10_001));
    expect(screen.getByText('1자를 줄여야 보낼 수 있습니다')).not.toBeNull();
    expect(sendButton().disabled).toBe(true);
  });

  it('답변의 HTML 은 글자로 보인다', async () => {
    const html = '<img src=x onerror="alert(1)"><b>굵게</b> [링크](javascript:alert(1))';
    await open({ [READ]: () => detailReply([question(1, html), answer(2, html)]) });
    const items = await screen.findAllByRole('listitem');
    expect(items.map((item) => item.textContent?.includes(html))).toEqual([true, true]);
    expect(document.querySelector('main img, main b, main li a')).toBeNull();
  });

  it('쓰던 글은 새로고침해도 남는다', async () => {
    localStorage.setItem(DRAFT, JSON.stringify({ text: '쓰던 글', sent: null }));
    await open();
    expect((await box()).value).toBe('쓰던 글');
  });
});

describe('실패와 다시 보내기', () => {
  it('응답을 잃으면 자동으로 보내지 않고, 사람이 다시 누르면 같은 키로, 글을 고치면 새 키로 보낸다', async () => {
    const { api, user, write } = await open({ [SEND]: networkError });
    await write('질문');
    const alert = await screen.findByRole('alert');
    expect(alert.textContent).toContain('다시 보내도 같은 메시지는 한 번만 저장됩니다');
    expect(announced()).toEqual(['보내지 못했습니다']);
    fireEvent(window, new Event('visibilitychange'));
    fireEvent(window, new Event('online'));
    await pause();
    expect(api.callsTo(SEND)).toHaveLength(1);
    expect((await box()).value).toBe('질문');
    // 저장됐는지 대화를 다시 읽는다
    expect(api.callsTo(READ).length).toBeGreaterThan(1);

    await user.click(within(alert).getByRole('button', { name: '다시 보내기' }));
    await waitFor(() => expect(api.callsTo(SEND)).toHaveLength(2));
    await screen.findByRole('alert');
    fireEvent.change(await box(), { target: { value: '질문!' } });
    expect(screen.queryByRole('alert')).toBeNull();
    await user.click(sendButton());
    await waitFor(() => expect(api.callsTo(SEND)).toHaveLength(3));
    const [first, second, third] = api.callsTo(SEND).map(keyOf);
    expect(second).toBe(first);
    expect(third).not.toBe(first);
  });

  it('모아 그리던 조각이 완료를 덮지 않고, 바로 끊겨도 받은 글을 남긴다', async () => {
    const [first, second] = [answerStream(), answerStream()];
    const { api, write } = await open({ [SEND]: first.respond });
    await write('질문 1');
    api.routes[READ] = () => detailReply([question(1), answer(2, '끝난 답변')]);
    first.accepted(question(1), streaming(2));
    first.delta('끝난');
    first.finished(answer(2, '끝난 답변'));
    await screen.findByText('끝난 답변');
    await pause(150);
    screen.getByText('끝난 답변');

    api.routes[SEND] = second.respond;
    await write('질문 3');
    const before = [question(1), answer(2, '끝난 답변'), question(3)];
    api.routes[READ] = () => detailReply([...before, streaming(4)]);
    second.accepted(question(3), streaming(4));
    second.delta('받은 데까지');
    // 조각은 읽었지만 아직 그리기 전이다
    await pause(20);
    expect(screen.queryByText('받은 데까지')).toBeNull();
    second.cut();
    await screen.findByText('받은 데까지');
  });

  it('접수된 뒤 끊기면 완료로 보이지 않고, 서버가 끝낼 때까지 조회만 되풀이한다', async () => {
    const stream = answerStream();
    const { api, write } = await open({ [SEND]: stream.respond });
    await write('질문 1');
    api.routes[READ] = () => detailReply([question(1), streaming(2, '받은 데까지')]);
    stream.accepted(question(1), streaming(2));
    stream.delta('받은');
    await screen.findByText('받은 데까지');
    stream.cut();
    await screen.findByText(/서버에 저장된 답변을 확인하고 있습니다/);
    expect(screen.queryByText('답변 완료')).toBeNull();
    api.routes[READ] = () => detailReply([question(1), answer(2, '받은 데까지', { state: 'INTERRUPTED', reason: 'CLIENT_DISCONNECTED' })]);
    await screen.findByText(/도중에 끊겼습니다\. 끝까지 받은 답변이 아닙니다/, { selector: 'li p' }, { timeout: 4000 });
    expect(screen.queryByText('답변 완료')).toBeNull();
    expect(screen.queryByRole('alert')).toBeNull();
    const reads = api.callsTo(READ).length;
    await pause(2300);
    expect(api.callsTo(READ)).toHaveLength(reads);
    expect(api.callsTo(SEND)).toHaveLength(1);
  }, 10_000);

  it('다시 보낸 요청이 아직 받는 중인 답변을 만나면 조회로 이어 간다', async () => {
    const stream = answerStream();
    const { api, write } = await open({ [SEND]: stream.respond });
    await write('질문 1');
    api.routes[READ] = () => detailReply([question(1), streaming(2, '저장된 글')]);
    stream.accepted(question(1), streaming(2, '저장된 글'));
    stream.close();
    await screen.findByText('저장된 글');
    await screen.findByText(/서버에 저장된 답변을 확인하고 있습니다/);
    expect((await box()).value).toBe('');
  });

  it('끝까지 받지 못한 답변은 그 답변의 키로 질문을 다시 보내고, 쓰던 글은 그대로 둔다', async () => {
    const stream = answerStream();
    const broken = answer(2, '받은 데', { state: 'INTERRUPTED', reason: 'RESPONSE_LOST' });
    const { api, user } = await open({ [READ]: () => detailReply([question(1), broken]), [SEND]: stream.respond });
    fireEvent.change(await box(), { target: { value: '쓰던 글' } });
    expect(screen.getByText(/사용량을 한 번 더 쓸 수 있습니다/)).not.toBeNull();
    await user.dblClick(screen.getByRole('button', { name: '질문 다시 보내기' }));
    expect(api.callsTo(SEND)).toHaveLength(1);
    expect(keyOf(api.callsTo(SEND)[0])).toBe('resend-message-2');
    expect(JSON.parse(String(api.callsTo(SEND)[0].init.body))).toEqual({ text: '질문 1' });
    api.routes[READ] = () => detailReply([question(1), broken, question(3, '질문 1'), streaming(4)]);
    stream.accepted(question(3, '질문 1'), streaming(4));
    await screen.findByRole('button', { name: '답변 중지' });
    expect((await box()).value).toBe('쓰던 글');
  });

  it.each([
    ['NOT_CONNECTED', false],
    ['NOT_SENT', false],
    ['CLIENT_DISCONNECTED', true],
    ['TOOL_LIMIT', true],
  ] as const)('%s 로 받지 못했으면 사용량 안내는 %s', async (reason, warned) => {
    await open({ [READ]: () => detailReply([question(1), answer(2, '', { state: 'FAILED', reason })]) });
    expect(screen.getByText(/답변을 받지 못했습니다\./, { selector: 'li p' })).not.toBeNull();
    expect(screen.queryByText(/사용량을 한 번 더 쓸 수 있습니다/) !== null).toBe(warned);
  });

  it('도구를 쓰다 마지막 요청만 보내지 못한 답변은 앞에서 받은 글이 있으므로 사용량을 안내한다', async () => {
    const broken = answer(2, '찾아보겠습니다', { state: 'INTERRUPTED', reason: 'TOKEN_UNAVAILABLE' });
    await open({ [READ]: () => detailReply([question(1), broken]) });
    expect(screen.getByText(/사용량을 한 번 더 쓸 수 있습니다/)).not.toBeNull();
  });

  it('한도면 다시 보낼 수 있는 시각을 보이고, 지나도 자동으로 보내지 않으며, 글과 키를 남긴다', async () => {
    vi.useFakeTimers({ shouldAdvanceTime: true, now: new Date('2026-10-01T03:00:30Z') });
    const { api, write } = await open({
      [SEND]: () => {
        const limited = failure(429, 'PROVIDER_LIMIT_REACHED');
        limited.headers.set('Retry-After', '60');
        return limited;
      },
    });
    await write('질문');
    const at = new Date('2026-10-01T03:02:00Z').toLocaleString('ko-KR', { dateStyle: 'medium', timeStyle: 'short' });
    expect((await screen.findByRole('alert')).textContent).toContain(`${at}부터 다시 보낼 수 있습니다`);
    expect(screen.getByText(/^GPT 사용 한도에 닿았습니다\. /).textContent).toContain(at);
    await act(() => vi.advanceTimersByTimeAsync(180_000));
    expect(screen.queryByText(/^GPT 사용 한도에 닿았습니다\. /)).toBeNull();
    expect(api.callsTo(SEND)).toHaveLength(1);
    expect((await box()).value).toBe('질문');
  });

  it('다른 답변이 진행 중이라는 거절이면 대화를 다시 읽어 그 답변을 보인다', async () => {
    const { api, write } = await open({ [SEND]: () => failure(409, 'ANSWER_IN_PROGRESS') });
    api.routes[READ] = () => detailReply([question(1, '폰에서 보낸 질문'), streaming(2)]);
    await write('PC 질문');
    await screen.findByText('폰에서 보낸 질문');
    expect((await box()).value).toBe('PC 질문');
    expect(screen.getByRole('alert')).not.toBeNull();
    // 그 답변이 끝나면 보낼 수 있으므로 안내를 거둔다
    api.routes[READ] = () => detailReply([question(1, '폰에서 보낸 질문'), answer(2, '폰의 답')]);
    await screen.findByText('폰의 답', {}, { timeout: 3000 });
    await waitFor(() => expect(screen.queryByRole('alert')).toBeNull());
    expect(sendButton().disabled).toBe(false);
    expect(api.callsTo(SEND)).toHaveLength(1);
  });

  it('서버가 만드는 답변이 많다는 거절은 이 대화에 받는 답변이 없어도 남는다', async () => {
    const { write } = await open({ [SEND]: () => failure(409, 'ANSWER_IN_PROGRESS') });
    await write('질문');
    await screen.findByRole('alert');
    await pause();
    expect(screen.getByRole('alert').textContent).toContain('지금은 새 답변을 만들 수 없습니다');
  });

  it('스트림이 죽은 채 조회가 끝을 먼저 알리면 그 스트림을 끊고 바로 다시 보낼 수 있다', async () => {
    const dead = answerStream();
    const { api, user, write } = await open({ [SEND]: dead.respond });
    await write('질문 1');
    const broken = answer(2, '일부', { state: 'INTERRUPTED', reason: 'CLIENT_DISCONNECTED' });
    api.routes[READ] = () => detailReply([question(1), broken]);
    dead.accepted(question(1), streaming(2));
    await screen.findByText(/도중에 끊겼습니다/, { selector: 'li p' });
    await waitFor(() => expect(api.callsTo(SEND)[0].init.signal!.aborted).toBe(true));

    const next = answerStream();
    api.routes[SEND] = next.respond;
    fireEvent.change(await box(), { target: { value: '다음' } });
    expect(sendButton().disabled).toBe(false);
    await user.click(screen.getByRole('button', { name: '질문 다시 보내기' }));
    await waitFor(() => expect(api.callsTo(SEND)).toHaveLength(2));
    // 끊은 스트림의 뒷정리가 새로 보낸 것을 지우지 않는다
    await pause();
    api.routes[READ] = () => detailReply([question(1), broken, question(3, '질문 1'), streaming(4)]);
    next.accepted(question(3, '질문 1'), streaming(4));
    next.delta('새 답');
    await screen.findByText('새 답');
    expect(api.callsTo(SEND)[1].init.signal!.aborted).toBe(false);
  });

  it('접수를 아직 대화에 넣지 못했으면 앞 답변이 끝나 있어도 스트림을 끊지 않는다', async () => {
    const stream = answerStream();
    const before = [question(1), answer(2, '앞 답')];
    const { api, write } = await open({ [READ]: () => detailReply(before), [SEND]: stream.respond });
    await write('질문 5');
    // 다른 기기에서 3, 4 를 주고받아 접수된 5, 6 을 바로 붙일 수 없다. 조회는 아직 옛 상태다
    stream.accepted(question(5), streaming(6));
    await pause();
    expect(api.callsTo(SEND)[0].init.signal!.aborted).toBe(false);
    api.routes[READ] = () => detailReply([...before, question(3), answer(4, '폰의 답'), question(5), streaming(6)]);
    fireEvent(window, new Event('visibilitychange'));
    await screen.findByText('폰의 답');
    stream.delta('이어진 답');
    await screen.findByText('이어진 답');
  });

  it('다시 접수되면 한도 표시를 거두고, 완료가 아닌 답변 뒤에는 연결 상태를 다시 읽는다', async () => {
    const limited = failure(429, 'PROVIDER_LIMIT_REACHED');
    limited.headers.set('Retry-After', '600');
    const { api, user, write } = await open({
      [SESSION]: () => reply(200, session()),
      [CHATGPT]: () => reply(200, { status: 'CONNECTED' }),
      [SEND]: () => limited,
    });
    await write('질문 1');
    await screen.findByText(/^GPT 사용 한도에 닿았습니다\. /);
    const stream = answerStream();
    api.routes[SEND] = stream.respond;
    await user.click(sendButton());
    api.routes[READ] = () => detailReply([question(1), streaming(2)]);
    stream.accepted(question(1), streaming(2));
    await waitFor(() => expect(screen.queryByText(/^GPT 사용 한도에 닿았습니다/)).toBeNull());

    api.routes[CHATGPT] = () => reply(200, { status: 'RELOGIN_REQUIRED' });
    const failed = answer(2, '', { state: 'FAILED', reason: 'RELOGIN_REQUIRED' });
    api.routes[READ] = () => detailReply([question(1), failed]);
    stream.finished(failed);
    await screen.findByText('ChatGPT 에 다시 로그인해야 합니다', { selector: 'span' });
  });

  it('CSRF 토큰이 바뀌었으면 새 토큰을 받아 두고, 사람이 다시 누르면 같은 키로 보낸다', async () => {
    const { api, user, write } = await open({ [SEND]: () => failure(403, 'CSRF_TOKEN_INVALID') });
    api.routes[SESSION] = () => reply(200, { ...session({ admin: false }), csrfToken: 'csrf-2' });
    await write('질문');
    expect((await screen.findByRole('alert')).textContent).toContain('다시 눌러 주세요');
    await waitFor(() => expect(api.callsTo(SESSION)).toHaveLength(2));
    expect(api.callsTo(SEND)).toHaveLength(1);
    await user.click(sendButton());
    const [first, second] = api.callsTo(SEND);
    expect(second.init.headers).toMatchObject({ 'X-CSRF-Token': 'csrf-2', 'Idempotency-Key': keyOf(first) });
  });

  it('권한이 없다는 거절은 이유를 보이고 글을 남긴다', async () => {
    const { write } = await open({ [SEND]: () => failure(403, 'CHANNEL_ACCESS_DENIED') });
    await write('질문');
    expect((await screen.findByRole('alert')).textContent).toContain('권한이 없습니다');
    expect((await box()).value).toBe('질문');
  });
});

describe('누른 버튼이 사라질 때의 초점', () => {
  const region = () => screen.getByRole('region', { name: '대화 내용' });
  const broken = [question(1), answer(2, '일부', { state: 'INTERRUPTED', reason: 'RESPONSE_LOST' })];
  const press = async (user: Awaited<ReturnType<typeof open>>['user'], name: string) => {
    act(() => screen.getByRole('button', { name }).focus());
    await user.keyboard('{Enter}');
  };

  it('질문 다시 보내기와 다시 보내기는 대화 내용으로 옮긴다', async () => {
    const { user } = await open({ [READ]: () => detailReply(broken), [SEND]: networkError });
    await press(user, '질문 다시 보내기');
    expect(document.activeElement).toBe(region());
    await screen.findByRole('alert');
    await press(user, '다시 보내기');
    expect(document.activeElement).toBe(region());
  });

  it('답변 중지는 눌렀을 때도, 누르기 전에 답변이 끝나 사라질 때도 옮긴다', async () => {
    const { api, user } = await open({ [READ]: () => detailReply([question(1), streaming(2)]), [STOP]: () => failure(500, 'INTERNAL_ERROR') });
    await press(user, '답변 중지');
    expect(document.activeElement).toBe(region());
    await screen.findByRole('alert');
    act(() => screen.getByRole('button', { name: '답변 중지' }).focus());
    api.routes[READ] = () => detailReply([question(1), answer(2, '끝')]);
    await screen.findByText('끝', {}, { timeout: 3000 });
    expect(document.activeElement).toBe(region());
  });

  it('마지막 쪽의 이전 메시지 보기도 옮기고, 입력창에 둔 초점은 빼앗지 않는다', async () => {
    const { user } = await open({
      [READ]: () => detailReply([question(3), answer(4, '답 4')], {}, '3'),
      [`${READ}?cursor=3`]: () => detailReply([question(1), answer(2, '답 2')]),
    });
    await press(user, '이전 메시지 보기');
    await screen.findByText('답 2');
    expect(document.activeElement).toBe(region());

    // iOS 는 버튼을 눌러도 초점이 입력창에 남는다. 옮기면 키보드가 내려간다
    const area = await box();
    act(() => area.focus());
    fireEvent.scroll(window);
    Object.defineProperty(document.documentElement, 'scrollHeight', { configurable: true, value: 5000 });
    fireEvent.scroll(window);
    fireEvent.click(await screen.findByRole('button', { name: '맨 아래로' }));
    delete (document.documentElement as { scrollHeight?: number }).scrollHeight;
    expect(document.activeElement).toBe(area);
  });
});

describe('중지', () => {
  const answering = async (stop: () => Response) => {
    const stream = answerStream();
    const { api, user, write } = await open({ [SEND]: stream.respond, [STOP]: stop });
    await write('질문 1');
    api.routes[READ] = () => detailReply([question(1), streaming(2)]);
    stream.accepted(question(1), streaming(2));
    stream.delta('여기까지');
    await user.click(await screen.findByRole('button', { name: '답변 중지' }));
    return { stream, api };
  };

  it('끝났다는 답이 올 때까지 중지하는 중이고, 받은 글을 남긴 채 중지로 끝난다', async () => {
    const requested = streaming(2);
    requested.answer!.stopRequested = true;
    const { stream, api } = await answering(() => reply(200, requested));
    expect((await screen.findByRole<HTMLButtonElement>('button', { name: '중지하는 중' })).disabled).toBe(true);
    expect(await screen.findByText('여기까지')).not.toBeNull();
    const stopped = answer(2, '여기까지', { state: 'STOPPED', stopRequested: true });
    api.routes[READ] = () => detailReply([question(1), stopped]);
    stream.finished(stopped);
    await screen.findByText('중지했습니다. 끝까지 받은 답변이 아닙니다', { selector: 'li p' });
    expect(screen.queryByText('답변 완료')).toBeNull();
    expect(api.callsTo(STOP)).toHaveLength(1);
  });

  it('완료가 먼저면 늦게 온 중지 응답이 완료를 되돌리지 않는다', async () => {
    let respond!: (response: Response) => void;
    const late = new Promise<Response>((resolve) => (respond = resolve));
    const { stream, api } = await answering(() => late as unknown as Response);
    api.routes[READ] = () => detailReply([question(1), answer(2, '여기까지 다')]);
    stream.finished(answer(2, '여기까지 다'));
    await screen.findByText('답변 완료', { selector: 'li p' });
    const requested = streaming(2, '여기까지');
    requested.answer!.stopRequested = true;
    respond(reply(200, requested));
    await pause();
    expect(screen.getByText('답변 완료', { selector: 'li p' })).not.toBeNull();
    expect(screen.getByText('여기까지 다')).not.toBeNull();
  });
});

describe('화면과 세션을 옮길 때', () => {
  const receiving = async (routes: Routes = {}) => {
    const stream = answerStream();
    const opened = await open({ [SEND]: stream.respond, ...routes }, <Moving />);
    await opened.write('질문 1');
    opened.api.routes[READ] = () => detailReply([question(1), streaming(2)]);
    stream.accepted(question(1), streaming(2));
    stream.delta('안녕');
    await screen.findByText('안녕');
    return { ...opened, stream };
  };
  const aborted = (api: ReturnType<typeof stubApi>) => api.callsTo(SEND)[0].init.signal!.aborted;

  it('다른 화면에 있어도 이어 받고, 캐시가 사라졌어도 돌아오면 받은 글이 모두 보인다', async () => {
    const { api, client, user, stream } = await receiving();
    const leave = () => {
      const event = new Event('beforeunload', { cancelable: true });
      window.dispatchEvent(event);
      return event.defaultPrevented;
    };
    expect(leave()).toBe(true);
    await user.click(screen.getByRole('button', { name: '옮기기' }));
    client.removeQueries({ queryKey: ['conversation'] });
    stream.delta('하세요');
    await pause();
    expect(aborted(api)).toBe(false);
    await user.click(screen.getByRole('button', { name: '옮기기' }));
    await screen.findByRole('button', { name: '답변 중지' });
    expect(screen.queryByText(/서버에 저장된 답변을 확인하고 있습니다/)).toBeNull();
    stream.delta('!');
    await screen.findByText('안녕하세요!');
    stream.finished(answer(2, '안녕하세요!'));
    await screen.findByText('답변 완료', { selector: 'li p' });
    expect(leave()).toBe(false);
    expect(api.callsTo(SEND)).toHaveLength(1);
  });

  it('로그아웃하면 받기를 끊고 쓰던 글을 지운다', async () => {
    const { api, user } = await receiving({ [LOGOUT]: () => reply(204), [PUSH]: () => reply(200, { items: [], applicationServerKey: null }) });
    fireEvent.change(await box(), { target: { value: '쓰던 글' } });
    expect(localStorage.length).toBe(1);
    await user.click(screen.getByRole('button', { name: '로그아웃' }));
    await loginScreen();
    expect(aborted(api)).toBe(true);
    expect(localStorage.length).toBe(0);
    expect(api.callsTo(SEND)).toHaveLength(1);
  });

  it('로그아웃을 누르면 요청과 이은 조회가 모두 실패해도 쓰던 글이 남지 않는다', async () => {
    const { api, user } = await open({ [LOGOUT]: networkError });
    fireEvent.change(await box(), { target: { value: '쓰던 글' } });
    api.routes[SESSION] = networkError;
    await user.click(screen.getByRole('button', { name: '로그아웃' }));
    expect(localStorage.length).toBe(0);
    await screen.findByText(/로그아웃하지 못했습니다/, {}, { timeout: 4000 });
    expect([(await box()).value, localStorage.length]).toEqual(['', 0]);
  });

  it('기기 목록에서 다른 기기를 끊으면 쓰던 글이 남고, 지금 이 기기를 로그아웃하면 지운다', async () => {
    const device = (sessionId: string, current: boolean, createdAt: string) => ({
      sessionId,
      current,
      createdAt,
      expiresAt: '2026-10-02T03:04:05Z',
      mfaVerified: false,
      userAgent: null,
      clientAddress: null,
    });
    localStorage.setItem(DRAFT, JSON.stringify({ text: '쓰던 글', sent: null }));
    stubApi({
      [SESSION]: member,
      [PUSH]: () => reply(200, { items: [], applicationServerKey: null }),
      'GET /api/v1/auth/sessions': () => reply(200, { items: [device('s1', true, '2026-10-01T03:04:05Z'), device('s2', false, '2026-10-01T04:04:05Z')] }),
      'DELETE /api/v1/auth/sessions/s1': networkError,
      'DELETE /api/v1/auth/sessions/s2': () => reply(204),
    });
    const { user } = renderApp(<DeviceList />);
    const end = async (name: RegExp) => {
      await user.click(await screen.findByRole('button', { name }));
      await user.click(within(screen.getByRole('group')).getByRole('button', { name }));
    };
    await end(/에 로그인한 기기 로그아웃/);
    await waitFor(() => expect(screen.queryByRole('group')).toBeNull());
    expect(localStorage.length).toBe(1);
    await end(/^지금 이 기기 로그아웃/);
    await screen.findByRole('alert');
    expect(localStorage.length).toBe(0);
  });

  it('다른 사용자가 2단계 인증을 기다리는 중이어도 앞 사용자의 글을 지운다', async () => {
    localStorage.setItem(DRAFT, JSON.stringify({ text: '앞 사용자의 글', sent: null }));
    const next = session({ userId: 'user-2', loginId: 'second' });
    stubApi({ [SESSION]: () => reply(200, { ...next, mfa: { enrolled: true, pending: true, verifiedAt: null } }) });
    renderApp(<ConversationView />);
    await screen.findByText('second');
    await waitFor(() => expect(localStorage.length).toBe(0));
  });

  it('세션이 만료되면 받기를 끊지만 쓰던 글은 남긴다', async () => {
    const { api } = await receiving();
    fireEvent.change(await box(), { target: { value: '쓰던 글' } });
    api.routes[SESSION] = () => failure(401, 'AUTHENTICATION_REQUIRED');
    fireEvent(window, new Event('visibilitychange'));
    await loginScreen();
    expect(aborted(api)).toBe(true);
    expect(JSON.parse(localStorage.getItem(DRAFT)!)).toMatchObject({ text: '쓰던 글' });
  });

  it('보내기가 401 이면 다시 보내지 않고 로그인 화면으로 가며 글을 남긴다', async () => {
    const { api, write } = await open({ [SEND]: () => failure(401, 'AUTHENTICATION_REQUIRED') });
    api.routes[SESSION] = () => failure(401, 'AUTHENTICATION_REQUIRED');
    await write('질문');
    await loginScreen();
    expect(api.callsTo(SEND)).toHaveLength(1);
    expect(JSON.parse(localStorage.getItem(DRAFT)!)).toEqual({ text: '질문', sent: { text: '질문', key: keyOf(api.callsTo(SEND)[0]) } });
  });

  it('다른 사용자가 로그인하면 앞 사용자의 글을 지우고 받기를 끊는다', async () => {
    const { api } = await receiving();
    fireEvent.change(await box(), { target: { value: '쓰던 글' } });
    api.routes[SESSION] = () => reply(200, session({ userId: 'user-2', loginId: 'second', admin: false }));
    fireEvent(window, new Event('visibilitychange'));
    await screen.findByText('second');
    await waitFor(() => expect(localStorage.length).toBe(0));
    expect(aborted(api)).toBe(true);
    // 앞 사용자가 만든 대화다
    await screen.findByText('대화를 만든 사람만 메시지를 보낼 수 있습니다');
    expect(screen.queryByLabelText('메시지')).toBeNull();
  });
});

describe('대화 읽기', () => {
  it('만든 사람이 아니면 입력창과 다시 보내기가 없다', async () => {
    await open({ [READ]: () => detailReply([question(1), answer(2, '', { state: 'FAILED', reason: 'PROVIDER_ERROR' })], { createdBy: 'user-9' }) });
    expect(screen.getByText('대화를 만든 사람만 메시지를 보낼 수 있습니다')).not.toBeNull();
    expect(screen.queryByLabelText('메시지')).toBeNull();
    expect(screen.queryByRole('button', { name: '질문 다시 보내기' })).toBeNull();
  });

  it('다른 기기에서 받는 중이면 2초마다 읽고 끝나면 멈춘다', async () => {
    const { api } = await open({ [READ]: () => detailReply([question(1), streaming(2, '받는')]) });
    api.routes[READ] = () => detailReply([question(1), streaming(2, '받는 글')]);
    await screen.findByText('받는 글', {}, { timeout: 3000 });
    api.routes[READ] = () => detailReply([question(1), answer(2, '받는 글 끝')]);
    await screen.findByText('받는 글 끝', {}, { timeout: 3000 });
    expect(api.callsTo(SEND)).toHaveLength(0);
  }, 10_000);

  it('이전 메시지를 앞에 붙이고, 실패하면 이유를 보인다', async () => {
    const { api, user } = await open({ [READ]: () => detailReply([question(3), answer(4, '답 4')], {}, '3') });
    api.routes[`${READ}?cursor=3`] = () => failure(500, 'INTERNAL_ERROR');
    const older = screen.getByRole('button', { name: '이전 메시지 보기' });
    await user.click(older);
    await screen.findByRole('alert');
    api.routes[`${READ}?cursor=3`] = () => detailReply([question(1), answer(2, '답 2')]);
    await user.click(older);
    await screen.findByText('답 2');
    expect(screen.getAllByRole('listitem').map((item) => /질문 \d$|답 \d/.exec(item.textContent!)?.[0])).toEqual(['질문 1', '답 2', '질문 3', '답 4']);
    expect(screen.queryByRole('button', { name: '이전 메시지 보기' })).toBeNull();
  });

  it('주소가 틀리거나 없는 대화면 이유를 보인다', async () => {
    stubApi({ [SESSION]: member, [READ]: () => failure(404, 'RESOURCE_NOT_FOUND') });
    renderApp(<ConversationView />);
    expect((await screen.findByRole('alert')).textContent).toContain('찾을 수 없습니다');
  });

  it('제목이 없으면 그렇게 적고, 콘텐츠 제목과 빼고 보낸 메시지 수와 시험용 답변을 알린다', async () => {
    const fake = answer(2, '답', { provider: 'FAKE', model: 'fake-text-1', omittedMessages: 3 });
    stubApi({
      [SESSION]: () => reply(200, session()),
      [READ]: () => detailReply([question(1), fake], { title: null, contentId: CONTENT_ID }),
      [`GET /api/v1/contents/${CONTENT_ID}`]: () => reply(200, { topic: { title: '거북선' } }),
    });
    renderApp(<ConversationView />);
    await screen.findByRole('heading', { name: '제목 없는 대화' });
    await screen.findByText('거북선');
    expect(screen.getByText(/앞 메시지 3개는/)).not.toBeNull();
    expect(screen.getByText('시험용 답변. GPT 가 아닙니다')).not.toBeNull();
    expect(screen.getByText(/시험용 공급사를 쓰고 있습니다/)).not.toBeNull();
  });

  it('사람이 가져온 답변은 가져온 곳을 적고, 모르는 값을 지어내지 않는다', async () => {
    const imported = answer(2, '가져온 답', { provider: null, model: null, omittedMessages: null, importedFrom: 'GEMINI' });
    stubApi({ [SESSION]: member, [READ]: () => detailReply([question(1), imported]) });
    renderApp(<ConversationView />);
    await screen.findByText('사람이 Gemini 에서 가져온 답변');
    expect(screen.getByText('가져온 답')).not.toBeNull();
    expect(screen.queryByText(/앞 메시지 .*개는/)).toBeNull();
    expect(screen.queryByText(/null|시험용/)).toBeNull();
  });

  it.each([
    ['CONNECTED', 'ChatGPT 연결됨'],
    ['RELOGIN_REQUIRED', 'ChatGPT 에 다시 로그인해야 합니다'],
    ['DISCONNECTED', 'ChatGPT 가 연결되지 않았습니다'],
  ])('관리자에게 연결 상태 %s 를 보인다', async (status, text) => {
    await open({ [SESSION]: () => reply(200, session()), [CHATGPT]: () => reply(200, { status }) });
    await screen.findByText(text);
    expect(screen.getByRole('link', { name: '연결 관리' }).getAttribute('href')).toBe('/connections');
  });

  it.each([
    [1, true],
    [25, false],
  ])('관리자가 아니면 연결을 묻지 않고, 한도로 끝난 마지막 답변은 %s시간 전이면 지난 일로 알린다: %s', async (hours, told) => {
    const finishedAt = new Date(Date.now() - hours * 3_600_000).toISOString();
    const limited = answer(2, '', { state: 'FAILED', reason: 'LIMIT_REACHED', finishedAt });
    const { api } = await open({ [READ]: () => detailReply([question(1), limited]) });
    expect(screen.queryByText(/^마지막 답변이 GPT 사용 한도에 닿아 끝났습니다/) !== null).toBe(told);
    expect(screen.queryByText(/^GPT 사용 한도에 닿았습니다/)).toBeNull();
    expect(api.callsTo(CHATGPT)).toHaveLength(0);
  });

  it('받는 중이던 대화가 404 가 되면 조회를 멈춘다', async () => {
    const { api } = await open({ [READ]: () => detailReply([question(1), streaming(2, '받는')]) });
    api.routes[READ] = () => failure(404, 'RESOURCE_NOT_FOUND');
    await screen.findByRole('alert', {}, { timeout: 3000 });
    const reads = api.callsTo(READ).length;
    await pause(2300);
    expect(api.callsTo(READ)).toHaveLength(reads);
  }, 10_000);
});

describe('키보드와 스크롤', () => {
  it('키보드가 화면을 덮으면 입력창을 그만큼 올리고, 확대한 것은 세지 않는다', async () => {
    const view = Object.assign(new EventTarget(), { height: window.innerHeight, offsetTop: 0, scale: 1 });
    vi.stubGlobal('visualViewport', view);
    await open();
    const bar = (await box()).closest<HTMLElement>('.sticky')!;
    const resize = (values: Partial<typeof view>) =>
      act(() => {
        Object.assign(view, values);
        view.dispatchEvent(new Event('resize'));
      });
    expect(bar.style.bottom).toBe('0px');
    // 맨 아래를 보고 있었으면 덮인 만큼 더 내린다
    Object.defineProperty(document.documentElement, 'scrollHeight', { configurable: true, value: 5000 });
    resize({ height: window.innerHeight - 300 });
    expect(document.documentElement.scrollTop).toBe(5000);
    delete (document.documentElement as { scrollHeight?: number }).scrollHeight;
    expect([bar.style.bottom, bar.style.marginBottom]).toEqual(['300px', 'calc(300px - 1.5rem)']);
    resize({ offsetTop: 120 });
    expect(bar.style.bottom).toBe('180px');
    resize({ height: window.innerHeight / 2, offsetTop: 0, scale: 2 });
    expect(bar.style.bottom).toBe('0px');
  });
});

describe('대화 목록', () => {
  const page = (items: unknown[], nextCursor: string | null = null) => reply(200, { items, nextCursor });
  const content = { contentId: CONTENT_ID, topic: { topicId: 't', title: '거북선' } };
  const CHANNELS = 'GET /api/v1/channels';
  const FILTERED = `${LIST}?contentId=${CONTENT_ID}`;

  async function openList(routes: Routes = {}) {
    search = `id=${CHANNEL_ID}`;
    const api = stubApi({
      [SESSION]: member,
      [CHANNELS]: () => page([]),
      [CONTENTS]: () => page([content]),
      [LIST]: () => page([]),
      [FILTERED]: () => page([]),
      ...routes,
    });
    const { user } = renderApp(<ConversationList />);
    await screen.findByRole('option', { name: '거북선' });
    return { api, user };
  }

  it('제목, 콘텐츠, 메시지 수를 보이고 고른 콘텐츠의 대화만 읽는다', async () => {
    const { user } = await openList({
      [LIST]: () =>
        page([
          conversation({ messageCount: 4, lastMessageAt: '2026-10-01T03:04:05Z' }),
          conversation({ conversationId: 'c2', title: null, contentId: CONTENT_ID }),
          conversation({ conversationId: 'c3', title: '셋째', contentId: 'unknown' }),
        ]),
      [FILTERED]: () => page([conversation({ title: '콘텐츠의 대화', contentId: CONTENT_ID })]),
    });
    const [first, second, third] = (await screen.findAllByRole('listitem')).map((item) => item.textContent);
    expect(first).toMatch(/첫 대화자유 메모메시지 4개, 마지막/);
    expect(second).toBe('제목 없는 대화거북선메시지 0개');
    expect(third).toContain('콘텐츠 대화');
    await user.selectOptions(screen.getByLabelText('콘텐츠'), '거북선');
    await screen.findByText('콘텐츠의 대화');
    expect(screen.queryByText('첫 대화')).toBeNull();
  });

  it('응답을 잃으면 같은 키로 다시 만들고, 콘텐츠를 바꾸면 새 키로 만들어 연다', async () => {
    const { api, user } = await openList({ [CREATE]: networkError });
    await user.click(screen.getByRole('button', { name: '새 자유 메모' }));
    expect((await screen.findByRole('alert')).textContent).toContain('대화는 하나만 만들어집니다');
    expect(api.callsTo(CREATE)).toHaveLength(1);
    await user.click(screen.getByRole('button', { name: '새 자유 메모' }));
    await waitFor(() => expect(api.callsTo(CREATE)).toHaveLength(2));

    api.routes[CREATE] = () => reply(201, conversation({ contentId: CONTENT_ID }));
    await user.selectOptions(screen.getByLabelText('콘텐츠'), '거북선');
    await user.click(screen.getByRole('button', { name: '이 콘텐츠로 새 대화' }));
    await waitFor(() => expect(push).toHaveBeenCalledExactlyOnceWith(`/conversations/view?id=${CONVERSATION_ID}`));
    const [first, second, third] = api.callsTo(CREATE);
    expect(keyOf(second)).toBe(keyOf(first));
    expect(keyOf(third)).not.toBe(keyOf(first));
    expect([first, third].map(({ init }) => JSON.parse(String(init.body)))).toEqual([{ contentId: null }, { contentId: CONTENT_ID }]);
  });

  it('만드는 사이 목록을 떠났으면 늦은 응답이 화면을 옮기지 않는다', async () => {
    let respond!: (response: Response) => void;
    const { api, user } = await openList({ [CREATE]: () => new Promise((resolve) => (respond = resolve)) });
    await user.click(screen.getByRole('button', { name: '새 자유 메모' }));
    await waitFor(() => expect(api.callsTo(CREATE)).toHaveLength(1));
    api.routes[SESSION] = () => failure(401, 'AUTHENTICATION_REQUIRED');
    fireEvent(window, new Event('visibilitychange'));
    await loginScreen();
    respond(reply(201, conversation()));
    await pause();
    expect(push).not.toHaveBeenCalled();
  });

  it('콘텐츠와 대화를 cursor 로 더 읽는다', async () => {
    const { user } = await openList({
      [CONTENTS]: () => page([content], 'c+1'),
      [`${CONTENTS}?cursor=c%2B1`]: () => page([{ contentId: 'later', topic: { title: '세종' } }]),
      [LIST]: () => page([conversation()], 'n1'),
      [`${LIST}?cursor=n1`]: () => page([conversation({ conversationId: 'c2', title: '오래된 대화' })]),
    });
    await user.click(screen.getByRole('button', { name: '콘텐츠 더 불러오기' }));
    await screen.findByRole('option', { name: '세종' });
    await user.click(screen.getByRole('button', { name: '더 보기' }));
    await screen.findByText('오래된 대화');
  });

  it('볼 수 없는 채널이면 이유를 한 번만 보인다', async () => {
    search = `id=${CHANNEL_ID}`;
    const missing = () => failure(404, 'RESOURCE_NOT_FOUND');
    stubApi({ [SESSION]: member, [CHANNELS]: () => page([]), [CONTENTS]: missing, [LIST]: missing });
    renderApp(<ConversationList />);
    await screen.findByRole('alert');
    await pause();
    expect(screen.getAllByRole('alert')).toHaveLength(1);
  });
});
