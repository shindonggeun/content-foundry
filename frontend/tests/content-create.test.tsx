import { act, fireEvent, screen, waitFor } from '@testing-library/react';
import { useState } from 'react';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import { ContentForm } from '@/components/content-form';
import { content, CONTENT_ID, topic, TOPIC_ID } from './content-helpers';
import { CHANNEL_ID, channel, failure, loginScreen, networkError, renderApp, reply, session, stubApi } from './helpers';

let search = '';
const replace = vi.fn();
vi.mock('next/navigation', () => ({
  usePathname: () => '/',
  useSearchParams: () => new URLSearchParams(search),
  useRouter: () => ({ replace }),
}));
beforeEach(() => {
  search = `channel=${CHANNEL_ID}`;
  replace.mockClear();
});

const SESSION = 'GET /api/v1/auth/session';
const TOPIC = `POST /api/v1/channels/${CHANNEL_ID}/topics`;
const CONTENT = `POST /api/v1/topics/${TOPIC_ID}/contents`;
const TITLE = '한글은 누가 만들었나';
const KEY = /^[0-9a-f]{32}$/;

const topicMade = () => reply(201, topic());
const contentMade = () => reply(201, content(TITLE));

function Moving() {
  const [away, setAway] = useState(false);
  return (
    <>
      <button type="button" onClick={() => setAway(!away)}>
        화면 전환
      </button>
      {!away && <ContentForm />}
    </>
  );
}

async function open(routes: Parameters<typeof stubApi>[0] = {}) {
  const api = stubApi({
    [SESSION]: () => reply(200, session({ admin: false })),
    'GET /api/v1/channels': () => reply(200, { items: [{ ...channel('history'), channelId: CHANNEL_ID }], nextCursor: null }),
    [TOPIC]: topicMade,
    [CONTENT]: contentMade,
    ...routes,
  });
  const { user, client } = renderApp(<Moving />);
  await screen.findByLabelText('제목');
  const sent = (route: string) =>
    api.callsTo(route).map(({ init }) => ({
      key: (init.headers as Record<string, string>)['Idempotency-Key'],
      csrf: (init.headers as Record<string, string>)['X-CSRF-Token'],
      body: init.body as string | undefined,
    }));
  const press = (name: string) => user.click(screen.getByRole('button', { name }));
  return { api, user, client, sent, press };
}

const box = (label: string) => screen.getByLabelText<HTMLInputElement>(label);
const type = (label: string, value: string) => fireEvent.change(box(label), { target: { value } });
const pause = (ms = 30) => act(() => new Promise((done) => setTimeout(done, ms)));
const warned = () => !window.dispatchEvent(new Event('beforeunload', { cancelable: true }));
const RESEND = '그대로 다시 보내기';
/** 답을 미룬 요청. */
function later() {
  let answer: (response: Response) => void = () => {};
  const respond = () => new Promise<Response>((resolve) => (answer = resolve));
  return { respond, answer: async (response: Response) => act(async () => answer(response)) };
}
const DETAIL = `/contents/view?id=${CONTENT_ID}`;

describe('만들기', () => {
  it('주제를 등록하고 콘텐츠를 만든 뒤 상세로 바꿔 연다', async () => {
    const { client, sent, press } = await open();
    const listKey = ['contents', 'user-1', CHANNEL_ID, 'list', null];
    client.setQueryData(listKey, { pages: [], pageParams: [] });
    type('제목', `  ${TITLE.normalize('NFD')} `);
    type('설명', '첫 줄\n둘째 줄\n');
    expect(warned()).toBe(true);
    await press('만들기');
    await screen.findByRole('heading', { name: '콘텐츠를 만들었습니다' });
    expect(replace.mock.calls).toEqual([[DETAIL]]);
    const [[first], [second]] = [sent(TOPIC), sent(CONTENT)];
    expect(JSON.parse(first.body!)).toEqual({ title: TITLE, brief: '첫 줄\n둘째 줄' });
    expect(second.body).toBeUndefined();
    expect([first.csrf, second.csrf]).toEqual(['csrf-1', 'csrf-1']);
    expect(first.key).toMatch(KEY);
    expect(second.key).toMatch(KEY);
    expect(second.key).not.toBe(first.key);
    expect(client.getQueryData(['content', 'user-1', CONTENT_ID])).toEqual(content(TITLE));
    expect(client.getQueryState(listKey)?.isInvalidated).toBe(true);
    expect(warned()).toBe(false);
  });

  it('다시 그리기 전에 두 번 눌러도 한 번만 보내고 빈 설명은 보내지 않는다', async () => {
    const { sent } = await open();
    type('제목', TITLE);
    type('설명', ' \n ');
    act(() => {
      const button = screen.getByRole('button', { name: '만들기' });
      button.click();
      button.click();
    });
    await waitFor(() => expect(replace).toHaveBeenCalled());
    expect(sent(TOPIC)).toHaveLength(1);
    expect(sent(CONTENT)).toHaveLength(1);
    expect(JSON.parse(sent(TOPIC)[0].body!)).toEqual({ title: TITLE });
  });

  it.each([
    ['제목', '가'.repeat(201), '200자까지 적을 수 있습니다. 지금 201자입니다'],
    ['제목', '한글\t역사', /제어 문자는 쓸 수 없습니다/],
    ['설명', '😀'.repeat(4001), '4000자까지 적을 수 있습니다. 지금 4001자입니다'],
    ['설명', '첫\t줄', /제어 문자는 쓸 수 없습니다/],
  ])('%s 이 틀리면 보내지 않고 그 칸으로 간다', async (label, value, reason) => {
    const { sent, press } = await open();
    type('제목', TITLE);
    type(label, value);
    await press('만들기');
    screen.getByText(reason);
    expect(document.activeElement).toBe(box(label));
    expect(box(label).value).toBe(value);
    expect(sent(TOPIC)).toHaveLength(0);
    type(label, '고침');
    expect(box(label).getAttribute('aria-invalid')).toBe('false');
  });

  it('글자 수는 코드 포인트로 센다', async () => {
    const { sent, press } = await open();
    type('제목', '😀'.repeat(200));
    type('설명', '😀'.repeat(4000));
    await press('만들기');
    await waitFor(() => expect(sent(CONTENT)).toHaveLength(1));
  });

  it('채널 ID 가 아니면 폼을 보이지 않는다', async () => {
    search = 'channel=history';
    stubApi({ [SESSION]: () => reply(200, session()) });
    renderApp(<ContentForm />);
    await screen.findByText('채널을 찾을 수 없습니다. 주소를 확인하세요');
    expect(screen.queryByLabelText('제목')).toBeNull();
  });
});

describe('거절', () => {
  it('아무것도 만들지 않은 거절이면 이유를 칸에 보이고 고칠 수 있다', async () => {
    const { api, sent, press } = await open({
      [TOPIC]: () =>
        failure(400, 'VALIDATION_FAILED', [
          { path: '/title', reason: '제목이 이상합니다' },
          { path: '/brief', reason: '설명이 이상합니다' },
        ]),
    });
    type('제목', TITLE);
    await press('만들기');
    await screen.findByText(/아무것도 만들지 않았습니다/);
    screen.getByText('제목이 이상합니다', { selector: 'form p' });
    screen.getByText('설명이 이상합니다', { selector: 'form p' });
    expect(box('제목').readOnly).toBe(false);
    expect(screen.queryByRole('button', { name: '새로 쓰기' })).toBeNull();

    api.routes[TOPIC] = topicMade;
    type('제목', '고친 제목');
    await press('만들기');
    await waitFor(() => expect(replace).toHaveBeenCalled());
    expect(sent(TOPIC).map(({ body }) => JSON.parse(body!).title)).toEqual([TITLE, '고친 제목']);
  });

  it('권한이 없으면 필요한 역할을 알린다', async () => {
    const { press } = await open({ [TOPIC]: () => failure(403, 'CHANNEL_ACCESS_DENIED') });
    type('제목', TITLE);
    await press('만들기');
    await screen.findByText('콘텐츠는 이 채널의 EDITOR 이상만 만들 수 있습니다.');
    expect(box('제목').readOnly).toBe(false);
  });

  it('보내는 사이 바뀐 토큰으로 콘텐츠를 만든다', async () => {
    const topics = later();
    const { client, sent, press } = await open({ [TOPIC]: topics.respond });
    type('제목', TITLE);
    await press('만들기');
    act(() => client.setQueryData(['session'], { ...session({ admin: false }), csrfToken: 'csrf-2' }));
    await topics.answer(topicMade());
    await waitFor(() => expect(sent(CONTENT)).toHaveLength(1));
    expect(sent(CONTENT)[0].csrf).toBe('csrf-2');
  });

  it('주제를 기다리는 사이 다른 사람이 로그인하면 그 사람 이름으로 만들지 않는다', async () => {
    const topics = later();
    const { client, sent, press } = await open({ [TOPIC]: topics.respond });
    const signIn = (userId: string) => act(() => client.setQueryData(['session'], session({ userId, admin: false })));
    type('제목', TITLE);
    await press('만들기');
    signIn('user-2');
    await topics.answer(topicMade());
    await pause();
    expect(sent(CONTENT)).toHaveLength(0);
    expect(box('제목').value).toBe('');

    signIn('user-1');
    await screen.findByText(/주제는 등록됐고, 콘텐츠는 만들지 못했습니다/);
    await press(RESEND);
    await waitFor(() => expect(replace).toHaveBeenCalledWith(DETAIL));
    expect([sent(TOPIC).length, sent(CONTENT).length]).toEqual([1, 1]);
  });
});

describe('결과를 모를 때', () => {
  it('주제의 응답을 잃으면 글을 잠그고 같은 키와 본문으로만 다시 보낸다', async () => {
    const { api, sent, press } = await open({ [TOPIC]: networkError });
    type('제목', TITLE);
    type('설명', '설명');
    await press('만들기');
    await screen.findByText(/주제가 등록됐는지 확인하지 못했습니다/);
    expect([box('제목').readOnly, box('설명').readOnly]).toEqual([true, true]);
    await pause();
    expect(sent(TOPIC)).toHaveLength(1);

    api.routes[TOPIC] = topicMade;
    await press(RESEND);
    await waitFor(() => expect(replace).toHaveBeenCalledWith(DETAIL));
    expect(sent(TOPIC)).toHaveLength(2);
    expect(sent(TOPIC)[1]).toEqual(sent(TOPIC)[0]);
    expect(sent(CONTENT)).toHaveLength(1);
  });

  it('콘텐츠의 응답을 잃으면 주제를 다시 보내지 않고 같은 키로 콘텐츠만 보낸다', async () => {
    const { api, sent, press } = await open({ [CONTENT]: networkError });
    type('제목', TITLE);
    await press('만들기');
    await screen.findByText(/콘텐츠가 만들어졌는지는 확인하지 못했습니다/);
    api.routes[CONTENT] = contentMade;
    await press(RESEND);
    await waitFor(() => expect(replace).toHaveBeenCalledWith(DETAIL));
    expect(sent(TOPIC)).toHaveLength(1);
    expect(sent(CONTENT)).toHaveLength(2);
    expect(sent(CONTENT)[1].key).toBe(sent(CONTENT)[0].key);
  });

  it('주제만 등록되고 콘텐츠가 거절돼도 글을 고칠 수 없고 콘텐츠만 다시 보낸다', async () => {
    const { sent, press } = await open({ [CONTENT]: () => failure(422, 'UNPROCESSABLE_REQUEST') });
    type('제목', TITLE);
    await press('만들기');
    await screen.findByText(/콘텐츠는 만들지 못했습니다/);
    expect(box('제목').readOnly).toBe(true);
    screen.getByText(/그 주제를 다시 찾는 화면은 아직 없습니다/);
    await press(RESEND);
    await waitFor(() => expect(sent(CONTENT)).toHaveLength(2));
    expect(sent(TOPIC)).toHaveLength(1);
  });

  it.each([
    ['403', () => failure(403, 'CHANNEL_ACCESS_DENIED')],
    ['404', () => failure(404, 'RESOURCE_NOT_FOUND')],
  ])('응답을 잃은 뒤 %s 이 와도 잠금을 풀지 않는다', async (_, refuse) => {
    const { api, sent, press } = await open({ [TOPIC]: networkError });
    type('제목', TITLE);
    await press('만들기');
    await screen.findByText(/확인하지 못했습니다/);
    api.routes[TOPIC] = refuse;
    await press(RESEND);
    await screen.findByText(/HTTP 40/);
    screen.getByText(/주제가 등록됐는지 확인하지 못했습니다/);
    expect(box('제목').readOnly).toBe(true);
    api.routes[TOPIC] = topicMade;
    await press(RESEND);
    await waitFor(() => expect(replace).toHaveBeenCalled());
    expect(new Set(sent(TOPIC).map(({ key }) => key)).size).toBe(1);
  });

  it('세션이 끝나 다시 로그인해도 같은 키로 보낸다', async () => {
    const { api, user, sent, press } = await open({ [CONTENT]: () => failure(401, 'AUTHENTICATION_REQUIRED') });
    type('제목', TITLE);
    api.routes[SESSION] = () => failure(401, 'AUTHENTICATION_REQUIRED');
    await press('만들기');
    await loginScreen();
    api.routes['POST /api/v1/auth/login'] = () => reply(200, session({ admin: false }));
    api.routes[SESSION] = () => reply(200, session({ admin: false }));
    api.routes[CONTENT] = contentMade;
    await user.type(screen.getByLabelText('로그인 ID'), 'operator');
    await user.type(screen.getByLabelText('비밀번호'), 'password');
    await press('로그인');
    await screen.findByLabelText('제목');
    expect(box('제목').value).toBe(TITLE);
    await press(RESEND);
    await waitFor(() => expect(replace).toHaveBeenCalled());
    expect(sent(TOPIC)).toHaveLength(1);
    expect(sent(CONTENT)[1].key).toBe(sent(CONTENT)[0].key);
  });

  it('새로 쓰면 앞 글을 버리고 두 요청 모두 새 키로 보낸다', async () => {
    const { api, sent, press } = await open({ [CONTENT]: networkError });
    type('제목', TITLE);
    await press('만들기');
    await screen.findByText(/확인하지 못했습니다/);
    screen.getByText(/이미 만들어졌을 수 있으니 먼저/);
    await press('새로 쓰기');
    expect([box('제목').value, box('제목').readOnly]).toEqual(['', false]);
    expect(document.activeElement).toBe(box('제목'));
    expect(screen.queryByRole('alert')).toBeNull();
    api.routes[CONTENT] = contentMade;
    type('제목', TITLE);
    await press('만들기');
    await waitFor(() => expect(replace).toHaveBeenCalled());
    for (const route of [TOPIC, CONTENT]) {
      const [first, second] = sent(route).map(({ key }) => key);
      expect(second).toMatch(KEY);
      expect(second).not.toBe(first);
    }
  });

  it('요청 키가 충돌하면 만들어지지 않았다고 하지 않고 다시 보내지 못하게 한다', async () => {
    const { sent, press } = await open({ [TOPIC]: () => failure(409, 'IDEMPOTENCY_CONFLICT') });
    type('제목', TITLE);
    await press('만들기');
    await screen.findByText(/이미 만들어졌을 수 있습니다/);
    expect(screen.queryByText(/아무것도 만들지 않았습니다/)).toBeNull();
    await press(RESEND);
    await pause();
    expect(sent(TOPIC)).toHaveLength(1);
    screen.getByRole('button', { name: '새로 쓰기' });
  });
});

describe('화면을 떠났다 돌아왔을 때', () => {
  it('쓰던 글이 남고, 결과를 모르는 요청은 같은 키로 보낸다', async () => {
    const { api, sent, press } = await open({ [TOPIC]: networkError });
    type('제목', TITLE);
    type('설명', '쓰던 설명');
    await press('화면 전환');
    await press('화면 전환');
    expect([box('제목').value, box('설명').value]).toEqual([TITLE, '쓰던 설명']);
    await press('만들기');
    await screen.findByText(/확인하지 못했습니다/);
    await press('화면 전환');
    await press('화면 전환');
    screen.getByText(/주제가 등록됐는지 확인하지 못했습니다/);
    expect(box('제목').readOnly).toBe(true);
    expect(warned()).toBe(true);
    api.routes[TOPIC] = topicMade;
    await press(RESEND);
    await waitFor(() => expect(replace).toHaveBeenCalled());
    expect(sent(TOPIC)[1]).toEqual(sent(TOPIC)[0]);
  });

  it('떠난 뒤 만들어지면 이동하지 않고, 돌아오면 다음 글을 보낼 때까지 알린다', async () => {
    const contents = later();
    const { api, client, press, sent } = await open({ [CONTENT]: contents.respond });
    const listKey = ['contents', 'user-1', CHANNEL_ID, 'list', null];
    client.setQueryData(listKey, { pages: [], pageParams: [] });
    type('제목', TITLE);
    await press('만들기');
    await waitFor(() => expect(sent(CONTENT)).toHaveLength(1));
    await press('화면 전환');
    await contents.answer(contentMade());
    await waitFor(() => expect(client.getQueryState(listKey)?.isInvalidated).toBe(true));
    expect(replace).not.toHaveBeenCalled();
    await press('화면 전환');
    expect(box('제목').value).toBe('');
    expect(replace).not.toHaveBeenCalled();
    screen.getByText(/앞에서 보낸 글로 콘텐츠를 만들었습니다/);
    expect(screen.getByRole('link', { name: `${TITLE} 상세` }).getAttribute('href')).toBe(DETAIL);
    api.routes[CONTENT] = contentMade;
    type('제목', '다음 글');
    await press('만들기');
    await waitFor(() => expect(replace).toHaveBeenCalledWith(DETAIL));
    expect(screen.queryByText(/앞에서 보낸 글로/)).toBeNull();
  });

  it('떠난 뒤 실패하면 돌아왔을 때 알린다', async () => {
    const topics = later();
    const { press } = await open({ [TOPIC]: topics.respond });
    type('제목', TITLE);
    await press('만들기');
    await press('화면 전환');
    await topics.answer(new Response('Internal Server Error', { status: 500 }));
    await press('화면 전환');
    screen.getByText(/주제가 등록됐는지 확인하지 못했습니다/);
    expect(box('제목').readOnly).toBe(true);
  });

  it('보내는 중에 돌아오면 또 보내지 못하고, 만들어지면 상세를 연다', async () => {
    const topics = later();
    const { press, sent } = await open({ [TOPIC]: topics.respond });
    type('제목', TITLE);
    await press('만들기');
    await press('화면 전환');
    await press('화면 전환');
    expect(box('제목').readOnly).toBe(true);
    expect(screen.queryByRole('button', { name: '새로 쓰기' })).toBeNull();
    await press('만드는 중');
    await topics.answer(topicMade());
    await waitFor(() => expect(replace.mock.calls).toEqual([[DETAIL]]));
    expect(sent(TOPIC)).toHaveLength(1);
    expect(sent(CONTENT)).toHaveLength(1);
  });
});
