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
