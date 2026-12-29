import { act, fireEvent, screen, waitFor, within } from '@testing-library/react';
import { useState } from 'react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import type { ProviderConnection, Session } from '@/api/client';
import { ConnectionScreen } from '@/components/connection-screen';
import { failure, networkError, renderApp, reply, session, stubApi } from './helpers';

const SESSION = 'GET /api/v1/auth/session';
const VERIFY = 'POST /api/v1/auth/mfa/verify';
const STATUS = 'GET /api/v1/provider-connections/chatgpt';
const DISCONNECT = 'DELETE /api/v1/provider-connections/chatgpt';
const CONSENT = 'PUT /api/v1/provider-connections/chatgpt/scheduled-use-consent';
const WITHDRAW = 'DELETE /api/v1/provider-connections/chatgpt/scheduled-use-consent';
const START = 'POST /api/v1/provider-connections/chatgpt/sign-in';
const COMPLETE = 'POST /api/v1/provider-connections/chatgpt/sign-in/complete';
const AT = '2026-10-01T03:04:05Z';

const connection = (values: Partial<ProviderConnection> = {}): ProviderConnection => ({
  status: 'CONNECTED',
  connectedAt: AT,
  lastRefreshedAt: null,
  scheduledUseConsentedAt: null,
  remoteRevocation: null,
  ...values,
});
const DISCONNECTED = connection({ status: 'DISCONNECTED', remoteRevocation: 'CONFIRMED' });

const enrolled = (csrfToken = 'csrf-1'): Session => ({
  ...session(),
  csrfToken,
  mfa: { enrolled: true, pending: false, verifiedAt: null },
});
/** `<details>` 도 group 이라 이름으로 고른다. */
const confirmation = { name: / 확인$/ };
const recentMfaRequired = () => failure(403, 'RECENT_MFA_REQUIRED');
const tokenOf = ({ init }: { init: RequestInit }) => (init.headers as Record<string, string>)['X-CSRF-Token'];

/** 상태는 실제 서버처럼 마지막 값을 돌려준다. */
async function open(first: ProviderConnection, routes: Parameters<typeof stubApi>[0] = {}, current: Session = enrolled()) {
  const api = stubApi({
    [SESSION]: () => reply(200, current),
    [STATUS]: () => reply(200, first),
    [VERIFY]: () => {
      api.routes[SESSION] = () => reply(200, enrolled('csrf-2'));
      return reply(200, enrolled('csrf-2'));
    },
    ...routes,
  });
  const { client, user } = renderApp(<ConnectionScreen />);
  await screen.findByRole('heading', { name: 'ChatGPT' });
  const press = async (name: string) => user.click(await screen.findByRole('button', { name }));
  /** 버튼을 누르고 확인 화면에서 한 번 더 누른다. */
  const confirm = async (name: string) => {
    await press(name);
    await user.click(within(screen.getByRole('group', confirmation)).getByRole('button', { name }));
  };
  const enterCode = async (name: string, code = '000001') => {
    await user.type(await screen.findByLabelText('인증 코드'), code);
    await press(`확인하고 ${name}`);
  };
  return { api, client, user, press, confirm, enterCode };
}

/** 서버의 상태도 함께 바꾸고 그 상태로 답한다. */
const changesTo = (api: () => ReturnType<typeof stubApi>, next: ProviderConnection) => () => {
  api().routes[STATUS] = () => reply(200, next);
  return reply(200, next);
};

describe('상태', () => {
  it('관리자가 아니면 요청하지 않고 안내한다', async () => {
    const api = stubApi({ [SESSION]: () => reply(200, session({ admin: false })) });
    renderApp(<ConnectionScreen />);
    await screen.findByText('관리자만 계정 연결을 볼 수 있습니다');
    expect(api.callsTo(STATUS)).toHaveLength(0);
    expect(screen.queryByRole('link', { name: '연결' })).toBeNull();
    screen.getByRole('link', { name: '보안' });
  });

  it('연결한 적이 없으면 로그인할 수 있고, 서버 명령은 접어 두며, 바꾸는 버튼이 없다', async () => {
    await open(connection({ status: 'DISCONNECTED', connectedAt: null }));
    await screen.findByText('연결한 적이 없습니다');
    screen.getByRole('button', { name: 'ChatGPT 연결' });
    const command = screen.getByText('java -jar api.jar chatgpt login --login-id <관리자 로그인 ID>');
    expect(command.closest('details')?.open).toBe(false);
    screen.getByText('연결된 상태에서만 켤 수 있습니다.');
    expect(screen.queryByRole('button', { name: /토큰|동의|해제/ })).toBeNull();
  });

  it('다시 로그인해야 하면 남은 동의를 끌 수 있고 켤 수는 없다', async () => {
    const stale = connection({ status: 'RELOGIN_REQUIRED', scheduledUseConsentedAt: AT });
    const app = await open(stale, { [WITHDRAW]: changesTo(() => app.api, { ...stale, scheduledUseConsentedAt: null }) });
    await screen.findByText(/^다시 로그인해야 합니다/);
    await app.confirm('예약 작업 동의 끄기');
    await screen.findByText('꺼짐');
    expect(screen.queryByRole('button', { name: '예약 작업 동의 켜기' })).toBeNull();
    screen.getByRole('button', { name: 'ChatGPT 연결 해제' });
  });

  it('상태를 읽지 못하면 이유와 다시 시도를 보인다', async () => {
    const { api, press } = await open(connection(), { [STATUS]: () => failure(403, 'CHANNEL_ACCESS_DENIED') });
    expect((await screen.findByRole('alert')).textContent).toContain('CHANNEL_ACCESS_DENIED');
    api.routes[STATUS] = () => reply(200, connection());
    await press('다시 시도');
    await screen.findByText('연결됨');
  });
});

describe('해제와 재인증', () => {
  it('확인받은 해제를 재인증 뒤 새 토큰으로 한 번만 이어서 보낸다', async () => {
    const app = await open(connection(), { [DISCONNECT]: recentMfaRequired });
    const { api, client, press, confirm, enterCode } = app;
    await press('ChatGPT 연결 해제');
    screen.getByText('예약 작업 동의가 꺼집니다.');
    expect(api.callsTo(DISCONNECT)).toHaveLength(0);
    await press('취소');
    await confirm('ChatGPT 연결 해제');
    await screen.findByText(/아직 바뀐 것이 없습니다/);
    expect(api.callsTo(VERIFY)).toHaveLength(0);

    api.routes[DISCONNECT] = changesTo(() => api, DISCONNECTED);
    await enterCode('ChatGPT 연결 해제');
    await screen.findByText('연결을 해제했습니다');
    expect(api.callsTo(DISCONNECT).map(tokenOf)).toEqual(['csrf-1', 'csrf-2']);
    expect(api.callsTo(VERIFY)).toHaveLength(1);
    expect(screen.queryByRole('group', confirmation)).toBeNull();
    const cached = JSON.stringify([
      client.getQueryCache().getAll().map(({ state }) => state),
      client.getMutationCache().getAll().map(({ state }) => state),
    ]);
    expect(cached.includes('000001')).toBe(false);
  });

  it('이어 보낸 것도 재인증이 필요하면 코드를 다시 받을 때까지 보내지 않는다', async () => {
    const { api, confirm, enterCode } = await open(connection(), { [DISCONNECT]: recentMfaRequired });
    await confirm('ChatGPT 연결 해제');
    await enterCode('ChatGPT 연결 해제');
    await waitFor(() => expect(api.callsTo(DISCONNECT)).toHaveLength(2));
    await new Promise((done) => setTimeout(done, 20));
    expect(api.callsTo(DISCONNECT)).toHaveLength(2);
    expect(api.callsTo(VERIFY)).toHaveLength(1);
    expect(screen.getByLabelText<HTMLInputElement>('인증 코드').value).toBe('');
  });

  it('틀린 코드면 이어 보내지 않고, 취소하면 닫는다', async () => {
    const { api, press, confirm, enterCode } = await open(connection(), {
      [DISCONNECT]: recentMfaRequired,
      [VERIFY]: () => failure(422, 'UNPROCESSABLE_REQUEST', [{ path: '/code', reason: '틀린 코드' }]),
    });
    await confirm('ChatGPT 연결 해제');
    await enterCode('ChatGPT 연결 해제');
    await screen.findByRole('alert');
    await press('취소');
    expect(screen.queryByLabelText('인증 코드')).toBeNull();
    expect(api.callsTo(DISCONNECT)).toHaveLength(1);
    screen.getByText('연결됨');
  });

  it('2단계 인증을 켜지 않았으면 코드 대신 보안 화면으로 안내한다', async () => {
    const { confirm } = await open(connection(), { [DISCONNECT]: recentMfaRequired }, session());
    await confirm('ChatGPT 연결 해제');
    const link = await screen.findByRole('link', { name: '2단계 인증 켜기' });
    expect(link.getAttribute('href')).toBe('/security');
    expect(screen.queryByLabelText('인증 코드')).toBeNull();
  });

  it('재인증 응답을 잃으면 이어 보내지 않고, 다시 누르면 새 토큰으로 보낸다', async () => {
    const { api, user, confirm, enterCode } = await open(connection(), { [DISCONNECT]: recentMfaRequired, [VERIFY]: networkError });
    await confirm('ChatGPT 연결 해제');
    await screen.findByLabelText('인증 코드');
    api.routes[SESSION] = () => reply(200, enrolled('csrf-2'));
    await enterCode('ChatGPT 연결 해제');
    expect((await screen.findByRole('alert')).textContent).toContain('실행하지 않았습니다');
    expect(api.callsTo(DISCONNECT)).toHaveLength(1);

    api.routes[DISCONNECT] = changesTo(() => api, DISCONNECTED);
    await user.click(within(screen.getByRole('group', confirmation)).getByRole('button', { name: 'ChatGPT 연결 해제' }));
    await screen.findByText('연결을 해제했습니다');
    expect(api.callsTo(DISCONNECT).map(tokenOf)).toEqual(['csrf-1', 'csrf-2']);
  });

  it('연달아 눌러도 한 번만 보낸다', async () => {
    const { api, press } = await open(connection(), { [DISCONNECT]: () => new Promise(() => {}) });
    await press('ChatGPT 연결 해제');
    const button = within(screen.getByRole('group', confirmation)).getByRole('button', { name: 'ChatGPT 연결 해제' });
    // 두 번째 누름이 다시 그리기 전에 온다
    act(() => {
      button.click();
      button.click();
    });
    expect(api.callsTo(DISCONNECT)).toHaveLength(1);
  });

  it('해제 전에 보낸 조회가 늦게 와도 해제한 상태를 덮지 않는다', async () => {
    const { api, confirm } = await open(connection(), { [DISCONNECT]: () => reply(200, DISCONNECTED) });
    await screen.findByText('연결됨');
    let respondLate: (response: Response) => void = () => {};
    api.routes[STATUS] = () => new Promise((resolve) => (respondLate = resolve));
    fireEvent(window, new Event('visibilitychange'));
    await waitFor(() => expect(api.callsTo(STATUS)).toHaveLength(2));
    await confirm('ChatGPT 연결 해제');
    await screen.findByText('연결을 해제했습니다');
    respondLate(reply(200, connection()));
    await new Promise((done) => setTimeout(done, 20));
    screen.getByText('연결을 해제했습니다');
  });

  it.each([
    ['500', () => failure(500, 'INTERNAL_ERROR')],
    ['응답 유실', networkError],
  ])('%s 이면 상태를 다시 읽고, 남은 토큰을 다시 지울 수 있다', async (_, answer) => {
    const { api, confirm } = await open(connection(), { [DISCONNECT]: answer });
    await screen.findByText('연결됨');
    api.routes[STATUS] = () => reply(200, DISCONNECTED);
    await confirm('ChatGPT 연결 해제');
    await screen.findByText('연결을 해제했습니다');
    expect(screen.getByRole('alert').textContent).toContain('토큰이 남았을 수 있습니다');
    expect(api.callsTo(DISCONNECT)).toHaveLength(1);

    api.routes[DISCONNECT] = () => reply(200, DISCONNECTED);
    // 상태가 바뀌었으므로 앞의 확인을 이어 쓰지 않는다
    expect(screen.queryByRole('group', confirmation)).toBeNull();
    await confirm('남은 토큰 지우기');
    await waitFor(() => expect(screen.queryByRole('alert')).toBeNull());
  });

  it('원격 해지를 확인하지 못했으면, 다시 읽은 상태에 없어도 직접 끊으라고 알린다', async () => {
    const { api, confirm } = await open(connection(), {
      [DISCONNECT]: () => reply(200, { ...DISCONNECTED, remoteRevocation: 'UNCONFIRMED' }),
    });
    await screen.findByText('연결됨');
    api.routes[STATUS] = () => reply(200, DISCONNECTED);
    await confirm('ChatGPT 연결 해제');
    await screen.findByText(/ChatGPT 설정에서 이 앱의 연결을 직접 끊으세요/);
    const reads = api.callsTo(STATUS).length;
    fireEvent(window, new Event('visibilitychange'));
    await waitFor(() => expect(api.callsTo(STATUS)).toHaveLength(reads + 1));
    await new Promise((done) => setTimeout(done, 20));
    screen.getByText(/ChatGPT 설정에서 이 앱의 연결을 직접 끊으세요/);

    // 토큰은 이미 지워져 서버는 저장된 연결의 결과로 답한다. 확인된 것이 아니므로 안내를 남긴다
    api.routes[DISCONNECT] = () => reply(200, DISCONNECTED);
    await confirm('남은 토큰 지우기');
    await waitFor(() => expect(screen.queryByRole('group', confirmation)).toBeNull());
    screen.getByText(/ChatGPT 설정에서 이 앱의 연결을 직접 끊으세요/);
  });

  const RECONNECTED = connection({ connectedAt: '2026-10-02T03:04:05Z' });

  it('코드를 적는 사이 새로 연결된 것을 읽으면 앞의 확인을 버린다', async () => {
    const { api, confirm } = await open(DISCONNECTED, { [DISCONNECT]: recentMfaRequired });
    await confirm('남은 토큰 지우기');
    await screen.findByLabelText('인증 코드');
    api.routes[STATUS] = () => reply(200, RECONNECTED);
    fireEvent(window, new Event('visibilitychange'));
    await screen.findByText('연결됨');
    expect(screen.queryByLabelText('인증 코드')).toBeNull();
    screen.getByRole('button', { name: 'ChatGPT 연결 해제' });
    expect(api.callsTo(DISCONNECT)).toHaveLength(1);
  });

  it('새로 연결된 것을 아직 모르면 코드를 확인한 뒤 다시 읽어 보고 보내지 않는다', async () => {
    const { api, confirm, enterCode } = await open(DISCONNECTED, { [DISCONNECT]: recentMfaRequired });
    await confirm('남은 토큰 지우기');
    await screen.findByLabelText('인증 코드');
    api.routes[STATUS] = () => reply(200, RECONNECTED);
    await enterCode('남은 토큰 지우기');
    expect((await screen.findByRole('alert')).textContent).toContain('그사이 상태가 바뀌어 실행하지 않았습니다');
    await screen.findByText('연결됨');
    expect(api.callsTo(DISCONNECT)).toHaveLength(1);
  });

  it('코드를 확인한 뒤 상태를 읽지 못하면 보내지 않는다', async () => {
    const { api, confirm, enterCode } = await open(connection(), { [DISCONNECT]: recentMfaRequired });
    await confirm('ChatGPT 연결 해제');
    await screen.findByLabelText('인증 코드');
    api.routes[STATUS] = networkError;
    await enterCode('ChatGPT 연결 해제');
    // 조회는 응답이 없으면 한 번 자동으로 다시 묻는다
    await screen.findByText(/지금 상태를 읽지 못해 실행하지 않았습니다/, {}, { timeout: 3000 });
    expect(api.callsTo(DISCONNECT)).toHaveLength(1);
  });

  it('코드를 확인하는 사이 화면을 떠나면 보내지 않는다', async () => {
    let verified: (response: Response) => void = () => {};
    const api = stubApi({
      [SESSION]: () => reply(200, enrolled()),
      [STATUS]: () => reply(200, connection()),
      [DISCONNECT]: recentMfaRequired,
      [VERIFY]: () => new Promise((resolve) => (verified = resolve)),
    });
    function App() {
      const [left, setLeft] = useState(false);
      return left ? <p>다른 화면</p> : <><ConnectionScreen /><button onClick={() => setLeft(true)}>떠나기</button></>;
    }
    const { user } = renderApp(<App />);
    await user.click(await screen.findByRole('button', { name: 'ChatGPT 연결 해제' }));
    await user.click(screen.getByRole('button', { name: 'ChatGPT 연결 해제' }));
    await user.type(await screen.findByLabelText('인증 코드'), '000001');
    await user.click(screen.getByRole('button', { name: '확인하고 ChatGPT 연결 해제' }));
    await user.click(screen.getByRole('button', { name: '떠나기' }));
    api.routes[SESSION] = () => reply(200, enrolled('csrf-2'));
    verified(reply(200, enrolled('csrf-2')));
    await act(() => new Promise((done) => setTimeout(done, 50)));
    screen.getByText('다른 화면');
    expect(api.callsTo(DISCONNECT)).toHaveLength(1);
  });

  it('누른 버튼이 사라져도 초점을 다음 단계로 옮기고, 닫으면 여는 버튼으로 돌려준다', async () => {
    const { api, press, confirm, enterCode } = await open(connection(), { [DISCONNECT]: recentMfaRequired });
    await press('ChatGPT 연결 해제');
    expect(document.activeElement).toBe(screen.getByRole('group', { name: 'ChatGPT 연결 해제 확인' }));
    await press('취소');
    expect(document.activeElement).toBe(screen.getByRole('button', { name: 'ChatGPT 연결 해제' }));
    await confirm('ChatGPT 연결 해제');
    await screen.findByLabelText('인증 코드');
    expect(document.activeElement).toBe(screen.getByRole('group', confirmation));
    api.routes[DISCONNECT] = changesTo(() => api, DISCONNECTED);
    await enterCode('ChatGPT 연결 해제');
    await screen.findByText('연결을 해제했습니다');
    expect(document.activeElement).toBe(screen.getByRole('button', { name: '남은 토큰 지우기' }));
  });
});

describe('예약 작업 동의', () => {
  it('켤 때는 재인증을 거치고, 끌 때는 거치지 않는다', async () => {
    const on = connection({ scheduledUseConsentedAt: AT });
    const { api, confirm, enterCode } = await open(connection(), { [CONSENT]: recentMfaRequired });
    await confirm('예약 작업 동의 켜기');
    await screen.findByLabelText('인증 코드');
    api.routes[CONSENT] = changesTo(() => api, on);
    await enterCode('예약 작업 동의 켜기');
    await screen.findByText(/^켜짐/);

    api.routes[WITHDRAW] = changesTo(() => api, connection());
    await confirm('예약 작업 동의 끄기');
    await screen.findByText('꺼짐');
    expect(api.callsTo(WITHDRAW).map(tokenOf)).toEqual(['csrf-2']);
    expect(api.callsTo(VERIFY)).toHaveLength(1);
  });

  it('연결한 본인이 아니면 그 이유를 말한다', async () => {
    const { confirm } = await open(connection(), { [CONSENT]: () => failure(403, 'CHANNEL_ACCESS_DENIED') });
    await confirm('예약 작업 동의 켜기');
    expect((await screen.findByRole('alert')).textContent).toContain('연결한 본인만 켤 수 있습니다');
  });

  it('그사이 연결이 끊겼으면(422) 상태를 다시 읽고 이유를 남긴다', async () => {
    const { api, confirm } = await open(connection(), {
      [CONSENT]: () => failure(422, 'UNPROCESSABLE_REQUEST', [{ path: '/connection', reason: '연결된 상태가 아닙니다' }]),
    });
    await screen.findByText('연결됨');
    api.routes[STATUS] = () => reply(200, connection({ status: 'RELOGIN_REQUIRED' }));
    await confirm('예약 작업 동의 켜기');
    await screen.findByText(/^다시 로그인해야 합니다/);
    expect(screen.getByRole('alert').textContent).toContain('UNPROCESSABLE_REQUEST');
    expect(screen.queryByRole('button', { name: '예약 작업 동의 켜기' })).toBeNull();
  });
});

describe('로그인', () => {
  afterEach(() => void vi.useRealTimers());

  const NEVER = connection({ status: 'DISCONNECTED', connectedAt: null });
  const SIGN_IN_URL = 'https://login.example/authorize?state=fake-state';
  const CALLBACK = 'http://127.0.0.1:1455/auth/callback?code=fake-code&state=fake-state';
  const FIELD = '주소창에서 복사한 주소';

  const started = (signInUrl = SIGN_IN_URL) =>
    reply(200, { signInUrl, expiresAt: new Date(Date.now() + 5 * 60_000).toISOString() });
  const refused = (...paths: string[]) => () =>
    failure(422, 'UNPROCESSABLE_REQUEST', paths.map((path) => ({ path, reason: `${path} 이유` })));
  const settle = () => act(() => new Promise((done) => setTimeout(done, 20)));

  const field = () => screen.getByLabelText<HTMLInputElement>(FIELD);
  const link = () => screen.getByRole<HTMLAnchorElement>('link', { name: '로그인 페이지 열기' });

  async function openSignIn(routes: Parameters<typeof stubApi>[0] = {}, first = NEVER) {
    const app = await open(first, { [START]: () => started(), ...routes });
    const paste = async (address = CALLBACK) => {
      await app.user.click(await screen.findByLabelText(FIELD));
      await app.user.paste(address);
    };
    const finish = async (address?: string) => {
      await paste(address);
      await app.press('연결 마치기');
    };
    return { ...app, paste, finish };
  }

  it('로그인 페이지를 링크로 열고, 돌아와 붙여넣은 주소로 연결한다', async () => {
    const app = await openSignIn();
    const { api, client, user, press, paste } = app;
    api.routes[COMPLETE] = changesTo(() => api, connection());
    await press('ChatGPT 연결');
    expect(document.activeElement).toBe(await screen.findByRole('heading', { name: 'ChatGPT 로그인' }));
    expect([link().href, link().target, link().rel]).toEqual([SIGN_IN_URL, '_blank', 'noopener noreferrer']);
    expect(document.body.textContent).not.toContain('fake-state');
    // 열리지 않는 것이 정상이라는 말을 떠나기 전에 읽는다
    const expected = screen.getByText(/마지막 페이지는 열리지 않습니다. 정상입니다/);
    expect(expected.compareDocumentPosition(link()) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy();

    const focused: string[] = [];
    const record = ({ target }: FocusEvent) => focused.push((target as HTMLElement).textContent ?? '');
    await paste();
    document.addEventListener('focusin', record);
    await user.keyboard('{Enter}');
    const status = await screen.findByText('연결됨');
    await waitFor(() => expect(document.activeElement).toBe(status));
    document.removeEventListener('focusin', record);
    // 곧 사라질 버튼을 거치지 않는다
    expect(focused).toEqual(['연결됨']);
    expect(screen.queryByLabelText(FIELD)).toBeNull();
    expect(screen.queryByRole('button', { name: /ChatGPT 연결$|붙여넣기/ })).toBeNull();
    expect(screen.queryByRole('alert')).toBeNull();

    const [start] = api.callsTo(START);
    const [complete] = api.callsTo(COMPLETE);
    expect([start, complete].map(tokenOf)).toEqual(['csrf-1', 'csrf-1']);
    expect(start.init.body).toBeUndefined();
    expect(JSON.parse(complete.init.body as string)).toEqual({ callbackUrl: CALLBACK });
    for (const { init } of [start, complete]) expect(Object.keys(init.headers!)).not.toContain('Idempotency-Key');
    const kept = JSON.stringify([
      client.getQueryCache().getAll().map(({ queryKey, state }) => [queryKey, state]),
      client.getMutationCache().getAll().map(({ state }) => state),
      location.href,
      history.state,
    ]);
    expect(/fake-(code|state)/.test(kept)).toBe(false);
  });

  it('다시 로그인해야 하는 상태에서도 시작할 수 있고, 연결돼 있으면 버튼이 없다', async () => {
    const { api } = await openSignIn({}, connection({ status: 'RELOGIN_REQUIRED' }));
    await screen.findByRole('button', { name: 'ChatGPT 연결' });
    api.routes[STATUS] = () => reply(200, connection());
    fireEvent(window, new Event('visibilitychange'));
    await screen.findByText('연결됨');
    expect(screen.queryByRole('button', { name: 'ChatGPT 연결' })).toBeNull();
    expect(screen.queryByText(/서버에서 로그인하기/)).toBeNull();
  });

  it('다른 탭에 다녀오며 상태를 다시 읽어도 붙여넣은 값과 링크가 남는다', async () => {
    const { api, press, paste } = await openSignIn();
    await press('ChatGPT 연결');
    await paste();
    const before = field();
    api.routes[STATUS] = () => reply(200, connection({ status: 'RELOGIN_REQUIRED' }));
    fireEvent(window, new Event('visibilitychange'));
    await screen.findByText(/^다시 로그인해야 합니다/);
    expect(field()).toBe(before);
    expect(before.value).toBe(CALLBACK);
    expect(document.activeElement).toBe(before);
    link();
  });

  it('화면을 떠날 때 붙여넣은 값과 로그인 주소를 지우고 칸은 남겨, 돌아와서 마칠 수 있다', async () => {
    const { api, press, paste, finish } = await openSignIn();
    await press('ChatGPT 연결');
    await paste();
    fireEvent(window, new Event('pagehide'));
    expect(field().value).toBe('');
    expect(screen.queryByRole('link', { name: '로그인 페이지 열기' })).toBeNull();
    expect(document.body.innerHTML).not.toContain('fake-state');
    api.routes[COMPLETE] = changesTo(() => api, connection());
    await finish();
    await screen.findByText('연결됨');
  });

  it('화면이 다시 불러와졌으면 새로 시작하지 않고 붙여넣어 마친다', async () => {
    const { api, press, finish } = await openSignIn();
    api.routes[COMPLETE] = changesTo(() => api, connection());
    await press('이미 로그인했으면 주소 붙여넣기');
    expect(document.activeElement).toBe(screen.getByRole('heading', { name: '로그인 주소 붙여넣기' }));
    expect(screen.queryByRole('link', { name: '로그인 페이지 열기' })).toBeNull();
    expect(screen.queryByRole('timer')).toBeNull();
    await finish();
    await screen.findByText('연결됨');
    expect(api.callsTo(START)).toHaveLength(0);
    expect(api.callsTo(COMPLETE)).toHaveLength(1);
  });

  it.each([
    ['다른 주소(422)', refused('/callbackUrl')],
    ['형식 오류(400)', () => failure(400, 'VALIDATION_FAILED', [{ path: '/callbackUrl', reason: '/callbackUrl 이유' }])],
  ])('%s 는 이유를 보이고 칸을 남겨, 다시 붙여넣어 마친다', async (_, answer) => {
    const { api, press, finish } = await openSignIn({ [COMPLETE]: answer });
    await press('ChatGPT 연결');
    await finish('https://wrong.example/');
    const alert = await screen.findByRole('alert');
    expect(alert.textContent).toContain('/callbackUrl 이유');
    expect(alert.textContent).toContain('주소를 다시 붙여넣으세요.');
    expect(alert.textContent).not.toContain('로그인하지 않아도');
    expect(field().value).toBe('');
    expect(document.activeElement).toBe(field());
    link();
    api.routes[COMPLETE] = changesTo(() => api, connection());
    await finish();
    await screen.findByText('연결됨');
    expect(screen.queryByRole('alert')).toBeNull();
    expect(api.callsTo(START)).toHaveLength(1);
  });

  it('CSRF 토큰이 바뀌었으면 자동으로 다시 보내지 않고, 다시 붙여넣으면 새 토큰으로 보낸다', async () => {
    const { api, press, finish } = await openSignIn({ [COMPLETE]: () => failure(403, 'CSRF_TOKEN_INVALID') });
    await press('ChatGPT 연결');
    await screen.findByLabelText(FIELD);
    api.routes[SESSION] = () => reply(200, enrolled('csrf-2'));
    await finish();
    await screen.findByRole('alert');
    await settle();
    expect(api.callsTo(COMPLETE)).toHaveLength(1);
    api.routes[COMPLETE] = changesTo(() => api, connection());
    await finish();
    await screen.findByText('연결됨');
    expect(api.callsTo(COMPLETE).map(tokenOf)).toEqual(['csrf-1', 'csrf-2']);
  });

  it('남은 시간을 매초 보이고, 지나면 알리되 보내는 것은 막지 않는다', async () => {
    const { api, press, finish } = await openSignIn();
    api.routes[COMPLETE] = changesTo(() => api, connection());
    await screen.findByText('연결한 적이 없습니다');
    vi.useFakeTimers({ now: Date.now(), toFake: ['Date', 'setInterval', 'clearInterval'] });
    await press('ChatGPT 연결');
    expect((await screen.findByRole('timer')).textContent).toBe('5분 0초 남음');
    act(() => void vi.advanceTimersByTime(28_000));
    expect(screen.getByRole('timer').textContent).toBe('4분 32초 남음');
    act(() => void vi.advanceTimersByTime(272_000));
    expect(screen.queryByRole('timer')).toBeNull();
    expect(screen.getByRole('alert').textContent).toBe('시간이 지났습니다. 처음부터 다시 하세요.');
    await finish();
    await screen.findByText('연결됨');
  });

  it('끝난 로그인이면(/signIn) 단계를 닫고 이유를 남긴 채 상태를 다시 읽고, 새로 시작하면 지운다', async () => {
    const { api, press, finish } = await openSignIn({ [COMPLETE]: refused('/signIn') });
    await press('ChatGPT 연결');
    await screen.findByLabelText(FIELD);
    const reads = api.callsTo(STATUS).length;
    await finish();
    const alert = await screen.findByRole('alert');
    expect(alert.textContent).toContain('/signIn 이유');
    expect(alert.textContent).not.toContain('끊으세요');
    expect(screen.queryByLabelText(FIELD)).toBeNull();
    expect(document.activeElement).toBe(screen.getByRole('button', { name: 'ChatGPT 연결' }));
    // 이미 쓴 주소를 다시 붙여넣게 하지 않는다
    expect(screen.queryByRole('button', { name: /붙여넣기/ })).toBeNull();
    await waitFor(() => expect(api.callsTo(STATUS)).toHaveLength(reads + 1));
    await press('ChatGPT 연결');
    await screen.findByLabelText(FIELD);
    expect(screen.queryByRole('alert')).toBeNull();
  });

  it('그사이 다른 곳에서 연결됐으면(/connection) 버튼이 사라져도 이유가 남는다', async () => {
    const { api, press, finish } = await openSignIn({ [COMPLETE]: refused('/connection') });
    await press('ChatGPT 연결');
    await screen.findByLabelText(FIELD);
    api.routes[STATUS] = () => reply(200, connection());
    await finish();
    await screen.findByText('연결됨');
    expect(screen.getByRole('alert').textContent).toContain('/connection 이유');
    expect(screen.queryByRole('button', { name: 'ChatGPT 연결' })).toBeNull();

    // 해제하면 앞 로그인의 이유는 지난 일이다
    api.routes[STATUS] = () => reply(200, DISCONNECTED);
    fireEvent(window, new Event('visibilitychange'));
    await screen.findByText('연결을 해제했습니다');
    expect(screen.queryByRole('alert')).toBeNull();
    screen.getByRole('button', { name: '이미 로그인했으면 주소 붙여넣기' });
  });

  it('다른 곳에서 연결된 상태면 쓰고 있는 연결까지 끊으라고 하지 않는다', async () => {
    const { api, press, finish } = await openSignIn({ [COMPLETE]: refused('/connection', '/remoteConnection') });
    await press('ChatGPT 연결');
    await screen.findByLabelText(FIELD);
    api.routes[STATUS] = () => reply(200, connection());
    await finish();
    await screen.findByText('연결됨');
    expect(screen.getByRole('alert').textContent).toContain('/remoteConnection 이유');
    expect(screen.queryByText(/이 앱의 연결부터 끊으세요/)).toBeNull();
    screen.getByText(/이 연결도 끊길 수 있습니다/);
  });

  it('새 로그인이 시작되기 전에는 원격 연결을 끊으라는 안내를 지우지 않는다', async () => {
    const { api, press, finish } = await openSignIn({ [COMPLETE]: refused('/signIn', '/remoteConnection') });
    await press('ChatGPT 연결');
    await finish();
    await screen.findByText(/이 앱의 연결부터 끊으세요/);
    api.routes[START] = networkError;
    await press('ChatGPT 연결');
    await screen.findByText(/로그인을 시작하지 못했습니다/);
    screen.getByText(/이 앱의 연결부터 끊으세요/);
    expect(screen.queryByRole('button', { name: /붙여넣기/ })).toBeNull();
    api.routes[START] = () => started();
    await press('ChatGPT 연결');
    await screen.findByLabelText(FIELD);
    expect(screen.queryByRole('alert')).toBeNull();
  });

  it('시작의 응답을 잃은 뒤 다른 곳에서 연결되면 안내를 지우고 초점을 옮기지 않는다', async () => {
    const { api, press } = await openSignIn({ [START]: networkError });
    await press('ChatGPT 연결');
    await screen.findByText(/로그인을 시작하지 못했습니다/);
    (document.activeElement as HTMLElement).blur();
    api.routes[STATUS] = () => reply(200, connection());
    fireEvent(window, new Event('visibilitychange'));
    await screen.findByText('연결됨');
    expect(screen.queryByRole('alert')).toBeNull();
    expect(document.activeElement).toBe(document.body);
  });

  it('권한이 없어졌으면(403) 단계를 닫고 이유를 남긴다', async () => {
    const { press, finish } = await openSignIn({ [COMPLETE]: () => failure(403, 'CHANNEL_ACCESS_DENIED') });
    await press('ChatGPT 연결');
    await finish();
    expect((await screen.findByRole('alert')).textContent).toContain('CHANNEL_ACCESS_DENIED');
    expect(screen.queryByLabelText(FIELD)).toBeNull();
  });

  it.each([['/signIn'], ['/callbackUrl']])('%s 와 함께 /remoteConnection 이 오면 단계를 닫고 ChatGPT 설정에서 끊으라고 알린다', async (path) => {
    const { press, finish } = await openSignIn({ [COMPLETE]: refused(path, '/remoteConnection') });
    await press('ChatGPT 연결');
    await finish();
    await screen.findByText(/ChatGPT 설정에서 이 앱의 연결부터 끊으세요/);
    expect(screen.queryByLabelText(FIELD)).toBeNull();
  });

  it.each([
    ['응답 유실', networkError],
    ['500', () => failure(500, 'INTERNAL_ERROR')],
    ['프록시의 504', () => new Response('Gateway Timeout', { status: 504 })],
    ['읽을 수 없는 200', () => new Response('<html>', { status: 200 })],
  ])('%s 이면 다시 보내지 않고 조회만 하며, 연결된 것을 읽으면 알림이 사라진다', async (_, answer) => {
    const { api, press, finish } = await openSignIn({ [COMPLETE]: answer });
    await press('ChatGPT 연결');
    await screen.findByLabelText(FIELD);
    const reads = api.callsTo(STATUS).length;
    await finish();
    expect((await screen.findByRole('alert')).textContent).toContain('서버가 처리하고 있을 수 있으니');
    expect(screen.queryByLabelText(FIELD)).toBeNull();
    await waitFor(() => expect(api.callsTo(STATUS)).toHaveLength(reads + 1));
    await settle();
    screen.getByRole('alert');

    api.routes[STATUS] = () => reply(200, connection());
    await press('연결 상태 다시 확인');
    const status = await screen.findByText('연결됨');
    expect(screen.queryByRole('alert')).toBeNull();
    await waitFor(() => expect(document.activeElement).toBe(status));
    expect(api.callsTo(COMPLETE)).toHaveLength(1);
    expect(api.callsTo(START)).toHaveLength(1);
  });

  it('시작하지 못하면 이유를 보이고 상태를 다시 읽으며, 다시 누를 수 있다', async () => {
    const { api, press } = await openSignIn({ [START]: refused('/signIn') });
    await screen.findByText('연결한 적이 없습니다');
    await press('ChatGPT 연결');
    expect((await screen.findByRole('alert')).textContent).toContain('/signIn 이유');
    await waitFor(() => expect(api.callsTo(STATUS)).toHaveLength(2));
    api.routes[START] = networkError;
    await press('ChatGPT 연결');
    await screen.findByText('로그인을 시작하지 못했습니다. ChatGPT 연결을 다시 누르세요.');
    api.routes[START] = () => started();
    await press('ChatGPT 연결');
    await screen.findByLabelText(FIELD);
    expect(screen.queryByRole('alert')).toBeNull();
  });

  it('시작과 마치기를 연달아 눌러도 한 번씩만 보내고, 보내는 동안 다시 시작하지 못한다', async () => {
    let answerStart: (response: Response) => void = () => {};
    const { api, paste } = await openSignIn({
      [START]: () => new Promise((resolve) => (answerStart = resolve)),
      [COMPLETE]: () => new Promise(() => {}),
    });
    const begin = await screen.findByRole('button', { name: 'ChatGPT 연결' });
    act(() => {
      begin.click();
      begin.click();
    });
    expect(api.callsTo(START)).toHaveLength(1);
    await act(async () => answerStart(started()));
    await paste();
    const submit = screen.getByRole('button', { name: '연결 마치기' });
    const restart = screen.getByRole<HTMLButtonElement>('button', { name: '처음부터 다시' });
    act(() => {
      submit.click();
      submit.click();
      restart.click();
    });
    expect(api.callsTo(COMPLETE)).toHaveLength(1);
    expect(api.callsTo(START)).toHaveLength(1);
    expect(restart.disabled).toBe(true);
  });

  it('처음부터 다시 하면 새 주소를 받고, 취소하면 지우고 여는 버튼으로 초점을 돌려준다', async () => {
    const { api, press, paste } = await openSignIn();
    await press('ChatGPT 연결');
    await paste();
    api.routes[START] = () => started('https://login.example/authorize?state=second');
    await press('처음부터 다시');
    await waitFor(() => expect(link().href).toBe('https://login.example/authorize?state=second'));
    expect(field().value).toBe('');
    expect(document.activeElement).toBe(screen.getByRole('heading', { name: 'ChatGPT 로그인' }));
    await paste();
    await press('취소');
    expect(screen.queryByLabelText(FIELD)).toBeNull();
    expect(document.activeElement).toBe(screen.getByRole('button', { name: 'ChatGPT 연결' }));
    await press('이미 로그인했으면 주소 붙여넣기');
    expect(field().value).toBe('');
    expect(api.callsTo(COMPLETE)).toHaveLength(0);
  });

  it('다른 곳에서 연결을 마치면 단계를 닫고, 해제한 뒤에 다시 열리지 않는다', async () => {
    const { api, press, confirm } = await openSignIn();
    await press('ChatGPT 연결');
    await screen.findByLabelText(FIELD);
    api.routes[STATUS] = () => reply(200, connection());
    fireEvent(window, new Event('visibilitychange'));
    await screen.findByText('연결됨');
    expect(screen.queryByLabelText(FIELD)).toBeNull();
    api.routes[DISCONNECT] = changesTo(() => api, DISCONNECTED);
    await confirm('ChatGPT 연결 해제');
    await screen.findByText('연결을 해제했습니다');
    expect(screen.queryByLabelText(FIELD)).toBeNull();
    screen.getByRole('button', { name: 'ChatGPT 연결' });
  });
});
