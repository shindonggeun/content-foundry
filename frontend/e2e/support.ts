import { randomUUID } from 'node:crypto';
import { expect, type BrowserContext, type Page, type Request, type Route } from '@playwright/test';

export const loginId = required('E2E_LOGIN_ID');
export const password = required('E2E_PASSWORD');

function required(name: string): string {
  const value = process.env[name];
  if (!value) throw new Error(`${name} 환경변수가 필요합니다`);
  return value;
}

/** 목록은 slug 순이다. 나중에 만들수록 앞에 오게 해, 여러 번 돌려도 새 채널이 첫 쪽에 있다. */
export const newSlug = () => `0-${1e13 - Date.now()}-${randomUUID().slice(0, 8)}`;

export const loginHeading = (page: Page) => page.getByRole('heading', { name: /로그인/ });
export const channelNamed = (page: Page, name: string) => page.getByText(name, { exact: true });
export const notice = (page: Page) => page.locator('main [role=alert]');

export async function logIn(page: Page, path = '/channels') {
  await page.goto(path);
  await page.getByLabel('로그인 ID').fill(loginId);
  await page.getByLabel('비밀번호').fill(password);
  await page.getByRole('button', { name: '로그인' }).click();
  await expect(page.getByRole('button', { name: '로그아웃', exact: true })).toBeVisible();
}

let cookies: Awaited<ReturnType<BrowserContext['cookies']>> | undefined;

/** 로그인한 채로 연다. 로그인 화면은 처음 한 번만 거치고 그 세션을 이어 쓴다. 로그인, 로그아웃이나 세션을 확인하는 시험은 logIn 을 쓴다. */
export async function openLoggedIn(page: Page, path = '/channels') {
  if (!cookies) {
    await logIn(page, path);
    cookies = await page.context().cookies();
    return;
  }
  await page.context().addCookies(cookies);
  await page.goto(path);
  await expect(page.getByRole('button', { name: '로그아웃', exact: true })).toBeVisible();
}

/**
 * 화면이 몇 초마다 하는 일을 기다리지 않고 앞당기는 함수를 준다. 화면을 열기 전에 부른다. 앞의 조회가 끝나지 않았으면 화면은 그 회차를
 * 건너뛰어 실제로 그만큼 더 기다리므로, 끝난 뒤에 앞당긴다.
 */
export async function fakeClock(page: Page) {
  const reading = new Set<Request>();
  page.on('request', (request) => request.resourceType() === 'fetch' && reading.add(request));
  page.on('requestfinished', (request) => reading.delete(request));
  page.on('requestfailed', (request) => reading.delete(request));
  await page.clock.install();
  return async (ms: number) => {
    await expect.poll(() => reading.size).toBe(0);
    await page.evaluate(() => new Promise((done) => requestAnimationFrame(() => requestAnimationFrame(done))));
    await page.clock.fastForward(ms);
  };
}

/** 8kHz 모노 16비트 WAV. 브라우저가 실제로 끝까지 재생한다. */
function wav(seconds: number) {
  const size = seconds * 16000;
  const file = Buffer.alloc(44 + size);
  file.write('RIFF', 0);
  file.writeUInt32LE(36 + size, 4);
  file.write('WAVEfmt ', 8);
  [[16, 4], [1, 2], [1, 2], [8000, 4], [16000, 4], [2, 2], [16, 2]].reduce((at, [value, bytes]) => file.writeUIntLE(value!, at, bytes!), 16);
  file.write('data', 36);
  file.writeUInt32LE(size, 40);
  for (let n = 0; n < size / 2; n++) file.writeInt16LE(Math.round(8000 * Math.sin(n / 3)), 44 + n * 2);
  return file;
}

/** 줄 음성의 파일로 답한다. 구간으로 답하지 않으면 브라우저가 탐색하지 못한다. */
export function fulfillWav(route: Route, seconds: number) {
  const [file, from] = [wav(seconds), Number(/^bytes=(\d+)/.exec(route.request().headers().range ?? '')?.[1] ?? 0)];
  return route.fulfill({
    status: 206, contentType: 'audio/wav', body: file.subarray(from),
    headers: { 'Accept-Ranges': 'bytes', 'Content-Range': `bytes ${from}-${file.length - 1}/${file.length}` },
  });
}

export async function submitChannel(page: Page, slug: string) {
  const name = `시험 채널 ${slug}`;
  await page.getByLabel('채널 이름').fill(name);
  await page.getByLabel('영문 주소 이름').fill(slug);
  await page.getByRole('button', { name: '등록' }).click();
  return name;
}

export async function createChannel(page: Page, slug: string) {
  await page.goto('/channels/new');
  const name = await submitChannel(page, slug);
  await expect(channelNamed(page, name)).toHaveCount(1);
  return name;
}

export async function expectNoOverflow(page: Page) {
  const [content, screen] = await page.evaluate(() => {
    const { scrollWidth, clientWidth } = document.documentElement;
    return [scrollWidth, clientWidth];
  });
  expect(content, page.url()).toBeLessThanOrEqual(screen);
}

/** 채널의 음성 방식을 고른다. 고르지 않은 새 채널은 장면 영상의 목소리를 쓴다. */
export async function chooseVoiceSource(page: Page, channelId: string, voiceSource: 'APP_SPEECH' | 'SCENE_VIDEO') {
  const { csrfToken } = await (await page.request.get('/api/v1/auth/session')).json();
  const path = `/api/v1/channels/${channelId}/production-settings`;
  const current = await page.request.get(path);
  const { settings } = await current.json();
  const saved = await page.request.put(path, {
    headers: { 'X-CSRF-Token': csrfToken, 'If-Match': current.headers()['etag'] }, data: { ...settings, voiceSource },
  });
  expect(saved.status()).toBe(200);
}
