import { act, fireEvent, screen, waitFor } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { ChannelList } from '@/components/channel-list';
import { sessionQuery } from '@/session/session';
import { failure, loginScreen, networkError, page, renderApp, reply, session, stubApi } from './helpers';

const SESSION = 'GET /api/v1/auth/session';
const LOGIN = 'POST /api/v1/auth/login';
const LOGOUT = 'POST /api/v1/auth/logout';
const CHANNELS = 'GET /api/v1/channels';
const unauthenticated = () => failure(401, 'AUTHENTICATION_REQUIRED');
const returnToTab = () => fireEvent(window, new Event('visibilitychange'));

afterEach(() => {
  vi.useRealTimers();
});

describe('로그인', () => {
  it('로그인 전에는 채널을 요청하지 않고, 실패하면 이유를 보여 주고, 성공하면 목록을 연다', async () => {
    const api = stubApi({ [SESSION]: unauthenticated, [LOGIN]: unauthenticated, [CHANNELS]: () => page(['history']) });
    const { user } = renderApp(<ChannelList />);
    await loginScreen();
    expect(screen.queryByText(/세션이 끝났습니다/)).toBeNull();

    const password = screen.getByLabelText<HTMLInputElement>('비밀번호');
    await user.type(screen.getByLabelText('로그인 ID'), 'operator');
    await user.type(password, 'wrong');
    await user.click(screen.getByRole('button', { name: '로그인' }));
    expect((await screen.findByRole('alert')).textContent).toContain('AUTHENTICATION_REQUIRED');
    expect(password.value).toBe('');
    expect(api.callsTo(CHANNELS)).toHaveLength(0);

    api.routes[LOGIN] = () => reply(200, session());
    await user.type(password, 'right');
    await user.click(screen.getByRole('button', { name: '로그인' }));
    await screen.findByText('history');
    expect(JSON.parse(String(api.callsTo(LOGIN)[1].init.body))).toEqual({ loginId: 'operator', password: 'right' });
  });

  it('세션을 읽지 못하면 이유를 보여 주고 다시 시도한다', async () => {
    const api = stubApi({ [SESSION]: networkError, [CHANNELS]: () => page(['history']) });
    const { user } = renderApp(<ChannelList />);
    const retry = await screen.findByRole('button', { name: '다시 시도' }, { timeout: 3000 });
    api.routes[SESSION] = () => reply(200, session());
    await user.click(retry);
    await screen.findByText('history');
  });
});

describe('세션이 끝남', () => {
  it('채널 조회가 401 이면 채널을 지우고 로그인 화면을 보인다', async () => {
    const api = stubApi({ [SESSION]: () => reply(200, session()), [CHANNELS]: () => page(['history'], 'next') });
    const { client, user } = renderApp(<ChannelList />);
    await screen.findByText('history');

    api.routes[`${CHANNELS}?cursor=next`] = unauthenticated;
    await user.click(screen.getByRole('button', { name: '더 보기' }));
    await screen.findByText('세션이 끝났습니다. 다시 로그인하세요');
    expect(screen.queryByText('history')).toBeNull();
    await waitFor(() => expect(client.getQueryCache().findAll({ queryKey: ['channels'] })).toEqual([]));
    // 화면에 있는 목록의 캐시를 먼저 지우면 목록이 첫 쪽을 다시 요청한다
    expect(api.callsTo(CHANNELS)).toHaveLength(1);
  });

  it('끝난 뒤 늦게 온 응답은 캐시를 다시 채우지 않는다', async () => {
    let respondLate: (response: Response) => void = () => {};
    const late = new Promise<Response>((resolve) => (respondLate = resolve));
    const api = stubApi({ [SESSION]: () => reply(200, session()), [CHANNELS]: () => late });
    const { client } = renderApp(<ChannelList />);
    await waitFor(() => expect(api.callsTo(CHANNELS)).toHaveLength(1));

    api.routes[SESSION] = unauthenticated;
    returnToTab();
    await loginScreen();
    expect(api.callsTo(CHANNELS)[0].init.signal?.aborted).toBe(true);
    respondLate(page(['history']));
    await new Promise((done) => setTimeout(done, 20));
    expect(client.getQueryCache().findAll({ queryKey: ['channels'] })).toEqual([]);
  });

  it('다른 탭에서 다른 사용자로 바뀌면 앞 사용자의 채널을 보이지 않는다', async () => {
    const api = stubApi({ [SESSION]: () => reply(200, session()), [CHANNELS]: () => page(['history']) });
    renderApp(<ChannelList />);
    await screen.findByText('history');

    api.routes[SESSION] = () => reply(200, session({ userId: 'user-2', loginId: 'second' }));
    api.routes[CHANNELS] = () => new Promise(() => {});
    returnToTab();
    await screen.findByText('second');
    // 새 사용자의 목록이 아직 오지 않았다. 앞 사용자의 캐시로 채우지 않는다
    expect(screen.queryByText('history')).toBeNull();

    // 앞 사용자의 캐시에 다른 사용자의 목록이 섞였을 수 있어 남기지 않는다
    api.routes[SESSION] = () => reply(200, session());
    returnToTab();
    await screen.findByText('operator');
    expect(screen.queryByText('history')).toBeNull();
  });

  it('다른 사용자로 바뀌면 앞 사용자가 입력하던 내용을 지운다', async () => {
    const api = stubApi({ [SESSION]: () => reply(200, session()) });
    const { user } = renderApp(<input aria-label="메모" />);
    await user.type(await screen.findByLabelText('메모'), '쓰던 내용');
    api.routes[SESSION] = () => reply(200, session({ userId: 'user-2', loginId: 'second' }));
    returnToTab();
    await screen.findByText('second');
    expect(screen.getByLabelText<HTMLInputElement>('메모').value).toBe('');
  });

  it('만료 시각이 되면 세션을 다시 읽는다', async () => {
    const api = stubApi({ [CHANNELS]: () => page(['history']) });
    api.routes[SESSION] = () => {
      api.routes[SESSION] = unauthenticated;
      return reply(200, { ...session(), expiresAt: new Date(Date.now() + 200).toISOString() });
    };
    renderApp(<ChannelList />);
    await screen.findByText('history');
    await screen.findByText('세션이 끝났습니다. 다시 로그인하세요');
  });

  it('만료 시각이 지났는데 API 에 닿지 못하면 채널을 계속 보이지 않는다', async () => {
    const api = stubApi({ [CHANNELS]: () => page(['history']) });
    api.routes[SESSION] = () => {
      api.routes[SESSION] = networkError;
      return reply(200, { ...session(), expiresAt: new Date(Date.now() + 200).toISOString() });
    };
    renderApp(<ChannelList />);
    await screen.findByText('history');
    await screen.findByText('세션이 끝났습니다. 다시 로그인하세요');
    expect(screen.queryByText('history')).toBeNull();
  });

  it('타이머가 만료 시각보다 일찍 울려도 만료 직후에 끝난 것으로 본다', async () => {
    vi.useFakeTimers();
    const expiresAt = Date.now() + 60_000;
    const api = stubApi({ [CHANNELS]: () => page(['history']) });
    api.routes[SESSION] = () => {
      api.routes[SESSION] = networkError;
      return reply(200, { ...session(), expiresAt: new Date(expiresAt).toISOString() });
    };
    const pass = (ms: number) => act(() => vi.advanceTimersByTimeAsync(ms));
    renderApp(<ChannelList />);
    await pass(100);
    // 타이머는 그대로 두고 시계만 1ms 늦춘다. 60초를 채운 타이머에게는 아직 만료 1ms 전이다
    vi.setSystemTime(Date.now() - 1);
    await pass(expiresAt - Date.now());
    expect(screen.queryByText('history')).not.toBeNull();
    await pass(100);
    screen.getByText('세션이 끝났습니다. 다시 로그인하세요');
    expect(screen.queryByText('history')).toBeNull();
  });

  it('만료 직후에 화면이 다시 그려져도 확인을 미루지 않는다', () => {
    vi.useFakeTimers();
    const wait = (expiresIn: number) => {
      const data = { ...session(), expiresAt: new Date(Date.now() + expiresIn).toISOString() };
      return (sessionQuery.refetchInterval as (query: object) => number | false)({ state: { data } });
    };
    expect([1000, 1, 0, -49, -50, -1000].map(wait)).toEqual([1050, 51, 50, 1, 60_000, 60_000]);
  });
});

describe('로그아웃', () => {
  async function signOut(logoutReply: () => Response | Promise<Response>, sessionAfter: () => Response) {
    const api = stubApi({
      [SESSION]: () => reply(200, session()),
      [CHANNELS]: () => page(['history']),
      [LOGOUT]: (init) => {
        expect(init.headers).toEqual({ 'X-CSRF-Token': 'csrf-1' });
        return logoutReply();
      },
    });
    const { user } = renderApp(<ChannelList />);
    await screen.findByText('history');
    api.routes[SESSION] = sessionAfter;
    await user.click(screen.getByRole('button', { name: '로그아웃' }));
    return api;
  }

  it('성공하면 채널을 지우고 로그인 화면을 보인다', async () => {
    await signOut(() => reply(204), unauthenticated);
    await loginScreen();
    expect(screen.queryByText('history')).toBeNull();
    expect(screen.queryByText(/세션이 끝났습니다/)).toBeNull();
  });

  it('로그아웃 전에 보낸 세션 조회가 늦게 와도 화면을 되살리지 않는다', async () => {
    let respondLate: (response: Response) => void = () => {};
    const api = stubApi({
      [SESSION]: () => reply(200, session()),
      [CHANNELS]: () => page(['history']),
      [LOGOUT]: () => reply(204),
    });
    const { user } = renderApp(<ChannelList />);
    await screen.findByText('history');
    api.routes[SESSION] = () => new Promise((resolve) => (respondLate = resolve));
    returnToTab();
    await waitFor(() => expect(api.callsTo(SESSION)).toHaveLength(2));
    await user.click(screen.getByRole('button', { name: '로그아웃' }));
    await loginScreen();
    respondLate(reply(200, session()));
    await new Promise((done) => setTimeout(done, 20));
    await loginScreen();
  });

  it('응답을 잃었고 세션이 살아 있으면 로그아웃된 것처럼 그리지 않는다', async () => {
    await signOut(networkError, () => reply(200, session()));
    expect((await screen.findByRole('alert')).textContent).toContain('로그아웃하지 못했습니다');
    expect(screen.queryByText('history')).not.toBeNull();
  });

  it('응답을 잃었지만 세션이 끝났으면 로그인 화면을 보인다', async () => {
    await signOut(networkError, unauthenticated);
    await loginScreen();
    expect(screen.queryByText('history')).toBeNull();
  });

  it('CSRF 토큰이 바뀌었으면 자동으로 다시 보내지 않고, 새 토큰으로 사람이 다시 누르게 한다', async () => {
    const api = await signOut(
      () => failure(403, 'CSRF_TOKEN_INVALID'),
      () => reply(200, { ...session(), csrfToken: 'csrf-2' }),
    );
    expect((await screen.findByRole('alert')).textContent).toContain('CSRF_TOKEN_INVALID');
    expect(api.callsTo(LOGOUT)).toHaveLength(1);
    api.routes[LOGOUT] = () => reply(204);
    fireEvent.click(screen.getByRole('button', { name: '로그아웃' }));
    await loginScreen();
    expect(api.callsTo(LOGOUT)[1].init.headers).toEqual({ 'X-CSRF-Token': 'csrf-2' });
  });
});
