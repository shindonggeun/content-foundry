import type { QueryClient } from '@tanstack/react-query';
import type { ApiError } from '@/api/client';
import {
  listPushSubscriptions,
  registerPushSubscription,
  removePushSubscription,
  type PushSubscriptionList,
  type RegisteredDevice,
} from '@/api/notifications';
import { currentCsrfToken, sessionQuery } from '@/session/session';

/** 이 기기의 푸시 상태를 담는 조회의 앞부분. 구독 주소와 기기의 키는 캐시에 넣지 않는다. */
export const PUSH_KEY = ['push'];

const STORAGE_KEY = 'content-foundry.push-subscription-id';
const LOCK = 'content-foundry.push';
/** 서버가 답하지 않아도 이만큼만 기다리고 로그아웃한다. 길면 창을 먼저 닫아 로그아웃 요청이 나가지 못한다. */
const LOGOUT_WAIT_MS = 1500;
/** 서버가 한 사용자에게 받는 기기 수. */
const MAX_DEVICES = 10;

function storedId(): string | null {
  try {
    return localStorage.getItem(STORAGE_KEY);
  } catch {
    return null;
  }
}

/** 브라우저가 저장을 막았으면 켠 뒤에도 '확인할 수 없음' 으로 보인다. */
function storeId(id: string | null) {
  try {
    if (id === null) localStorage.removeItem(STORAGE_KEY);
    else localStorage.setItem(STORAGE_KEY, id);
  } catch {}
}

/** 탭이 여럿이어도 켜기, 끄기, 복구가 겹치지 않게 한 줄로 세운다. */
const locked = <T>(work: () => Promise<T>): Promise<T> =>
  (navigator.locks as LockManager | undefined) ? (navigator.locks.request(LOCK, work) as Promise<T>) : work();

function userIdOf(client: QueryClient) {
  const session = client.getQueryData(sessionQuery.queryKey);
  return session && session !== 'expired' ? session.user.userId : null;
}

/** 권한 창에 답하거나 순서를 기다리는 사이 다른 사용자로 바뀌었으면 그 사람의 기기를 건드리지 않는다. */
function requireUser(client: QueryClient, userId: string | null) {
  if (userId === null || userIdOf(client) !== userId) throw new Error('로그인한 사용자가 바뀌었습니다');
}

const lockedFor = <T>(client: QueryClient, work: () => Promise<T>, userId = userIdOf(client)): Promise<T> =>
  locked(async () => {
    requireUser(client, userId);
    return work();
  });

const toBase64Url = (bytes: ArrayBuffer | null) =>
  btoa(String.fromCharCode(...new Uint8Array(bytes ?? new ArrayBuffer(0))))
    .replace(/\+/g, '-')
    .replace(/\//g, '_')
    .replace(/=+$/, '');

const serverKeyOf = ({ options }: PushSubscription) => toBase64Url(options.applicationServerKey);

async function browserSubscription(): Promise<PushSubscription | null> {
  const registration = await (navigator.serviceWorker as ServiceWorkerContainer | undefined)?.getRegistration();
  return (await registration?.pushManager?.getSubscription()) ?? null;
}

type Unavailable = 'insecure' | 'ios-not-installed' | 'ios-outdated' | 'unsupported' | 'denied';
/**
 * stale 은 다시 등록해야 받을 수 있는 것이다. unknown 은 브라우저에는 구독이 있는데 내 목록에서 찾지 못한 것으로, 다른
 * 사용자가 켰거나, 저장소가 지워졌거나, 다른 곳에서 지운 경우다
 */
export type DeviceState = Unavailable | 'off' | 'on' | 'stale' | 'unknown';

function unavailable(): Unavailable | null {
  if (!window.isSecureContext) return 'insecure';
  const { userAgent, maxTouchPoints } = navigator;
  // iPadOS 는 자신을 Mac 으로 알린다. 터치 화면이 있는 Mac 은 없다
  const ios = /iPhone|iPad|iPod/.test(userAgent) || (/Macintosh/.test(userAgent) && maxTouchPoints > 1);
  if (ios) {
    const installed =
      (navigator as { standalone?: boolean }).standalone === true || matchMedia('(display-mode: standalone)').matches;
    if (!installed) return 'ios-not-installed';
  }
  if (!('serviceWorker' in navigator && 'PushManager' in window && 'Notification' in window)) {
    return ios ? 'ios-outdated' : 'unsupported';
  }
  return Notification.permission === 'denied' ? 'denied' : null;
}

async function deviceState(serverKey: string | null, registered: RegisteredDevice | undefined): Promise<DeviceState> {
  const reason = unavailable();
  if (reason) return reason;
  const subscription = await browserSubscription().catch(() => null);
  if (!registered) return subscription ? 'unknown' : 'off';
  return registered.stale || !subscription || serverKeyOf(subscription) !== serverKey ? 'stale' : 'on';
}

export async function readPush(signal: AbortSignal) {
  const list = await listPushSubscriptions(signal);
  const thisId = storedId();
  const state = await deviceState(
    list.applicationServerKey,
    list.items.find(({ subscriptionId }) => subscriptionId === thisId),
  );
  return { ...list, thisId, state };
}

async function activeRegistration(): Promise<ServiceWorkerRegistration> {
  const registration = await navigator.serviceWorker.register('/sw.js', { updateViaCache: 'none' });
  const worker = registration.installing ?? registration.waiting;
  // serviceWorker.ready 는 설치가 실패하면 끝나지 않는다
  if (!registration.active && worker) {
    await new Promise<void>((resolve, reject) => {
      const check = () => {
        if (worker.state === 'activated') resolve();
        if (worker.state === 'redundant') reject(new Error('service worker 를 설치하지 못했습니다'));
      };
      worker.addEventListener('statechange', check);
      check();
    });
  }
  return registration;
}

const remove = (client: QueryClient, id: string, signal?: AbortSignal) =>
  removePushSubscription(id, currentCsrfToken(client), signal).catch((error: ApiError) => {
    // 이미 지워졌다
    if (error.status !== 404) throw error;
  });

/** 잠근 안에서만 부른다. 서버 키로 구독해 등록하고, 이 기기의 옛 등록을 지운다. */
async function register(client: QueryClient, userId: string | null, serverKey: string, items: PushSubscriptionList['items']) {
  const { pushManager } = await activeRegistration();
  let subscription = await pushManager.getSubscription();
  if (subscription && serverKeyOf(subscription) !== serverKey) {
    await subscription.unsubscribe();
    subscription = null;
  }
  const created = subscription === null;
  subscription ??= await pushManager.subscribe({ userVisibleOnly: true, applicationServerKey: serverKey });
  requireUser(client, userId);
  const previous = storedId();
  let old = items.find((item) => item.subscriptionId === previous);
  // 자리가 없으면 새 등록이 거절된다. 이때만 옛 등록을 먼저 지운다
  if (created && old && items.length >= MAX_DEVICES) {
    await remove(client, old.subscriptionId);
    old = undefined;
  }

  let subscriptionId: string;
  try {
    ({ subscriptionId } = await registerPushSubscription(
      {
        endpoint: subscription.endpoint,
        p256dh: toBase64Url(subscription.getKey('p256dh')),
        auth: toBase64Url(subscription.getKey('auth')),
        applicationServerKey: serverKey,
      },
      currentCsrfToken(client),
    ));
  } catch (failure) {
    if (created && (failure as ApiError).status === 422) await subscription.unsubscribe().catch(() => false);
    throw failure;
  }
  storeId(subscriptionId);
  if (old && old.subscriptionId !== subscriptionId) {
    // 이 기기는 이미 새 등록으로 받는다. 지우지 못한 옛 등록은 목록에 남아 사람이 지울 수 있다
    await remove(client, old.subscriptionId).catch(() => undefined);
  }
}

/** 버튼을 누른 그 자리에서 부른다. 앞에 기다리는 일이 있으면 iOS 가 권한 요청을 거절한다. */
export async function enablePush(client: QueryClient): Promise<'on' | 'not-granted' | 'server-off'> {
  const asking = Notification.requestPermission();
  const userId = userIdOf(client);
  if ((await asking) !== 'granted') return 'not-granted';
  const work = async () => {
    const { applicationServerKey, items } = await listPushSubscriptions();
    if (applicationServerKey === null) return 'server-off';
    await register(client, userId, applicationServerKey, items);
    return 'on';
  };
  return lockedFor(client, work, userId);
}

const unsubscribe = async () => (await (await browserSubscription())?.unsubscribe()) ?? true;

/** 구독을 해지하고, 이미 떠 있는 알림도 거둔다. 다음 사람이 보지 않게 한다. 하나가 실패해도 다른 하나는 한다. */
const leaveDevice = () =>
  Promise.allSettled([
    unsubscribe(),
    (async () => {
      const registration = await navigator.serviceWorker.getRegistration();
      for (const shown of (await registration?.getNotifications()) ?? []) shown.close();
    })(),
  ]);

/** 서버에서 지우지 못하면 아무것도 바꾸지 않는다. 브라우저 구독이 남았으면 false 다. */
async function turnOff(client: QueryClient, id: string | null): Promise<boolean> {
  if (id !== null) await remove(client, id);
  const unsubscribed = await unsubscribe().catch(() => false);
  storeId(null);
  return unsubscribed;
}

export const disablePush = (client: QueryClient) => lockedFor(client, () => turnOff(client, storedId()));

export const removeDevice = (client: QueryClient, id: string) =>
  lockedFor(client, async () => {
    if (id === storedId()) await turnOff(client, id);
    else await remove(client, id);
  });

/**
 * 서버 키가 바뀌어 받지 못하게 된 기기를 다시 등록한다. 내 목록에 없으면 앞 사용자의 것이거나 내가 다른 곳에서 지운
 * 것이다. 다시 켜지 않고 이 브라우저의 구독도 끝낸다.
 * 실패하면 알림 설정 화면이 상태와 버튼으로 보인다
 */
export async function repairPush(client: QueryClient): Promise<void> {
  const needed = () => storedId() !== null && unavailable() === null && Notification.permission === 'granted';
  if (!needed()) return;
  const userId = userIdOf(client);
  try {
    const work = async () => {
      if (!needed()) return false;
      const { applicationServerKey, items } = await listPushSubscriptions();
      const id = storedId();
      const registered = items.find(({ subscriptionId }) => subscriptionId === id);
      if (!registered) {
        await leaveDevice();
        storeId(null);
        return true;
      }
      const subscription = await browserSubscription();
      if (applicationServerKey === null || !subscription) return false;
      if (!registered.stale && serverKeyOf(subscription) === applicationServerKey) return false;
      await register(client, userId, applicationServerKey, items);
      return true;
    };
    if (!(await lockedFor(client, work, userId))) return;
  } catch {}
  await client.invalidateQueries({ queryKey: PUSH_KEY });
}

/**
 * 로그아웃하기 전에 부른다. 던지지 않고, 이 기기에서 푸시를 쓰고 있었는지 돌려준다. 로그아웃은 세션이 필요한 서버의
 * 삭제만 기다린다. 2단계 인증 전에는 서버가 삭제를 받지 않아 브라우저에서만 끝낸다
 */
export async function forgetPush(client: QueryClient, onServer: boolean): Promise<boolean> {
  const used = storedId() !== null;
  await new Promise<void>((proceed) => {
    setTimeout(proceed, LOGOUT_WAIT_MS);
    const work = async () => {
      const id = storedId();
      const removing = async () => {
        if (id === null || !onServer) return;
        await remove(client, id, AbortSignal.timeout(LOGOUT_WAIT_MS));
        // 지우지 못했으면 남겨 둔다. 로그아웃이 실패해 다시 누르면 또 지운다
        storeId(null);
      };
      // 하나가 실패해도 된다. 해지한 구독은 푸시 서비스가 410 으로 답해 서버가 지운다
      await Promise.allSettled([removing().finally(proceed), leaveDevice()]);
    };
    void locked(work).catch(() => proceed());
  });
  return used;
}
