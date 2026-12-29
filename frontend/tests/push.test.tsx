import { fireEvent, screen, waitFor, within } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import type { Session } from '@/api/client';
import type { RegisteredDevice } from '@/api/notifications';
import { PushDevices } from '@/components/push-devices';
import { SecurityScreen } from '@/components/security-screen';
import { failure, loginScreen, networkError, renderApp, reply, session, stubApi } from './helpers';

const SESSION = 'GET /api/v1/auth/session';
const LOGOUT = 'POST /api/v1/auth/logout';
const LIST = 'GET /api/v1/push-subscriptions';
const REGISTER = 'PUT /api/v1/push-subscriptions';
const removal = (id: string) => `DELETE /api/v1/push-subscriptions/${id}`;

const STORAGE_KEY = 'content-foundry.push-subscription-id';
const SERVER_KEY = `B${'A'.repeat(86)}`;
const OLD_KEY = `BB${'A'.repeat(85)}`;
const ENDPOINT = 'https://push.example/secret-endpoint';
const IPHONE = 'Mozilla/5.0 (iPhone; CPU iPhone OS 18_0 like Mac OS X)';
const IPAD = 'Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7)';

const device = (subscriptionId: string, values: Partial<RegisteredDevice> = {}): RegisteredDevice => ({
  subscriptionId,
  userAgent: 'Test Browser',
  createdAt: '2026-10-01T03:04:05Z',
  stale: false,
  ...values,
});
const list = (items: RegisteredDevice[], applicationServerKey: string | null = SERVER_KEY) => () => reply(200, { applicationServerKey, items });
const storedId = () => localStorage.getItem(STORAGE_KEY);
const bytes = (base64url: string) => Uint8Array.from(atob(base64url.replace(/-/g, '+').replace(/_/g, '/')), (char) => char.charCodeAt(0)).buffer;

const NAVIGATOR = ['serviceWorker', 'locks', 'userAgent', 'maxTouchPoints', 'standalone'];
afterEach(() => {
  // 구독 주소와 키는 저장하지 않는다. 다음 테스트가 깨끗하게 시작한다
  expect(Object.keys(localStorage).filter((key) => key !== STORAGE_KEY)).toEqual([]);
  localStorage.clear();
  for (const name of NAVIGATOR) Reflect.deleteProperty(navigator, name);
  vi.restoreAllMocks();
});

type Options = {
  permission?: NotificationPermission;
  /** 권한 창에서 고르는 답. */
  answer?: NotificationPermission;
  subscribedWith?: string | null;
  stored?: string;
  subscribeFails?: boolean;
  unsubscribeFails?: boolean;
  /** 이미 설치돼 있지 않은 service worker. */
  installing?: EventTarget & { state: string };
};

/** 푸시를 지원하는 브라우저. 일어난 일을 순서대로 events 에 적는다. */
function fakeBrowser({ permission = 'default', answer = 'granted', subscribedWith = null, stored, installing, ...fails }: Options = {}) {
  const browser = { events: [] as string[], key: subscribedWith, asked: 0, permission, closed: 0 };
  if (stored) localStorage.setItem(STORAGE_KEY, stored);
  const subscription = () => ({
    endpoint: ENDPOINT,
    options: { applicationServerKey: bytes(browser.key!) },
    getKey: (name: string) => new Uint8Array(name === 'auth' ? 16 : 65).buffer,
    unsubscribe: async () => {
      browser.events.push('unsubscribe');
      if (fails.unsubscribeFails) throw new DOMException('', 'NetworkError');
      browser.key = null;
      return true;
    },
  });
  const pushManager = {
    getSubscription: async () => (browser.key === null ? null : subscription()),
    subscribe: async (options: PushSubscriptionOptionsInit) => {
      browser.events.push('subscribe');
      expect(options.userVisibleOnly).toBe(true);
      if (fails.subscribeFails) throw new DOMException('', 'AbortError');
      browser.key = options.applicationServerKey as string;
      return subscription();
    },
  };
  const registration = {
    ...(installing ? { active: null, installing } : { active: {} }),
    pushManager,
    getNotifications: async () => [{ close: () => void (browser.closed += 1) }],
  };
  let last: Promise<unknown> = Promise.resolve();
  const has = (name: string, value: unknown) => Object.defineProperty(navigator, name, { configurable: true, value });
  has('serviceWorker', {
    getRegistration: async () => (browser.key === null ? undefined : registration),
    register: async (path: string, options: RegistrationOptions) => {
      browser.events.push(`register ${path} ${options.updateViaCache}`);
      return registration;
    },
  });
  has('locks', {
    request: (_: string, work: () => Promise<unknown>) => (last = last.catch(() => {}).then(work)),
  });
  vi.stubGlobal('isSecureContext', true);
  vi.stubGlobal('PushManager', class {});
  vi.stubGlobal('Notification', {
    get permission() {
      return browser.permission;
    },
    requestPermission: () => {
      browser.asked += 1;
      browser.permission = answer;
      return Promise.resolve(answer);
    },
  });
  return { browser, has };
}

type Routes = Parameters<typeof stubApi>[0];
function open(routes: Routes, browser?: { events: string[] }, current: Session = session(), screen = <PushDevices />) {
  const recorded = Object.entries(routes).map(([route, handler]) => [
    route,
    (init: RequestInit) => {
      if (!route.startsWith('GET')) browser?.events.push(route);
      return handler(init);
    },
  ]);
  const api = stubApi({ [SESSION]: () => reply(200, current), ...Object.fromEntries(recorded) });
  return { api, ...renderApp(screen) };
}
const press = async (name: string) => fireEvent.click(await screen.findByRole('button', { name }));
const ENABLE = '이 기기에서 푸시 켜기';
const DISABLE = '이 기기에서 푸시 끄기';
const settle = () => new Promise((done) => setTimeout(done, 30));

describe('상태 구분', () => {
  it.each<[string, string, () => void]>([
    ['보안 연결이 아님', '보안 연결이 아니라 푸시를 켤 수 없습니다', () => vi.stubGlobal('isSecureContext', false)],
    ['지원하지 않는 브라우저', '이 브라우저는 푸시를 지원하지 않습니다', () => {
      fakeBrowser();
      Reflect.deleteProperty(window, 'PushManager');
    }],
    ['권한 거절', '이 사이트의 알림이 차단돼 있습니다', () => void fakeBrowser({ permission: 'denied' })],
    ['설치하지 않은 iPhone', 'iPhone 과 iPad 는 홈 화면에 설치해야 푸시를 받습니다', () => {
      fakeBrowser().has('userAgent', IPHONE);
      vi.stubGlobal('matchMedia', () => ({ matches: false }));
    }],
    ['Mac 으로 알리는 iPad', 'iPhone 과 iPad 는 홈 화면에 설치해야 푸시를 받습니다', () => {
      const { has } = fakeBrowser();
      has('userAgent', IPAD);
      has('maxTouchPoints', 5);
      vi.stubGlobal('matchMedia', () => ({ matches: false }));
    }],
    ['설치한 옛 iOS', '이 iOS 버전은 푸시를 받지 못합니다', () => {
      const { has } = fakeBrowser();
      has('userAgent', IPHONE);
      has('standalone', true);
      Reflect.deleteProperty(window, 'PushManager');
    }],
  ])('%s 이면 이유를 말하고 버튼이 없다', async (_, text, prepare) => {
    prepare();
    open({ [LIST]: list([]) });
    await screen.findByText(text);
    expect(screen.queryByRole('button', { name: /푸시/ })).toBeNull();
  });

  it.each<[string, string, Options, RegisteredDevice[]]>([
    ['꺼짐', '꺼져 있습니다', {}, []],
    ['켜짐', '켜져 있습니다', { permission: 'granted', subscribedWith: SERVER_KEY, stored: 'mine' }, [device('mine')]],
    ['브라우저 구독이 사라짐', '다시 등록해야 받을 수 있습니다', { permission: 'granted', stored: 'mine' }, [device('mine')]],
    ['보관한 ID 가 없음', '이 기기의 등록을 확인할 수 없습니다', { permission: 'granted', subscribedWith: SERVER_KEY }, [device('other')]],
  ])('%s', async (_, text, options, items) => {
    const { browser } = fakeBrowser(options);
    const { api } = open({ [LIST]: list(items) });
    await screen.findByText(text);
    await settle();
    // 화면을 열었다는 이유로 권한을 묻거나 등록하지 않는다
    expect([browser.asked, browser.events]).toEqual([0, []]);
    expect(api.callsTo(REGISTER)).toHaveLength(0);
    const buttons = screen.getAllByRole('button').map(({ textContent }) => textContent).filter((name) => /푸시|다시/.test(name!));
    expect(buttons).toEqual(
      { '꺼짐': [ENABLE], '켜짐': [DISABLE], '브라우저 구독이 사라짐': ['이 기기 다시 등록', DISABLE] }[_] ?? [ENABLE, DISABLE],
    );
  });

  it('서버의 푸시가 꺼져 있으면 켜기 버튼이 없고, 등록한 기기는 지울 수 있다', async () => {
    fakeBrowser();
    open({ [LIST]: list([device('other')], null) });
    await screen.findByText('서버의 푸시가 꺼져 있습니다');
    expect(screen.queryByRole('button', { name: ENABLE })).toBeNull();
    screen.getByRole('button', { name: /등록한 기기 지우기$/ });
  });

  it('브라우저가 저장소를 막아도 화면이 뜬다', async () => {
    fakeBrowser();
    vi.spyOn(Storage.prototype, 'getItem').mockImplementation(() => {
      throw new DOMException('', 'SecurityError');
    });
    open({ [LIST]: list([]) });
    await screen.findByText('꺼져 있습니다');
  });
});

describe('켜기', () => {
  it('누르자마자 권한부터 묻고, 등록한 뒤 ID 만 보관한다', async () => {
    const { browser } = fakeBrowser();
    const { api, client } = open({ [LIST]: list([]), [REGISTER]: () => reply(200, device('new')) }, browser);
    const button = await screen.findByRole('button', { name: ENABLE });
    button.focus();
    fireEvent.click(button);
    fireEvent.click(button);
    // 아직 아무것도 기다리지 않았다
    expect([browser.asked, browser.events]).toEqual([1, []]);
    api.routes[LIST] = list([device('new')]);
    await screen.findByText('켜져 있습니다');
    expect(browser.events).toEqual(['register /sw.js none', 'subscribe', REGISTER]);
    expect(JSON.parse(String(api.callsTo(REGISTER)[0].init.body))).toEqual({
      endpoint: ENDPOINT,
      p256dh: 'A'.repeat(87),
      auth: 'A'.repeat(22),
      applicationServerKey: SERVER_KEY,
    });
    expect({ ...localStorage }).toEqual({ [STORAGE_KEY]: 'new' });
    const cached = JSON.stringify([...client.getQueryCache().getAll(), ...client.getMutationCache().getAll()].map(({ state }) => state));
    expect(cached.includes(ENDPOINT)).toBe(false);
    expect(document.activeElement).toBe(screen.getByRole('heading', { name: '이 기기의 푸시' }));
    screen.getByText('이 기기');
  });

  it('권한을 거절하면 아무것도 보내지 않는다', async () => {
    const { browser } = fakeBrowser({ answer: 'denied' });
    const { api } = open({ [LIST]: list([]) }, browser);
    await press(ENABLE);
    await screen.findByText('이 사이트의 알림이 차단돼 있습니다');
    screen.getByText('알림을 허용하지 않아 켜지 않았습니다');
    expect(browser.events).toEqual([]);
    expect(api.callsTo(REGISTER)).toHaveLength(0);
  });

  it('다른 키의 구독은 먼저 해지하고, 옛 등록은 새 등록 뒤에 지운다', async () => {
    const { browser } = fakeBrowser({ subscribedWith: OLD_KEY, stored: 'old' });
    const { api } = open(
      { [LIST]: list([device('old', { stale: true })]), [REGISTER]: () => reply(200, device('new')), [removal('old')]: () => reply(204) },
      browser,
    );
    await screen.findByText('다시 등록해야 받을 수 있습니다');
    api.routes[LIST] = () => list(browser.events.includes(REGISTER) ? [device('new')] : [device('old', { stale: true })])();
    await press('이 기기 다시 등록');
    await screen.findByText('켜져 있습니다');
    expect(browser.events).toEqual(['register /sw.js none', 'unsubscribe', 'subscribe', REGISTER, removal('old')]);
    expect(storedId()).toBe('new');
  });

  it('서버가 거절하면(422) 새로 만든 구독만 해지한다', async () => {
    const refuse = () => failure(422, 'UNPROCESSABLE_REQUEST', [{ path: '/endpoint', reason: '기기는 10대까지 등록할 수 있습니다' }]);
    const { browser } = fakeBrowser();
    open({ [LIST]: list([]), [REGISTER]: refuse }, browser);
    await press(ENABLE);
    expect((await screen.findByRole('alert')).textContent).toContain('10대까지');
    expect([browser.key, storedId()]).toEqual([null, null]);
    expect(browser.events.at(-1)).toBe('unsubscribe');
  });

  it('이미 있던 구독은 거절돼도 해지하지 않는다', async () => {
    const { browser } = fakeBrowser({ permission: 'granted', subscribedWith: SERVER_KEY });
    open({ [LIST]: list([]), [REGISTER]: () => failure(422, 'UNPROCESSABLE_REQUEST') }, browser);
    await press(ENABLE);
    await screen.findByRole('alert');
    expect(browser.events).toEqual(['register /sw.js none', REGISTER]);
  });

  it('응답을 잃으면 등록됐을 수 있다고 알리고, 다시 누르면 같은 구독으로 보낸다', async () => {
    const { browser } = fakeBrowser();
    const { api } = open({ [LIST]: list([]), [REGISTER]: networkError }, browser);
    await press(ENABLE);
    expect((await screen.findByRole('alert')).textContent).toContain('이미 등록됐거나');
    await screen.findByText('이 기기의 등록을 확인할 수 없습니다');
    api.routes[REGISTER] = () => {
      api.routes[LIST] = list([device('new')]);
      return reply(200, device('new'));
    };
    await waitFor(() => expect(screen.getByRole('button', { name: ENABLE }).getAttribute('aria-disabled')).toBe('false'));
    await press(ENABLE);
    await screen.findByText('켜져 있습니다');
    expect(browser.events.filter((event) => event === 'subscribe')).toHaveLength(1);
  });

  it('브라우저가 구독하지 못하면 서버에 보내지 않고 이유를 말한다', async () => {
    const { browser } = fakeBrowser({ subscribeFails: true });
    const { api } = open({ [LIST]: list([]) }, browser);
    await press(ENABLE);
    expect((await screen.findByRole('alert')).textContent).toContain('AbortError');
    expect(api.callsTo(REGISTER)).toHaveLength(0);
  });

  it('권한 창에 답하는 사이 다른 사용자로 바뀌면 그 사람의 기기로 등록하지 않는다', async () => {
    const { browser } = fakeBrowser();
    let answer: (permission: NotificationPermission) => void = () => {};
    vi.stubGlobal('Notification', { permission: 'default', requestPermission: () => new Promise((resolve) => (answer = resolve)) });
    const { api } = open({ [LIST]: list([]), [REGISTER]: () => reply(200, device('new')) }, browser);
    await press(ENABLE);
    api.routes[SESSION] = () => reply(200, session({ userId: 'user-2', loginId: 'second' }));
    fireEvent(window, new Event('visibilitychange'));
    await screen.findByText('second');
    answer('granted');
    await settle();
    expect(browser.events).toEqual([]);
    expect(api.callsTo(REGISTER)).toHaveLength(0);
  });
});

describe('다시 등록', () => {
  const STALE: Options = { permission: 'granted', stored: 'old' };
  const full = [device('old'), ...Array.from({ length: 9 }, (_, index) => device(`other-${index}`))];

  it('자리가 없으면 옛 등록을 먼저 지운다', async () => {
    const { browser } = fakeBrowser(STALE);
    open({ [LIST]: list(full), [REGISTER]: () => reply(200, device('new')), [removal('old')]: () => reply(204) }, browser);
    await press('이 기기 다시 등록');
    await waitFor(() => expect(storedId()).toBe('new'));
    expect(browser.events).toEqual(['register /sw.js none', 'subscribe', removal('old'), REGISTER]);
  });

  it('옛 등록을 지우지 못해도 켜진 것이다', async () => {
    const { browser } = fakeBrowser(STALE);
    const { api } = open(
      { [LIST]: list([device('old')]), [REGISTER]: () => reply(200, device('new')), [removal('old')]: () => failure(500, 'INTERNAL_ERROR') },
      browser,
    );
    await screen.findByText('다시 등록해야 받을 수 있습니다');
    api.routes[LIST] = () => list(browser.events.includes(REGISTER) ? [device('new'), device('old')] : [device('old')])();
    await press('이 기기 다시 등록');
    await screen.findByText('켜져 있습니다');
    expect(screen.queryByRole('alert')).toBeNull();
  });

  it('service worker 를 설치하지 못하면 멈춰 있지 않고 알린다', async () => {
    const installing = Object.assign(new EventTarget(), { state: 'installing' });
    const { browser } = fakeBrowser({ installing });
    open({ [LIST]: list([]) }, browser);
    await press(ENABLE);
    await waitFor(() => expect(browser.events).toHaveLength(1));
    installing.state = 'redundant';
    installing.dispatchEvent(new Event('statechange'));
    await screen.findByRole('alert');
    expect(browser.events).toEqual(['register /sw.js none']);
  });
});

describe('끄기와 기기 목록', () => {
  const ON: Options = { permission: 'granted', subscribedWith: SERVER_KEY, stored: 'mine' };

  it.each([
    ['204', () => reply(204)],
    ['이미 지워짐', () => failure(404, 'RESOURCE_NOT_FOUND')],
  ])('서버에서 지운 뒤 브라우저 구독을 해지한다: %s', async (_, answer) => {
    const { browser } = fakeBrowser(ON);
    const { api } = open({ [LIST]: list([device('mine')]), [removal('mine')]: answer }, browser);
    await screen.findByText('켜져 있습니다');
    api.routes[LIST] = list([]);
    await press(DISABLE);
    await screen.findByText('꺼져 있습니다');
    expect(browser.events).toEqual([removal('mine'), 'unsubscribe']);
    expect(storedId()).toBeNull();
  });

  it('서버에서 지우지 못하면 아무것도 바꾸지 않는다', async () => {
    const { browser } = fakeBrowser(ON);
    open({ [LIST]: list([device('mine')]), [removal('mine')]: () => failure(500, 'INTERNAL_ERROR') }, browser);
    await press(DISABLE);
    await screen.findByRole('alert');
    screen.getByText('켜져 있습니다');
    expect([browser.key, storedId()]).toEqual([SERVER_KEY, 'mine']);
  });

  it('등록을 확인할 수 없는 구독도 끌 수 있다', async () => {
    const { browser } = fakeBrowser({ permission: 'granted', subscribedWith: SERVER_KEY });
    open({ [LIST]: list([]) }, browser);
    await press(DISABLE);
    await screen.findByText('꺼져 있습니다');
    expect(browser.events).toEqual(['unsubscribe']);
  });

  it('브라우저가 해지하지 못하면 알린다', async () => {
    fakeBrowser({ permission: 'granted', subscribedWith: SERVER_KEY, unsubscribeFails: true });
    open({ [LIST]: list([]) });
    await press(DISABLE);
    expect((await screen.findByRole('alert')).textContent).toContain('구독을 해지하지 못했습니다');
  });

  it('목록에서 이 기기를 지우면 브라우저 구독도 해지하고, 다른 기기는 그대로 둔다', async () => {
    const { browser } = fakeBrowser(ON);
    const { api } = open(
      { [LIST]: list([device('mine'), device('other', { userAgent: null, stale: true })]), [removal('mine')]: () => reply(204), [removal('other')]: () => failure(404, 'RESOURCE_NOT_FOUND') },
      browser,
    );
    const confirm = async (name: RegExp) => {
      fireEvent.click(await screen.findByRole('button', { name }));
      fireEvent.click(within(screen.getByRole('group')).getByRole('button', { name }));
    };
    await screen.findByText('브라우저 알 수 없음');
    screen.getByText(/서버 키가 바뀌어 푸시를 받지 못합니다/);
    api.routes[LIST] = list([device('mine')]);
    await confirm(/등록한 기기 지우기$/);
    await waitFor(() => expect(screen.getAllByRole('listitem')).toHaveLength(1));
    expect(browser.events).toEqual([removal('other')]);
    expect(document.activeElement).toBe(screen.getByRole('heading', { name: '푸시를 등록한 기기' }));
    api.routes[LIST] = list([]);
    await confirm(/^이 기기 지우기$/);
    await screen.findByText('등록한 기기가 없습니다');
    screen.getByText('꺼져 있습니다');
    expect(browser.events).toEqual([removal('other'), removal('mine'), 'unsubscribe']);
  });
});

describe('자동 복구', () => {
  const OLD: Options = { permission: 'granted', subscribedWith: OLD_KEY, stored: 'old' };
  const elsewhere = <p>다른 화면</p>;
  const pending: Session = { ...session(), mfa: { enrolled: true, pending: true, verifiedAt: null } };

  it.each<[string, Options, RegisteredDevice]>([
    ['서버 키가 바뀜', OLD, device('old')],
    ['stale', { ...OLD, subscribedWith: SERVER_KEY }, device('old', { stale: true })],
  ])('%s: 어느 화면에서든 다시 등록하고 옛 ID 를 지운다', async (_, options, registered) => {
    const { browser } = fakeBrowser(options);
    open({ [LIST]: list([registered]), [REGISTER]: () => reply(200, device('new')), [removal('old')]: () => reply(204) }, browser, session(), elsewhere);
    await waitFor(() => expect(browser.events).toContain(removal('old')));
    expect([browser.key, storedId(), browser.asked]).toEqual([SERVER_KEY, 'new', 0]);
  });

  it.each<[string, Options, Routes, Session]>([
    ['브라우저 구독이 없음', { ...OLD, subscribedWith: null }, { [LIST]: list([device('old', { stale: true })]) }, session()],
    ['서버의 푸시가 꺼짐', OLD, { [LIST]: list([device('old')], null) }, session()],
    ['맞게 등록됨', { ...OLD, subscribedWith: SERVER_KEY }, { [LIST]: list([device('old')]) }, session()],
    ['목록을 읽지 못함', OLD, { [LIST]: networkError }, session()],
    ['보관한 ID 가 없음', { ...OLD, stored: undefined }, {}, session()],
    ['권한이 없음', { ...OLD, permission: 'default' }, {}, session()],
    ['2단계 인증 전', OLD, {}, pending],
  ])('%s: 아무것도 바꾸지 않는다', async (_, options, routes, current) => {
    const { browser } = fakeBrowser(options);
    const { api } = open(routes, browser, current, elsewhere);
    await screen.findByRole('button', { name: '로그아웃' });
    await settle();
    expect([browser.events, browser.asked, storedId()]).toEqual([[], 0, options.stored ?? null]);
    expect(api.callsTo(LIST)).toHaveLength(LIST in routes ? 1 : 0);
  });

  it('내 목록에 없으면 다시 켜지 않고 이 브라우저의 구독과 떠 있는 알림을 끝낸다', async () => {
    const { browser } = fakeBrowser(OLD);
    open({ [LIST]: list([device('other', { stale: true })]) }, browser, session(), elsewhere);
    await waitFor(() => expect(storedId()).toBeNull());
    expect([browser.events, browser.closed]).toEqual([['unsubscribe'], 1]);
  });
});

describe('로그아웃', () => {
  const ON: Options = { permission: 'granted', subscribedWith: SERVER_KEY, stored: 'mine' };
  const routes = (remove: () => Response | Promise<Response>): Routes => ({
    [LIST]: list([device('mine')]),
    [removal('mine')]: remove,
    [LOGOUT]: () => reply(204),
  });
  const elsewhere = <p>다른 화면</p>;

  it.each([
    ['성공', () => reply(204), null],
    ['삭제 실패', () => failure(500, 'INTERNAL_ERROR'), 'mine'],
  ])('먼저 이 기기의 푸시를 끈다: %s', async (_, remove, left) => {
    const { browser } = fakeBrowser(ON);
    open(routes(remove), browser, session(), elsewhere);
    await press('로그아웃');
    await loginScreen();
    expect(browser.events.filter((event) => event !== 'unsubscribe')).toEqual([removal('mine'), LOGOUT]);
    expect([browser.key, storedId(), browser.closed]).toEqual([null, left, 1]);
  });

  it('로그아웃이 실패하면 푸시가 꺼졌을 수 있다고 알리고, 다시 누르면 등록도 다시 지운다', async () => {
    const { browser } = fakeBrowser(ON);
    const refused = () => failure(403, 'CSRF_TOKEN_INVALID');
    const { api } = open({ ...routes(refused), [LOGOUT]: refused }, browser, session(), elsewhere);
    await press('로그아웃');
    expect((await screen.findByRole('alert')).textContent).toContain('이 기기의 푸시는 꺼졌을 수 있습니다');
    expect(storedId()).toBe('mine');
    api.routes[removal('mine')] = () => reply(204);
    api.routes[LOGOUT] = () => reply(204);
    await press('로그아웃');
    await loginScreen();
    expect(api.callsTo(removal('mine'))).toHaveLength(2);
    expect(storedId()).toBeNull();
  });

  it('등록하는 중에 누르면 등록이 끝난 뒤 그 ID 를 지운다', async () => {
    const { browser } = fakeBrowser();
    let respond: (response: Response) => void = () => {};
    open(
      { ...routes(() => reply(204)), [LIST]: list([]), [REGISTER]: () => new Promise((resolve) => (respond = resolve)) },
      browser,
    );
    await press(ENABLE);
    await waitFor(() => expect(browser.events).toContain(REGISTER));
    await press('로그아웃');
    await settle();
    expect(browser.events.at(-1)).toBe(REGISTER);
    respond(reply(200, device('mine')));
    await loginScreen();
    expect(browser.events.filter((event) => event !== 'unsubscribe').slice(-3)).toEqual([REGISTER, removal('mine'), LOGOUT]);
    expect([browser.key, storedId()]).toEqual([null, null]);
  });

  it('브라우저가 해지하지 못해도 로그아웃한다', async () => {
    const { browser } = fakeBrowser({ ...ON, unsubscribeFails: true });
    open(routes(() => reply(204)), browser, session(), elsewhere);
    await press('로그아웃');
    await loginScreen();
    expect(storedId()).toBeNull();
  });

  it('서버가 답하지 않아도 1.5초 뒤에는 로그아웃한다', async () => {
    const { browser } = fakeBrowser(ON);
    const { api } = open(routes(() => new Promise(() => {})), browser, session(), elsewhere);
    const button = await screen.findByRole('button', { name: '로그아웃' });
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] });
    try {
      fireEvent.click(button);
      await vi.advanceTimersByTimeAsync(1400);
      expect(browser.events).toEqual([removal('mine'), 'unsubscribe']);
      await vi.advanceTimersByTimeAsync(200);
      expect(browser.events.at(-1)).toBe(LOGOUT);
      // 잠금을 계속 쥐지 않게 끊는다
      expect(api.callsTo(removal('mine'))[0].init.signal).toBeInstanceOf(AbortSignal);
    } finally {
      vi.useRealTimers();
    }
    await loginScreen();
  });

  it('2단계 인증 전이면 서버에 삭제를 보내지 않고 브라우저 구독만 해지한다', async () => {
    const { browser } = fakeBrowser(ON);
    open(routes(() => reply(204)), browser, { ...session(), mfa: { enrolled: true, pending: true, verifiedAt: null } }, elsewhere);
    await press('로그아웃');
    await loginScreen();
    await waitFor(() => expect(browser.key).toBeNull());
    expect([...browser.events].sort()).toEqual([LOGOUT, 'unsubscribe'].sort());
  });

  it('푸시를 쓴 적이 없으면 로그아웃만 보낸다', async () => {
    const { browser } = fakeBrowser();
    open({ [LOGOUT]: () => reply(204) }, browser, session(), elsewhere);
    await press('로그아웃');
    await loginScreen();
    expect(browser.events).toEqual([LOGOUT]);
  });

  it('보안 화면에서 지금 이 기기를 로그아웃해도 끈다', async () => {
    const { browser } = fakeBrowser(ON);
    const current = { sessionId: 's-1', createdAt: '2026-10-01T03:04:05Z', expiresAt: '2026-10-01T15:04:05Z', current: true, mfaVerified: false, userAgent: null, clientAddress: null };
    open(
      { ...routes(() => reply(204)), 'GET /api/v1/auth/sessions': () => reply(200, { items: [current] }), 'DELETE /api/v1/auth/sessions/s-1': () => reply(204) },
      browser,
      session(),
      <SecurityScreen />,
    );
    await press('지금 이 기기 로그아웃');
    fireEvent.click(within(screen.getByRole('group')).getByRole('button', { name: '지금 이 기기 로그아웃' }));
    await loginScreen();
    expect(browser.events.filter((event) => event !== 'unsubscribe')).toEqual([removal('mine'), 'DELETE /api/v1/auth/sessions/s-1']);
    expect(browser.key).toBeNull();
  });
});
