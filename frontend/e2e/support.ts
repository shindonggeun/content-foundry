import { randomUUID } from 'node:crypto';
import { expect, type Page } from '@playwright/test';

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
