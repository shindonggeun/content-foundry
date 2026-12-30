import { randomUUID } from 'node:crypto';
import { expect, test, type Page } from '@playwright/test';
import type { Content } from '../src/api/conversations';
import { expectNoOverflow, logIn, newSlug } from './support';

// ffmpeg의 16×24 단색 영상 1프레임. 외부 파일이나 음원 없이 브라우저 디코딩을 확인한다.
const samples = [
  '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',
];
const video = (name: string, index: number) => ({
  name, mimeType: 'video/mp4', buffer: Buffer.from(samples[index], 'base64'),
});

const scenes = [
  { durationMs: 5000, caption: '북쪽 하늘', narration: '먼저 북쪽을 찾습니다.' },
  { durationMs: 6000, caption: '북극성', narration: '별이 있는 곳을 살펴봅니다.' },
];

async function prepareScript(page: Page) {
  await logIn(page);
  const session = await page.request.get('/api/v1/auth/session');
  expect(session.status()).toBe(200);
  const { csrfToken } = await session.json() as { csrfToken: string };
  const post = async (path: string, data?: object) => {
    const response = await page.request.post(path, {
      headers: { 'X-CSRF-Token': csrfToken, 'Idempotency-Key': randomUUID() }, data,
    });
    expect(response.status(), path).toBe(201);
    return await response.json();
  };
  const { channelId } = await post('/api/v1/channels', {
    slug: newSlug(), name: '영상 선택 테스트 채널', locale: 'ko-KR', zoneId: 'Asia/Seoul',
  });
  const { topicId } = await post(`/api/v1/channels/${channelId}/topics`, { title: '별 관측' });
  const content = await post(`/api/v1/topics/${topicId}/contents`) as Content;
  const path = `/api/v1/contents/${content.contentId}`;
  const save = async (version: number, title: string) => {
    const result = await page.request.patch(path, {
      headers: { 'X-CSRF-Token': csrfToken, 'If-Match': `"${version}"` },
      data: { title, scenes },
    });
    expect(result.status()).toBe(200);
    return await result.json() as Content;
  };
  const current = await save(content.version, '밤하늘 대본');
  return { current, save };
}

const profiles = [
  { name: 'PC 1280px', viewport: { width: 1280, height: 800 }, hasTouch: false, isMobile: false },
  { name: '모바일 390px', viewport: { width: 390, height: 664 }, hasTouch: true, isMobile: true },
];

for (const { name, ...profile } of profiles) {
  test.describe(name, () => {
    test.use(profile);
    test('장면 영상 파일을 여러 개 골라 미리 보고 제안 순서를 바꾼다', async ({ page }) => {
      const { current, save } = await prepareScript(page);
      await page.goto(`/scene-videos?id=${current.contentId}`);
      const panel = page.getByRole('region', { name: '영상 파일 고르기', exact: true });
      await expect(panel).toBeVisible();

      const sideEffects: string[] = [];
      await page.route(/^https?:\/\//, route => {
        const request = route.request();
        const url = new URL(request.url());
        const assetRequest = url.pathname.startsWith('/api/v1/') &&
          url.pathname.split('/').some(part => ['assets', 'uploads', 'attachments'].includes(part));
        if (url.origin !== 'http://127.0.0.1:3000' || assetRequest || !['GET', 'HEAD'].includes(request.method())) {
          sideEffects.push(`${request.method()} ${url.pathname}`);
          return route.abort();
        }
        return route.continue();
      });

      const opened = page.waitForEvent('filechooser');
      await panel.getByLabel('영상 파일 선택', { exact: true }).click();
      const chooser = await opened;
      expect(chooser.isMultiple()).toBe(true);
      await chooser.setFiles([
        video('01-빨강.mp4', 0), video('02-파랑.mp4', 1), video('03-초록.mp4', 2),
        { name: '메모.txt', mimeType: 'text/plain', buffer: Buffer.from('테스트 메모') },
      ]);

      const candidate = (filename: string) => panel.getByRole('list', { name: '영상 파일과 장면 제안' }).getByRole('listitem').filter({ hasText: filename });
      const red = candidate('01-빨강.mp4');
      const blue = candidate('02-파랑.mp4');
      const green = candidate('03-초록.mp4');
      await expect(red).toContainText('장면 1');
      await expect(blue).toContainText('장면 2');
      await expect(green).toContainText('배치할 장면 없음');
      await expect(panel.getByText(/메모\.txt/)).toBeVisible();

      const play = red.locator('video');
      await expect(play).toHaveAttribute('src', /^blob:/);
      await expect.poll(() => play.evaluate((element: HTMLVideoElement) =>
        [element.videoWidth, element.videoHeight])).toEqual([16, 24]);
      await play.evaluate(async (element: HTMLVideoElement) => {
        element.muted = true;
        await element.play();
      });
      await expect.poll(() => play.evaluate((element: HTMLVideoElement) => element.currentTime)).toBeGreaterThan(0);
      await expectNoOverflow(page);

      await green.getByRole('button', { name: /위로/ }).click();
      await expect(green).toContainText('장면 2');
      await expect(blue).toContainText('배치할 장면 없음');
      await red.getByRole('button', { name: /목록에서 빼기/ }).click();
      await expect(red).toHaveCount(0);
      await expect(green).toContainText('장면 1');
      await expect(blue).toContainText('장면 2');

      await page.getByRole('button', { name: '장면 2', exact: true }).click();
      await expect(green).toContainText('장면 1');
      if (!profile.isMobile) {
        const read = `**/api/v1/contents/${current.contentId}`;
        await page.route(read, route => route.fulfill({
          status: 503,
          json: { code: 'INTERNAL_ERROR', message: '일시적인 읽기 실패', traceId: 'fake-read', details: [] },
        }));
        await page.getByRole('button', { name: '최신 상태 불러오기', exact: true }).click();
        const retry = page.getByRole('button', { name: '다시 불러오기', exact: true });
        await expect(retry).toBeVisible();
        await expect(green).toContainText('장면 1');
        await page.unroute(read);
        await retry.click();
        await expect(page.getByRole('button', { name: '최신 상태 불러오기', exact: true })).toBeVisible();
      }

      const next = await save(current.version, '새 밤하늘 대본');
      expect(next.currentRevision?.revisionId).not.toBe(current.currentRevision?.revisionId);
      await page.getByRole('button', { name: '최신 상태 불러오기', exact: true }).click();
      await expect(page.getByText(/새 밤하늘 대본 · 대본 버전/)).toBeVisible();
      await expect(green).toHaveCount(0);
      await expect(blue).toHaveCount(0);
      expect(sideEffects).toEqual([]);
    });
  });
}
