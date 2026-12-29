import type { QueryClient } from '@tanstack/react-query';
import { fireEvent, screen, waitFor, within } from '@testing-library/react';
import type { UserEvent } from '@testing-library/user-event';
import { describe, expect, it } from 'vitest';
import type { Device, Session } from '@/api/client';
import { ChannelList } from '@/components/channel-list';
import { SecurityScreen } from '@/components/security-screen';
import { failure, loginScreen, networkError, page, renderApp, reply, session, stubApi } from './helpers';

const SESSION = 'GET /api/v1/auth/session';
const LOGIN = 'POST /api/v1/auth/login';
const LOGOUT = 'POST /api/v1/auth/logout';
const CHANNELS = 'GET /api/v1/channels';
const VERIFY = 'POST /api/v1/auth/mfa/verify';
const TOTP = 'POST /api/v1/auth/mfa/totp';
const CONFIRM = 'POST /api/v1/auth/mfa/totp/confirm';
const DISABLE = 'POST /api/v1/auth/mfa/totp/disable';
const REISSUE = 'POST /api/v1/auth/mfa/recovery-codes';
const DEVICES = 'GET /api/v1/auth/sessions';

const SECRET = 'FAKEFAKEFAKEFAKEFAKEFAKEFAKEFAKE';
const OTPAUTH = `otpauth://totp/test:operator?secret=${SECRET}`;
const CODES = Array.from('abcdefghij', (letter) => `fake-code-aaaa-aaa${letter}`);

const OFF = { enrolled: false, pending: false, verifiedAt: null };
const ON = { enrolled: true, pending: false, verifiedAt: '2026-10-01T03:04:05Z' };
const CODE_NEEDED = { enrolled: true, pending: true, verifiedAt: null };
const ENROLLMENT_NEEDED = { enrolled: false, pending: true, verifiedAt: null };

const withMfa = (mfa: Session['mfa'], csrfToken = 'csrf-1', user = {}): Session => ({ ...session(user), mfa, csrfToken });
const unauthenticated = () => failure(401, 'AUTHENTICATION_REQUIRED');
const returnToTab = () => fireEvent(window, new Event('visibilitychange'));
const bodyOf = ({ init }: { init: RequestInit }) => JSON.parse(String(init.body));
const tokenOf = ({ init }: { init: RequestInit }) => (init.headers as Record<string, string>)['X-CSRF-Token'];

const device = (values: Partial<Device> = {}): Device => ({
  sessionId: 'device-1',
  createdAt: '2026-10-01T03:04:05Z',
  expiresAt: '2026-10-01T15:04:05Z',
  current: true,
  mfaVerified: false,
  userAgent: 'Test Browser',
  clientAddress: '192.0.2.1',
  ...values,
});
const devices = (...items: Device[]) => () => reply(200, { items });

function deferred() {
  let respond: (response: Response) => void = () => {};
  const promise = new Promise<Response>((resolve) => (respond = resolve));
  return { handler: () => promise, respond: (response: Response) => respond(response) };
}

/** 비밀값이 쿼리와 mutation 캐시 어디에도 없다. 실패 메시지에 값이 찍히지 않게 참·거짓만 비교한다. */
function expectNotCached(client: QueryClient, ...secrets: string[]) {
  const cached = JSON.stringify([
    client.getQueryCache().getAll().map(({ queryKey, state }) => [queryKey, state]),
    client.getMutationCache().getAll().map(({ state }) => state),
  ]);
  expect(secrets.map((secret) => cached.includes(secret))).toEqual(secrets.map(() => false));
}

const press = async (user: UserEvent, name: string | RegExp) => user.click(await screen.findByRole('button', { name }));
const enterCode = async (user: UserEvent, code: string) =>
  user.type(await screen.findByLabelText(/^(인증 코드|인증 앱의 6자리 코드)$/), code);

describe('2단계 인증이 남은 로그인', () => {
  it('업무 화면 대신 코드를 받고, 틀리면 이유를 보이고, 맞으면 새 토큰으로 연다', async () => {
    const api = stubApi({
      [SESSION]: unauthenticated,
      [LOGIN]: () => reply(200, withMfa(CODE_NEEDED)),
      [VERIFY]: () => failure(422, 'UNPROCESSABLE_REQUEST', [{ path: '/code', reason: '이미 쓴 코드' }]),
      [CHANNELS]: () => page(['history']),
      [LOGOUT]: () => reply(204),
    });
    const { client, user } = renderApp(<ChannelList />);
    await user.type(await screen.findByLabelText('로그인 ID'), 'operator');
    await user.type(screen.getByLabelText('비밀번호'), 'right');
    await user.click(screen.getByRole('button', { name: '로그인' }));

    await screen.findByRole('heading', { name: '2단계 인증' });
    screen.getByText('operator');
    expect(screen.queryByRole('navigation')).toBeNull();
    expect(screen.queryByRole('link')).toBeNull();
    await enterCode(user, '000001');
    await user.click(screen.getByRole('button', { name: '확인' }));
    await screen.findByRole('alert');
    const input = screen.getByLabelText<HTMLInputElement>('인증 코드');
    expect(input.getAttribute('aria-invalid')).toBe('true');
    await waitFor(() => expect(input.value).toBe(''));
    expect(api.callsTo(CHANNELS)).toHaveLength(0);

    api.routes[VERIFY] = () => reply(200, withMfa(ON, 'csrf-2'));
    await enterCode(user, 'abcd-efgh-2345-abcd');
    await user.click(screen.getByRole('button', { name: '확인' }));
    await screen.findByText('history');
    expect(api.callsTo(VERIFY).map(bodyOf)).toEqual([{ code: '000001' }, { code: 'abcd-efgh-2345-abcd' }]);
    expectNotCached(client, '000001', 'abcd-efgh-2345-abcd');

    await user.click(screen.getByRole('button', { name: '로그아웃' }));
    await loginScreen();
    expect(tokenOf(api.callsTo(LOGOUT)[0])).toBe('csrf-2');
  });

  it('코드를 확인하기 전에도 로그아웃할 수 있다', async () => {
    stubApi({ [SESSION]: () => reply(200, withMfa(CODE_NEEDED)), [LOGOUT]: () => reply(204) });
    const { user } = renderApp(<ChannelList />);
    await press(user, '로그아웃');
    await loginScreen();
  });

  it('연달아 제출해도 코드를 한 번만 보낸다', async () => {
    const api = stubApi({ [SESSION]: () => reply(200, withMfa(CODE_NEEDED)), [VERIFY]: () => new Promise(() => {}) });
    const { user } = renderApp(<ChannelList />);
    await enterCode(user, '000001');
    const { form } = screen.getByLabelText<HTMLInputElement>('인증 코드');
    fireEvent.submit(form!);
    fireEvent.submit(form!);
    expect(api.callsTo(VERIFY)).toHaveLength(1);
    // 보내는 동안 적은 값은 응답이 오면 지워진다
    expect(screen.getByLabelText<HTMLInputElement>('인증 코드').readOnly).toBe(true);
  });

  it('쓰던 중에 조회가 MFA_REQUIRED 를 받으면 로그인 화면이 아니라 확인 화면으로 간다', async () => {
    const api = stubApi({ [SESSION]: () => reply(200, session()), [CHANNELS]: () => page(['history'], 'next') });
    const { user } = renderApp(<ChannelList />);
    await screen.findByText('history');
    api.routes[SESSION] = () => reply(200, withMfa(CODE_NEEDED));
    api.routes[`${CHANNELS}?cursor=next`] = () => failure(401, 'MFA_REQUIRED');
    await press(user, '더 보기');
    await screen.findByRole('heading', { name: '2단계 인증' });
    expect(screen.queryByText('history')).toBeNull();
    expect(screen.queryByText(/세션이 끝났습니다/)).toBeNull();
    expect(api.callsTo(SESSION)).toHaveLength(2);
  });

  it('확인 응답을 잃으면 다시 보내지 않고 실제 세션을 따른다', async () => {
    const api = stubApi({
      [SESSION]: () => reply(200, withMfa(CODE_NEEDED)),
      [VERIFY]: networkError,
      [CHANNELS]: () => page(['history']),
    });
    const { user } = renderApp(<ChannelList />);
    await enterCode(user, '000001');
    await press(user, '확인');
    expect((await screen.findByRole('alert')).textContent).toContain('확인됐는지 알 수 없습니다');

    api.routes[SESSION] = () => reply(200, withMfa(ON, 'csrf-2'));
    await enterCode(user, '000002');
    await press(user, '확인');
    await screen.findByText('history');
    expect(api.callsTo(VERIFY)).toHaveLength(2);
  });
});

describe('쿠키가 바뀜', () => {
  async function openDisable(during: Parameters<typeof stubApi>[0]) {
    const api = stubApi({ [SESSION]: () => reply(200, withMfa(ON)), [DEVICES]: devices(device()), ...during });
    const { client, user } = renderApp(<SecurityScreen />);
    await press(user, '2단계 인증 해제');
    await enterCode(user, '000001');
    return { api, client, user };
  }

  it('옛 쿠키로 보낸 조회의 늦은 401 은 새 세션을 끝내지 않고, 그 화면은 다시 읽는다', async () => {
    const late = deferred();
    const { api, user } = await openDisable({ [DEVICES]: late.handler, [DISABLE]: () => reply(200, withMfa(OFF, 'csrf-2')) });
    api.routes[DEVICES] = devices(device({ userAgent: 'After Rotation' }));
    await press(user, '2단계 인증 해제');
    await screen.findByText('After Rotation');
    expect(api.callsTo(DEVICES)[0].init.signal?.aborted).toBe(true);
    late.respond(failure(401, 'AUTHENTICATION_REQUIRED'));
    await new Promise((done) => setTimeout(done, 20));
    screen.getByText('꺼져 있습니다');
  });

  it('결과를 기다리는 사이 온 401 로도 세션을 끝내지 않는다', async () => {
    const answer = deferred();
    const { api, user } = await openDisable({ [DISABLE]: answer.handler });
    await screen.findByText('Test Browser');
    await press(user, '2단계 인증 해제');
    api.routes[DEVICES] = unauthenticated;
    api.routes[SESSION] = unauthenticated;
    returnToTab();
    await screen.findByRole('alert');
    await waitFor(() => expect(api.callsTo(SESSION)).toHaveLength(2));
    expect(screen.queryByRole('heading', { name: /로그인$/ })).toBeNull();

    api.routes[DEVICES] = devices(device({ userAgent: 'After Rotation' }));
    api.routes[SESSION] = () => reply(200, withMfa(OFF, 'csrf-2'));
    answer.respond(reply(200, withMfa(OFF, 'csrf-2')));
    await screen.findByText('After Rotation');
    screen.getByText('꺼져 있습니다');
  });

  it('조회하던 중에 응답을 잃어도 그 화면은 불러오는 중에 멈추지 않는다', async () => {
    const late = deferred();
    const { api, user } = await openDisable({ [DEVICES]: late.handler, [DISABLE]: networkError });
    api.routes[DEVICES] = devices(device({ userAgent: 'After Loss' }));
    await press(user, '2단계 인증 해제');
    await screen.findByText('After Loss');
    expect(api.callsTo(DEVICES)[0].init.signal?.aborted).toBe(true);
  });

  it('기다리는 사이 다른 탭에서 다른 사용자로 바뀌었으면 앞 사용자의 세션으로 되돌리지 않는다', async () => {
    const answer = deferred();
    const { api, user } = await openDisable({ [DISABLE]: answer.handler });
    await press(user, '2단계 인증 해제');
    api.routes[SESSION] = () => reply(200, withMfa(OFF, 'csrf-9', { userId: 'user-2', loginId: 'second' }));
    returnToTab();
    await screen.findByText('second');
    answer.respond(reply(200, withMfa(OFF, 'csrf-2')));
    await new Promise((done) => setTimeout(done, 50));
    screen.getByText('second');
    expect(screen.queryByText('operator')).toBeNull();
  });

  it('응답을 잃은 뒤의 세션 확인이 401 이면 로그인 화면을 보인다', async () => {
    const { api, user } = await openDisable({ [DISABLE]: networkError });
    api.routes[SESSION] = unauthenticated;
    await press(user, '2단계 인증 해제');
    await screen.findByText('세션이 끝났습니다. 다시 로그인하세요');
  });
});

describe('등록', () => {
  async function openCodeStep(confirm: () => Response | Promise<Response>, mfa: Session['mfa'] = OFF) {
    const api = stubApi({
      [SESSION]: () => reply(200, withMfa(mfa)),
      [DEVICES]: devices(device()),
      [CHANNELS]: () => page(['history']),
      [TOTP]: () => reply(200, { secret: SECRET, otpauthUri: OTPAUTH }),
      [CONFIRM]: confirm,
    });
    const app = renderApp(mfa.pending ? <ChannelList /> : <SecurityScreen />);
    if (!mfa.pending) await press(app.user, '2단계 인증 켜기');
    await app.user.type(await screen.findByLabelText('비밀번호'), 'fake-password');
    await press(app.user, '등록 시작');
    await screen.findByText(SECRET.match(/.{4}/g)!.join(' '));
    await enterCode(app.user, '000001');
    return { api, ...app, confirm: () => press(app.user, '확인하고 켜기') };
  }
  const confirmed = (api: ReturnType<typeof stubApi>) => () => {
    api.routes[SESSION] = () => reply(200, withMfa(ON, 'csrf-2'));
    return reply(200, { session: withMfa(ON, 'csrf-2'), recoveryCodes: CODES });
  };
  async function openCodes(mfa: Session['mfa'] = OFF) {
    const step = await openCodeStep(networkError, mfa);
    step.api.routes[CONFIRM] = confirmed(step.api);
    await step.confirm();
    await screen.findByText(CODES[9]);
    return step;
  }

  it('비밀번호, 비밀값, 코드, 복구 코드로 이어지고 어느 값도 캐시에 남지 않는다', async () => {
    const { api, client, user } = await openCodes();
    expect(screen.getAllByRole('listitem').map(({ textContent }) => textContent)).toEqual(CODES);
    expect(bodyOf(api.callsTo(TOTP)[0])).toEqual({ password: 'fake-password' });
    expect(bodyOf(api.callsTo(CONFIRM)[0])).toEqual({ code: '000001' });
    expectNotCached(client, 'fake-password', SECRET, '000001', ...CODES);
    expect(document.body.innerHTML.includes(SECRET)).toBe(false);

    await press(user, '복구 코드 복사');
    await screen.findByText(/^복사했습니다/);
    expect(await navigator.clipboard.readText()).toBe(CODES.join('\n'));

    await press(user, '보관했습니다');
    await screen.findByText('켜져 있습니다');
    expect(screen.queryByText(CODES[0])).toBeNull();
    screen.getByRole('button', { name: '복구 코드 다시 발급' });
  });

  it('인증 앱 링크를 주고, 취소하면 비밀값을 지운다', async () => {
    const { user } = await openCodeStep(networkError);
    expect(screen.getByRole('link', { name: '인증 앱에서 열기' }).getAttribute('href')).toBe(OTPAUTH);
    await press(user, '취소');
    await screen.findByRole('button', { name: '2단계 인증 켜기' });
    expect(document.body.innerHTML.includes(SECRET)).toBe(false);
  });

  it('필수라 등록부터 해야 하면 업무 화면을 그리지 않고, 복구 코드를 보관해야 연다', async () => {
    const { api, user } = await openCodes(ENROLLMENT_NEEDED);
    await new Promise((done) => setTimeout(done, 20));
    screen.getByText(CODES[0]);
    expect(api.callsTo(CHANNELS)).toHaveLength(0);
    await press(user, '보관했습니다');
    await screen.findByText('history');
    expect(screen.queryByText(CODES[0])).toBeNull();
  });

  it('복구 코드는 창에 돌아와 세션을 다시 읽어도 남고, 떠나기 전에 묻는다', async () => {
    const { api } = await openCodes();
    const reads = api.callsTo(SESSION).length;
    returnToTab();
    await waitFor(() => expect(api.callsTo(SESSION)).toHaveLength(reads + 1));
    await new Promise((done) => setTimeout(done, 20));
    screen.getByText(CODES[0]);
    expect(fireEvent(window, new Event('beforeunload', { cancelable: true }))).toBe(false);
  });

  it.each([
    ['세션이 끝나면', unauthenticated, () => loginScreen()],
    ['다른 사용자로 바뀌면', () => reply(200, withMfa(OFF, 'csrf-9', { userId: 'user-2', loginId: 'second' })), () => screen.findByText('second')],
    ['다시 로그인해 코드 확인이 남으면', () => reply(200, withMfa(CODE_NEEDED, 'csrf-9')), () => screen.findByRole('heading', { name: '2단계 인증' })],
  ])('%s 복구 코드가 사라지고 되돌아와도 보이지 않는다', async (_, next, arrived) => {
    const { api } = await openCodes();
    api.routes[SESSION] = next;
    returnToTab();
    await arrived();
    expect(screen.queryByText(CODES[0])).toBeNull();
    api.routes[SESSION] = () => reply(200, withMfa(ON, 'csrf-10'));
    if (next === unauthenticated) return;
    returnToTab();
    await screen.findByText('켜져 있습니다');
    expect(screen.queryByText(CODES[0])).toBeNull();
  });

  it('페이지를 떠나면 뒤로 가기 캐시에 남지 않게 그 자리에서 지운다', async () => {
    await openCodes();
    // fireEvent 는 남은 그리기까지 끝내 준다. 브라우저처럼 그 자리에서 지워지는지 본다
    window.dispatchEvent(new Event('pagehide'));
    expect(document.body.textContent!.includes(CODES[0])).toBe(false);
  });

  it('등록하던 비밀값도 페이지를 떠나면 그 자리에서 지운다', async () => {
    await openCodeStep(networkError);
    window.dispatchEvent(new Event('pagehide'));
    expect(document.body.innerHTML.includes(SECRET)).toBe(false);
    await screen.findByLabelText('비밀번호');
  });

  it('다른 탭에서 2단계 인증을 끄면 못 쓰게 된 복구 코드를 지우고, 다시 켜도 보이지 않는다', async () => {
    const { api } = await openCodes();
    // 새 세션이 화면에 닿은 뒤여야 켜짐에서 꺼짐으로 바뀐다
    await new Promise((done) => setTimeout(done, 20));
    for (const [mfa, status] of [[OFF, '꺼져 있습니다'], [ON, '켜져 있습니다']] as const) {
      api.routes[SESSION] = () => reply(200, withMfa(mfa, 'csrf-3'));
      returnToTab();
      await screen.findByText(status);
      expect(screen.queryByText(CODES[0])).toBeNull();
    }
  });

  it('응답을 잃은 등록을 취소했으면, 나중에 다른 탭에서 켜도 코드를 받지 못했다고 하지 않는다', async () => {
    const { api, user, confirm } = await openCodeStep(networkError);
    await confirm();
    await screen.findByRole('alert');
    await press(user, '취소');
    api.routes[SESSION] = () => reply(200, withMfa(ON, 'csrf-2'));
    returnToTab();
    await screen.findByText('켜져 있습니다');
    expect(screen.queryByRole('heading', { name: '복구 코드를 받지 못했습니다' })).toBeNull();
  });

  it('단계가 바뀔 때마다 그 제목으로 초점을 옮기고, 취소하면 구역 제목으로 돌아간다', async () => {
    const { user, confirm, api } = await openCodeStep(networkError);
    await press(user, '취소');
    expect(document.activeElement).toBe(screen.getByRole('heading', { name: '2단계 인증' }));
    await press(user, '2단계 인증 켜기');
    expect(document.activeElement).toBe(screen.getByRole('heading', { name: '비밀번호 확인' }));
    await user.type(screen.getByLabelText('비밀번호'), 'fake-password');
    await press(user, '등록 시작');
    expect(document.activeElement).toBe(await screen.findByRole('heading', { name: '인증 앱에 등록' }));
    api.routes[CONFIRM] = confirmed(api);
    await enterCode(user, '000001');
    await confirm();
    expect(document.activeElement).toBe(await screen.findByRole('heading', { name: '복구 코드' }));
  });

  it('다른 곳에서 이미 켰으면(409) 켜진 상태를 보인다', async () => {
    const { api, confirm } = await openCodeStep(() => failure(409, 'MFA_STATE_CONFLICT'));
    api.routes[SESSION] = () => reply(200, withMfa(ON));
    await confirm();
    await screen.findByText('켜져 있습니다');
  });

  it('확인 응답을 잃었는데 켜졌으면 복구 코드를 받지 못했다고 알린다', async () => {
    const { api, user, confirm } = await openCodeStep(networkError, ENROLLMENT_NEEDED);
    api.routes[SESSION] = () => reply(200, withMfa(ON, 'csrf-2'));
    await confirm();
    await screen.findByRole('heading', { name: '복구 코드를 받지 못했습니다' });
    expect(api.callsTo(CONFIRM)).toHaveLength(1);
    await press(user, '계속');
    await screen.findByText('history');
  });

  it('확인 응답을 잃었고 켜지지 않았으면 같은 자리에서 다시 확인하고, 코드를 받으면 보인다', async () => {
    const { api, user, confirm } = await openCodeStep(networkError);
    await confirm();
    expect((await screen.findByRole('alert')).textContent).toContain('켜졌는지 알 수 없습니다');
    api.routes[CONFIRM] = confirmed(api);
    await enterCode(user, '000002');
    await confirm();
    await screen.findByText(CODES[0]);
  });

  it('틀린 코드는 다시 받고, 409 면 비밀값을 지우고 비밀번호부터 다시 시작한다', async () => {
    const { api, user, confirm } = await openCodeStep(() =>
      failure(422, 'UNPROCESSABLE_REQUEST', [{ path: '/code', reason: '코드가 올바르지 않습니다' }]),
    );
    await confirm();
    await waitFor(() => expect(screen.getByLabelText('인증 앱의 6자리 코드').getAttribute('aria-invalid')).toBe('true'));

    api.routes[CONFIRM] = () => failure(409, 'MFA_STATE_CONFLICT');
    await enterCode(user, '000002');
    await confirm();
    await screen.findByLabelText('비밀번호');
    expect(screen.getByRole('alert').textContent).toMatch(/MFA_STATE_CONFLICT 설명.*10분이 지났거나/);
    expect(document.body.innerHTML.includes(SECRET)).toBe(false);
  });

  it('서버에 암호화 키가 없으면 시작할 때 이유를 보인다', async () => {
    stubApi({
      [SESSION]: () => reply(200, session()),
      [DEVICES]: devices(device()),
      [TOTP]: () => failure(409, 'MFA_STATE_CONFLICT'),
    });
    const { user } = renderApp(<SecurityScreen />);
    await press(user, '2단계 인증 켜기');
    await user.type(await screen.findByLabelText('비밀번호'), 'fake-password');
    await press(user, '등록 시작');
    expect((await screen.findByRole('alert')).textContent).toMatch(/MFA_STATE_CONFLICT 설명.*암호화 키/);
  });
});

describe('켜진 뒤', () => {
  async function open(action: string, routes: Parameters<typeof stubApi>[0]) {
    const api = stubApi({ [SESSION]: () => reply(200, withMfa(ON)), [DEVICES]: devices(device()), ...routes });
    const app = renderApp(<SecurityScreen />);
    await press(app.user, action);
    await enterCode(app.user, '000001');
    return { api, ...app };
  }

  it('복구 코드를 다시 발급하면 새 코드를 한 번 보인다', async () => {
    const { client, user } = await open('복구 코드 다시 발급', { [REISSUE]: () => reply(200, { recoveryCodes: CODES }) });
    await press(user, '다시 발급');
    await screen.findByText(CODES[0]);
    expectNotCached(client, '000001', ...CODES);
  });

  it('재발급 응답을 잃으면 이전 코드도 못 쓸 수 있다고 알리고 다시 보내지 않는다', async () => {
    const { api, user } = await open('복구 코드 다시 발급', { [REISSUE]: networkError });
    await press(user, '다시 발급');
    expect((await screen.findByRole('alert')).textContent).toContain('이전 복구 코드는 이미 쓸 수 없습니다');
    expect(api.callsTo(REISSUE)).toHaveLength(1);
  });

  it('필수인 서버에서 해제하면 곧바로 등록 화면으로 간다', async () => {
    const { user } = await open('2단계 인증 해제', { [DISABLE]: () => reply(200, withMfa(ENROLLMENT_NEEDED)) });
    screen.getByText('복구 코드가 모두 지워집니다.');
    await press(user, '2단계 인증 해제');
    await screen.findByRole('heading', { name: '2단계 인증 등록' });
    expect(screen.queryByRole('navigation')).toBeNull();
  });

  it('해제 응답을 잃으면 상태를 다시 읽어 그대로 보인다', async () => {
    const { api, user } = await open('2단계 인증 해제', { [DISABLE]: networkError });
    await press(user, '2단계 인증 해제');
    expect((await screen.findByRole('alert')).textContent).toContain('해제됐는지 알 수 없습니다');
    api.routes[SESSION] = () => reply(200, withMfa(OFF));
    await enterCode(user, '000002');
    await press(user, '2단계 인증 해제');
    await screen.findByText('꺼져 있습니다');
  });
});

describe('로그인된 기기', () => {
  const other = device({ sessionId: 'device-2', current: false, userAgent: null, clientAddress: null, mfaVerified: true });
  const REVOKE_OTHER = 'DELETE /api/v1/auth/sessions/device-2';
  const REVOKE_CURRENT = 'DELETE /api/v1/auth/sessions/device-1';

  async function open(routes: Parameters<typeof stubApi>[0]) {
    const api = stubApi({ [SESSION]: () => reply(200, session()), [DEVICES]: devices(device(), other), ...routes });
    const { user } = renderApp(<SecurityScreen />);
    await screen.findByText('Test Browser');
    return { api, user };
  }

  it('받은 값을 글자로만 보이고, 모르는 값은 알 수 없음으로 적는다', async () => {
    const { user } = await open({ [DEVICES]: devices(device({ userAgent: 'Test Browser' }), device({ sessionId: 'x', current: false, userAgent: '<b>굵게</b>' }), other) });
    screen.getByText('<b>굵게</b>');
    screen.getByText('브라우저 알 수 없음');
    screen.getByText('접속 주소 알 수 없음');
    screen.getByText('2단계 인증 확인함');
    // 같은 분에 로그인한 기기는 이름이 같아 브라우저로 구분한다
    const described = screen.getAllByRole('button', { name: /에 로그인한 기기 로그아웃$/ }).map((item) => document.getElementById(item.getAttribute('aria-describedby')!)!.textContent);
    expect(described).toEqual(['<b>굵게</b>', '브라우저 알 수 없음']);
    expect(screen.getAllByText('지금 이 기기')).toHaveLength(1);
    expect(screen.queryByText(/개까지만 보입니다/)).toBeNull();
    await press(user, '지금 이 기기 로그아웃');
    await press(user, '취소');
    expect(screen.queryByRole('group')).toBeNull();
  });

  it('50개면 더 있을 수 있다고 알린다', async () => {
    await open({
      [DEVICES]: devices(device(), ...Array.from({ length: 49 }, (_, index) => ({ ...other, sessionId: `x-${index}` }))),
    });
    screen.getByText(/최근에 로그인한 50개까지만/);
  });

  it.each([
    ['로그아웃하면', () => reply(204)],
    ['이미 끝난 기기면(404)', () => failure(404, 'RESOURCE_NOT_FOUND')],
  ])('다른 기기를 확인받고 %s 목록을 다시 읽는다', async (_, answer) => {
    const { api, user } = await open({ [REVOKE_OTHER]: answer });
    await press(user, /에 로그인한 기기 로그아웃$/);
    expect(api.callsTo(REVOKE_OTHER)).toHaveLength(0);
    api.routes[DEVICES] = devices(device());
    await user.click(within(screen.getByRole('group')).getByRole('button', { name: /로그아웃$/ }));
    await waitFor(() => expect(screen.queryByText('브라우저 알 수 없음')).toBeNull());
    screen.getByText('Test Browser');
    expect(api.callsTo(REVOKE_OTHER).map(tokenOf)).toEqual(['csrf-1']);
    expect(document.activeElement).toBe(screen.getByRole('list', { name: '로그인된 기기' }));
  });

  it('지금 기기를 로그아웃하면 로그인 화면으로 간다', async () => {
    const { user } = await open({ [REVOKE_CURRENT]: () => reply(204) });
    await press(user, '지금 이 기기 로그아웃');
    await user.click(within(screen.getByRole('group')).getByRole('button', { name: '지금 이 기기 로그아웃' }));
    await loginScreen();
    expect(screen.queryByText(/세션이 끝났습니다/)).toBeNull();
  });
});
