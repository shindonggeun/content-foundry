// @vitest-environment node
import { readFileSync } from 'node:fs';
import { runInNewContext } from 'node:vm';
import { describe, expect, it, vi } from 'vitest';
import messages from '../../contracts/fixtures/push-message-v1.valid.json' with { type: 'json' };

const source = readFileSync(new URL('../public/sw.js', import.meta.url), 'utf8');
const PATH = messages[0].url;
const FALLBACK = { title: 'Content Foundry', body: '새 알림이 있습니다', tag: 'content-foundry', icon: '/icon-192.png', data: { url: '/' } };

type Listener = (event: Record<string, unknown>) => void;

function load() {
  const listeners: Record<string, Listener> = {};
  const showNotification = vi.fn(async (title: string, options: object) => void [title, options]);
  const openWindow = vi.fn(async (url: string) => void url);
  const self = {
    addEventListener: (type: string, listener: Listener) => void (listeners[type] = listener),
    skipWaiting: vi.fn(),
    registration: { showNotification },
    clients: { openWindow },
  };
  // caches 와 fetch 를 주지 않는다. 쓰면 ReferenceError 로 실패한다
  runInNewContext(source, { self });
  async function send(type: string, event: Record<string, unknown>) {
    const waited: Promise<unknown>[] = [];
    listeners[type]({ ...event, waitUntil: (work: Promise<unknown>) => waited.push(work) });
    expect(waited).toHaveLength(1);
    await waited[0];
  }
  /** 푸시로 받은 글자. undefined 는 본문이 없는 푸시다. */
  const push = async (text?: string) => {
    await send('push', { data: text === undefined ? null : { json: () => JSON.parse(text) } });
    const [title, options] = showNotification.mock.calls.at(-1)!;
    // vm 이 만든 객체라 이 쪽의 것으로 바꿔 견준다
    return { title, ...structuredClone(JSON.parse(JSON.stringify(options))) };
  };
  const click = async (data: unknown) => {
    const close = vi.fn();
    await send('notificationclick', { notification: { close, data } });
    expect(close).toHaveBeenCalledOnce();
  };
  return { listeners, openWindow, skipWaiting: self.skipWaiting, push, click };
}

describe('service worker', () => {
  it('요청을 가로채거나 저장하지 않고, 새 버전을 바로 쓴다', () => {
    const { listeners, skipWaiting } = load();
    expect(Object.keys(listeners).sort()).toEqual(['install', 'notificationclick', 'push']);
    expect(source).not.toMatch(/\bcaches\b|importScripts/);
    listeners.install({});
    expect(skipWaiting).toHaveBeenCalledOnce();
  });

  it.each(messages)('계약의 $kind 를 그대로 띄운다', async (message) => {
    const { title, body, tag, url } = message;
    expect(await load().push(JSON.stringify(message))).toEqual({ title, body, tag, icon: '/icon-192.png', data: { url } });
  });

  it.each([undefined, '', '{', 'null', '1', '[]', '{"title":1,"body":"","tag":null,"url":{}}', '{"url":"https://evil.example/"}'])(
    '깨진 본문 %s 도 고정 문구로 띄운다',
    async (text) => expect(await load().push(text)).toEqual(FALLBACK),
  );

  it('누르면 그 알림을 새로 연다', async () => {
    const { openWindow, click } = load();
    await click({ url: PATH });
    expect(openWindow.mock.calls).toEqual([[PATH]]);
  });

  it.each([null, { url: 'https://evil.example/' }, { url: '//evil.example' }, { url: `${PATH}/../../channels` }, { url: 1 }])(
    '알림 주소가 아니면(%o) 첫 화면을 연다',
    async (data) => {
      const { openWindow, click } = load();
      await click(data);
      expect(openWindow.mock.calls).toEqual([['/']]);
    },
  );
});
