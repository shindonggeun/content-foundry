import { randomUUID } from 'node:crypto';
import { expect, test, type Page, type Worker } from '@playwright/test';
import type { NotificationSettings, PushSubscriptionList } from '../src/api/notifications';
import messages from '../../contracts/fixtures/push-message-v1.valid.json' with { type: 'json' };
import { expectNoOverflow, logIn, openLoggedIn } from './support';

// 기본값인 headless shell 은 알림을 언제나 차단된 것으로 본다
test.use({ channel: 'chromium' });

const SETTINGS = '/notifications/settings';
const SERVER_KEY = `B${'A'.repeat(86)}`;
const ENDPOINT = 'https://fcm.googleapis.com/fcm/send/fake-endpoint';
const ID_ONLY = /^\[\["content-foundry\.push-subscription-id","[0-9a-f-]{36}"\]\]$/;

/** 화면과 상관없이 설정을 읽고 처음 값으로 되돌린다. 실제 API 의 값이라 다음 실행에도 남는다. */
const readSettings = async (page: Page): Promise<NotificationSettings> =>
  (await page.request.get('/api/v1/notification-settings')).json();

async function restore(page: Page, { mutedKinds, quietHours }: NotificationSettings) {
  const { csrfToken } = await (await page.request.get('/api/v1/auth/session')).json();
  const headers = { 'X-CSRF-Token': csrfToken };
  const kind = '/api/v1/notification-settings/muted-kinds/PUBLISHED';
  const quiet = '/api/v1/notification-settings/quiet-hours';
  const answers = [
    await (mutedKinds.includes('PUBLISHED') ? page.request.put(kind, { headers }) : page.request.delete(kind, { headers })),
    await (quietHours ? page.request.put(quiet, { headers, data: quietHours }) : page.request.delete(quiet, { headers })),
  ];
  for (const answer of answers) expect(answer.ok()).toBe(true);
  expect(await readSettings(page)).toEqual({ mutedKinds, quietHours });
}

/** 실제 푸시 서비스에 구독하지 않는다. 구독은 여기서 갖고 있어 새로 고쳐도 남는다. */
async function fakePushService(page: Page) {
  let subscribedWith: string | null = null;
  await page.exposeFunction('fakeSubscription', (next?: string | null) => {
    if (next !== undefined) subscribedWith = next;
    return subscribedWith;
  });
  await page.addInitScript((endpoint) => {
    const state = (window as unknown as { fakeSubscription: (next?: string | null) => Promise<string | null> }).fakeSubscription;
    const subscription = (key: string) => ({
      endpoint,
      options: { applicationServerKey: Uint8Array.from(atob(`${key.replace(/-/g, '+').replace(/_/g, '/')}=`), (char) => char.charCodeAt(0)).buffer },
      getKey: (name: string) => new Uint8Array(name === 'auth' ? 16 : 65).fill(4).buffer,
      unsubscribe: async () => {
        await state(null);
        return true;
      },
    });
    Object.assign(PushManager.prototype, {
      getSubscription: async () => {
        const key = await state();
        return key === null ? null : subscription(key);
      },
      subscribe: async ({ applicationServerKey }: { applicationServerKey: string }) => {
        await state(applicationServerKey);
        return subscription(applicationServerKey);
      },
    });
  }, ENDPOINT);
  return () => subscribedWith;
}

/**
 * service worker 가 띄우기를 마친 알림의 수를 센다.
 * Chromium 은 getNotifications 를 부를 때 아직 화면에 뜨지 않은 알림을 기록에서 지운다. 띄우는 도중에 부르면 그 알림은 끝내 조회되지 않는다.
 */
async function countShown(worker: Worker) {
  await worker.evaluate(() => {
    const scope = globalThis as unknown as { registration: ServiceWorkerRegistration; shown: number };
    const show = scope.registration.showNotification.bind(scope.registration);
    scope.shown = 0;
    scope.registration.showNotification = async (...args) => {
      await show(...args);
      scope.shown += 1;
    };
  });
  return () => worker.evaluate(() => (globalThis as unknown as { shown: number }).shown);
}

/** 푸시가 켜진 서버의 구독 목록을 흉내 낸다. */
async function fakeSubscriptions(page: Page) {
  let items: PushSubscriptionList['items'] = [];
  const registered: Record<string, unknown>[] = [];
  await page.route('**/api/v1/push-subscriptions**', async (route) => {
    const request = route.request();
    if (request.method() === 'GET') return route.fulfill({ json: { applicationServerKey: SERVER_KEY, items } });
    if (request.method() === 'DELETE') {
      items = items.filter(({ subscriptionId }) => !request.url().endsWith(subscriptionId));
      return route.fulfill({ status: 204 });
    }
    registered.push(request.postDataJSON());
    items = [{ subscriptionId: randomUUID(), userAgent: 'x'.repeat(200), createdAt: '2026-10-01T03:04:05Z', stale: false }];
    return route.fulfill({ json: items[0] });
  });
  return { registered, count: () => items.length };
}

for (const width of [360, 1280]) {
  test.describe(`${width}px`, () => {
    test.use({ viewport: { width, height: 740 } });

    test('종류와 조용한 시간을 저장하고, 푸시가 꺼진 서버임을 알린다', async ({ page }) => {
      await openLoggedIn(page, SETTINGS);
      const original = await readSettings(page);
      try {
        await expect(page.getByText('서버의 푸시가 꺼져 있습니다')).toBeVisible();
        await expect(page.getByRole('button', { name: /푸시 켜기/ })).toHaveCount(0);
        await expectNoOverflow(page);

        const published = page.getByRole('checkbox', { name: '공개 완료' });
        const before = await published.isChecked();
        await published.click();
        await expect(page.getByRole('region', { name: '푸시로 받을 종류' }).getByText('저장했습니다')).toBeVisible();
        await expect(published).toBeFocused();

        const quiet = page.getByRole('region', { name: '조용한 시간' });
        await quiet.getByLabel('시작').fill('23:15');
        await quiet.getByLabel('끝').fill('23:15');
        await quiet.getByLabel('시간대').fill('Asia/Seoul');
        await quiet.getByRole('button', { name: '조용한 시간 저장' }).click();
        await expect(quiet.getByLabel('끝')).toHaveAttribute('aria-invalid', 'true');
        await expect(quiet.getByRole('alert')).toContainText('HTTP 422');
        await expectNoOverflow(page);
        await quiet.getByLabel('끝').fill('06:45');
        await quiet.getByRole('button', { name: '조용한 시간 저장' }).click();
        await expect(quiet.getByText('23:15부터 06:45까지 (Asia/Seoul)')).toBeVisible();

        await page.reload();
        await expect(quiet.getByText('23:15부터 06:45까지 (Asia/Seoul)')).toBeVisible();
        await expect(published).toBeChecked({ checked: !before });
        await quiet.getByRole('button', { name: '조용한 시간 없애기' }).click();
        await expect(quiet.getByText('정하지 않았습니다')).toBeVisible();
      } finally {
        await restore(page, original);
      }
    });

    test('없는 알림은 이유를 말하고, 새로 고쳐도 같은 주소에 있다', async ({ page }) => {
      const path = `/notifications/${randomUUID()}`;
      await openLoggedIn(page, path);
      await expect(page.getByText(/없거나 지금 볼 수 없는 알림/)).toBeVisible();
      await expectNoOverflow(page);
      await page.reload();
      await expect(page.getByText(/없거나 지금 볼 수 없는 알림/)).toBeVisible();
      expect(new URL(page.url()).pathname).toBe(path);
    });

    test('푸시를 켜고, 받은 푸시를 띄우고, 그 알림을 열고, 로그아웃하면 끈다', async ({ page, context }) => {
      const outside: string[] = [];
      const printed: string[] = [];
      context.on('request', (request) => {
        if (new URL(request.url()).hostname !== '127.0.0.1') outside.push(request.url());
      });
      page.on('console', (message) => printed.push(message.text()));
      page.on('pageerror', (error) => printed.push(String(error)));
      await context.grantPermissions(['notifications']);
      const browserKey = await fakePushService(page);
      const server = await fakeSubscriptions(page);

      await logIn(page, SETTINGS);
      const thisDevice = page.getByRole('region', { name: '이 기기의 푸시' });
      await expect(thisDevice.getByText('꺼져 있습니다')).toBeVisible();
      expect(browserKey()).toBeNull();
      await thisDevice.getByRole('button', { name: '이 기기에서 푸시 켜기' }).click();
      await expect(thisDevice.getByText('켜져 있습니다')).toBeVisible();
      await expect(page.getByText('x'.repeat(200))).toBeVisible();
      await expectNoOverflow(page);
      expect(browserKey()).toBe(SERVER_KEY);
      expect(server.registered).toEqual([
        { endpoint: ENDPOINT, applicationServerKey: SERVER_KEY, p256dh: expect.stringMatching(/^[\w-]{87}$/), auth: expect.stringMatching(/^[\w-]{22}$/) },
      ]);
      expect(await page.evaluate(() => JSON.stringify(Object.entries(localStorage)))).toMatch(ID_ONLY);
      await page.reload();
      await expect(thisDevice.getByText('켜져 있습니다')).toBeVisible();
      expect(server.registered).toHaveLength(1);

      // 진짜 service worker 에 푸시를 넣는다. 푸시 서비스는 거치지 않는다
      const cdp = await context.newCDPSession(page);
      const registration = new Promise<string>((resolve) =>
        cdp.on('ServiceWorker.workerRegistrationUpdated', ({ registrations }) => registrations[0] && resolve(registrations[0].registrationId)),
      );
      await cdp.send('ServiceWorker.enable');
      const { origin } = new URL(page.url());
      const [message] = messages;
      const push = async (data: string) => cdp.send('ServiceWorker.deliverPushMessage', { origin, registrationId: await registration, data });
      const shown = () =>
        page.evaluate(async () =>
          (await (await navigator.serviceWorker.ready).getNotifications()).map(({ title, body, tag, data }) => ({ title, body, tag, url: data.url })),
        );
      const expected = { title: message.title, body: message.body, tag: message.tag, url: message.url };
      const shownCount = await countShown(context.serviceWorkers()[0]);
      await push(JSON.stringify(message));
      await expect.poll(shownCount).toBe(1);
      expect(await shown()).toEqual([expected]);
      // 같은 알림이 다시 와도 하나다. 깨진 본문도 띄운다
      await push(JSON.stringify(message));
      await push('{');
      await expect.poll(shownCount).toBe(3);
      const all = await shown();
      expect(all).toHaveLength(2);
      expect(all).toContainEqual(expected);
      expect(await page.evaluate(() => caches.keys())).toEqual([]);

      await page.route(`**/api/v1/notifications/${message.id}/read`, (route) =>
        route.fulfill({
          json: {
            notificationId: message.id,
            kind: message.kind,
            channelId: randomUUID(),
            subjectType: 'CONTENT',
            subjectId: '7d3c1a52-9b1e-4c6a-8f10-2b3c4d5e6f70',
            text: message.body,
            occurredAt: '2026-10-01T03:04:05Z',
            readAt: '2026-10-01T03:05:05Z',
          },
        }),
      );
      await page.goto(expected.url);
      await expect(page.getByText(message.body)).toBeVisible();
      await expect(page.getByRole('link', { name: '1차 확인 열기' })).toHaveAttribute('href', '/contents/first-review?id=7d3c1a52-9b1e-4c6a-8f10-2b3c4d5e6f70');
      await expectNoOverflow(page);

      await page.getByRole('button', { name: '로그아웃', exact: true }).click();
      await expect(page.getByRole('heading', { name: /로그인/ })).toBeVisible();
      expect([server.count(), browserKey()]).toEqual([0, null]);
      expect(await page.evaluate(() => [localStorage.length, sessionStorage.length])).toEqual([0, 0]);
      expect(outside).toEqual([]);
      expect(printed.filter((text) => text.includes(ENDPOINT) || /hydrat|Minified React/i.test(text))).toEqual([]);
    });
  });
}
