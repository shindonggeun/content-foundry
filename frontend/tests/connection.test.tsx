import { act, fireEvent, screen, waitFor, within } from '@testing-library/react';
import { useState } from 'react';
import { describe, expect, it } from 'vitest';
import type { ProviderConnection, Session } from '@/api/client';
import { ConnectionScreen } from '@/components/connection-screen';
import { failure, networkError, renderApp, reply, session, stubApi } from './helpers';

const SESSION = 'GET /api/v1/auth/session';
const VERIFY = 'POST /api/v1/auth/mfa/verify';
const STATUS = 'GET /api/v1/provider-connections/chatgpt';
const DISCONNECT = 'DELETE /api/v1/provider-connections/chatgpt';
const CONSENT = 'PUT /api/v1/provider-connections/chatgpt/scheduled-use-consent';
const WITHDRAW = 'DELETE /api/v1/provider-connections/chatgpt/scheduled-use-consent';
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
    await user.click(within(screen.getByRole('group')).getByRole('button', { name }));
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

  it('연결한 적이 없으면 서버 명령만 안내하고 바꾸는 버튼이 없다', async () => {
    await open(connection({ status: 'DISCONNECTED', connectedAt: null }));
    await screen.findByText('연결한 적이 없습니다');
    screen.getByText('java -jar api.jar chatgpt login --login-id <관리자 로그인 ID>');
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
    expect(screen.queryByRole('group')).toBeNull();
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
    await user.click(within(screen.getByRole('group')).getByRole('button', { name: 'ChatGPT 연결 해제' }));
    await screen.findByText('연결을 해제했습니다');
    expect(api.callsTo(DISCONNECT).map(tokenOf)).toEqual(['csrf-1', 'csrf-2']);
  });

  it('연달아 눌러도 한 번만 보낸다', async () => {
    const { api, press } = await open(connection(), { [DISCONNECT]: () => new Promise(() => {}) });
    await press('ChatGPT 연결 해제');
    const button = within(screen.getByRole('group')).getByRole('button', { name: 'ChatGPT 연결 해제' });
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
    expect(screen.queryByRole('group')).toBeNull();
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
    await waitFor(() => expect(screen.queryByRole('group')).toBeNull());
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
    expect(document.activeElement).toBe(screen.getByRole('group'));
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
